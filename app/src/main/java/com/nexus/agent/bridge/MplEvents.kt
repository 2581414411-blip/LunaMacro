package com.nexus.agent.bridge

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 事件通道（宏月 → MPL，协议 §10，0.9.36 新增）。
 *
 * ## 之前是空头承诺
 *
 * 协议 §10 把投递语义写得非常完整（30 分钟队列 / 上限 50 / 退避 0.5-2-8s / FIFO /
 * 对端按 `at` 排序），但 0.9.35 之前代码里只有一个 `EVENT_PORT` 常量，
 * 没有生产者、没有队列、没有投递。`run_macro` 那种 60 秒的长任务因此没法接：
 * HTTP 是「一请求一响应」，中间没有任何出口。
 *
 * ## 三条设计约束
 *
 * 1. **先落账再广播**：调用方必须在 `ActionLedger.done()` 之后才调 [emit]。
 *    账本回答「这个 id 我做过没有」，事件回答「做完之后告诉谁」。
 *    顺序反了，崩溃恢复时会出现「事件发出去了、账本没记」——对方知道做了，我们不知道。
 * 2. **落盘**：进程被划掉时，内存队列跟着没。写 `filesDir/mpl_events_pending.jsonl`，
 *    重启时 [attach] 读回来。
 * 3. **失败不阻塞动作**：投递在单独线程，动作该返回什么就返回什么。
 *    对方收不到事件只会「不知道结果」，不会「结果错了」。
 */
object MplEvents {

    private const val TAG = "MplEvent"
    private const val FILE_NAME = "mpl_events_pending.jsonl"

    /** 队列上限（协议 §10：超出丢最旧） */
    private const val MAX_QUEUE = 50

    /** 未投递事件的保留时长（协议 §10：30 分钟） */
    private const val EXPIRE_MS = 30 * 60_000L

    /** 同一事件最多投递几次，之后丢弃（避免一条坏事件永久卡住队头） */
    private const val MAX_ATTEMPTS = 3

    private val BACKOFF_MS = longArrayOf(500, 2_000, 8_000)

    private val queue = ArrayDeque<JSONObject>()
    private val lock = Any()
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mpl-event").apply { isDaemon = true }
    }
    private val draining = AtomicBoolean(false)

    @Volatile
    private var appCtx: Context? = null

    /** 桥启动时调一次：拿到 Context 并把上次没发完的事件读回来 */
    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
        load(ctx)
    }

    /**
     * 发一条事件。
     *
     * @param id 建议 `请求id#序号`，`#0` 为终态；对端按 id 去重（保 200）
     * @param type `action_done` / `action_progress`
     * @param summary 给人看的一句话，**不得包含输入框内容**
     */
    fun emit(
        ctx: Context,
        id: String,
        type: String,
        action: String,
        summary: String,
        ok: Boolean,
        code: String?,
        step: Int? = null,
        total: Int? = null
    ) {
        val e = JSONObject().apply {
            put("v", MplProtocol.VERSION)
            put("id", id)
            put("type", type)
            put("at", System.currentTimeMillis())
            put("action", action)
            put("summary", summary)
            put("ok", ok)
            if (code == null) put("code", JSONObject.NULL) else put("code", code)
            if (step != null) put("step", step)
            if (total != null) put("total", total)
        }

        synchronized(lock) {
            if (queue.size >= MAX_QUEUE) queue.pollFirst()
            queue.addLast(e)
            persist(ctx)
        }
        scheduleDrain()
    }

    /** 队列里还剩几条（health 可报，便于排查） */
    fun pendingCount(): Int = synchronized(lock) { queue.size }

    // ---------------------------------------------------------------- 投递

    private fun scheduleDrain() {
        val ctx = appCtx ?: return
        if (!draining.compareAndSet(false, true)) return
        io.execute {
            try {
                drain(ctx)
            } finally {
                draining.set(false)
            }
        }
    }

    private fun drain(ctx: Context) {
        while (true) {
            // 过期检查放在 synchronized 外面：`continue` 不能写在 inline lambda 里
            val head = peekHead() ?: return
            if (System.currentTimeMillis() - head.optLong("at") > EXPIRE_MS) {
                Log.w(TAG, "事件过期丢弃：${head.optString("id").take(12)}")
                dropHead(ctx)
                continue
            }

            val ok = post(ctx, head)

            var attempts = 0
            synchronized(lock) {
                attempts = head.optInt("_attempts", 0) + 1
                if (ok || attempts >= MAX_ATTEMPTS) {
                    queue.pollFirst()
                } else {
                    head.put("_attempts", attempts)
                }
                persist(ctx)
            }

            if (!ok) {
                Log.w(TAG, "投递失败（第 $attempts 次），稍后重试；剩余 ${pendingCount()} 条")
                // 单线程专用，这里睡不会挡住动作。睡完就退出，等下一次 emit 再触发。
                val wait = BACKOFF_MS[(attempts - 1).coerceIn(0, BACKOFF_MS.size - 1)]
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                return
            }
        }
    }

    private fun peekHead(): JSONObject? = synchronized(lock) { queue.peekFirst() }

    private fun dropHead(ctx: Context) {
        synchronized(lock) {
            queue.pollFirst()
            persist(ctx)
        }
    }

    private fun post(ctx: Context, e: JSONObject): Boolean {
        val token = MplServer.token(ctx)
        if (token.isEmpty()) {
            Log.w(TAG, "桥没配 token，事件不发")
            return false
        }

        // 内部字段不出门
        val body = JSONObject(e.toString()).apply { remove("_attempts") }.toString()
        val bytes = body.toByteArray(Charsets.UTF_8)

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:${MplProtocol.EVENT_PORT}/v1/event").openConnection()
                as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2_000
                readTimeout = 2_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-MPL-Token", token)
                setFixedLengthStreamingMode(bytes.size)
            }
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code == 200 || code == 204) {
                true
            } else {
                Log.w(TAG, "投递失败 HTTP $code")
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "投递异常：${t.javaClass.simpleName} ${t.message}")
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    // ---------------------------------------------------------------- 落盘

    private fun fileOf(ctx: Context) = File(ctx.filesDir, FILE_NAME)

    private fun persist(ctx: Context) {
        runCatching {
            val sb = StringBuilder()
            synchronized(lock) {
                queue.forEach { sb.append(it.toString()).append('\n') }
            }
            fileOf(ctx).writeText(sb.toString())
        }.onFailure { Log.w(TAG, "事件落盘失败：${it.message}") }
    }

    private fun load(ctx: Context) {
        runCatching {
            val f = fileOf(ctx)
            if (!f.exists()) return

            val now = System.currentTimeMillis()
            val alive = f.readLines()
                .mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
                .filter { now - it.optLong("at") <= EXPIRE_MS }
                .takeLast(MAX_QUEUE)

            synchronized(lock) {
                queue.clear()
                alive.forEach { queue.addLast(it) }
            }
            if (alive.isNotEmpty()) {
                Log.i(TAG, "读回 ${alive.size} 条未投递事件")
                scheduleDrain()
            }
        }.onFailure { Log.w(TAG, "事件读回失败：${it.message}") }
    }
}
