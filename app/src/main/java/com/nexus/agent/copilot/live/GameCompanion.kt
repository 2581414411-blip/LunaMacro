package com.nexus.agent.copilot.live

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.nexus.agent.accessibility.NexusAccessibilityService
import com.nexus.agent.agent.LlmClient
import com.nexus.agent.agent.LlmClientFactory
import com.nexus.agent.agent.ScreenCapture
import com.nexus.agent.copilot.CopilotConfig
import com.nexus.agent.overlay.CopilotIslandOverlay
import com.nexus.agent.speech.TtsSpeaker
import com.nexus.agent.userservice.NexusForegroundService
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.abs

/**
 * 游戏陪玩（1.0.3）：她的眼睛和嘴，全在手机里自己闭环。
 *
 * ## 一条链路
 *  无障碍截屏 → 画面变化检测 → 云端 `deepseek-flash`（图 + 提示词）→
 *  解析 `{bubble, speak}` → 灵动岛气泡 + 系统 TTS 外放。
 *
 * ## 为什么节奏放在这一层
 * 不打游戏的时候她不该一直刷 API：两句之间至少 [CompanionConfig.minIntervalMs]；
 * 画面几乎不动就憋着（但憋到 [CompanionConfig.maxSilenceMs] 也要说一句，不然一局下来她
 * 一声不吭）；和最近说过的话太像就丢掉重来。这几条规则和 PC 端 engine.py 同源。
 *
 * ## 敏感界面
 * 自己的界面、系统界面、支付/聊天类 App 整包跳过；界面里出现密码框也跳过。
 * 截图会传到云端，这一步宁可多跳过也别把不该看的东西发出去。
 *
 * ## 线程
 * 一个后台守护线程跑循环；start/stop 幂等。不进后台服务 —— 由调用方拉
 * [NexusForegroundService] 保活（直播/游戏时宏月在后台）。
 */
object GameCompanion {

    private const val TAG = "GameCompanion"

    /** 截图最长边（云端看图够用，且控制上传体积） */
    private const val FRAME_MAX_SIDE = 720
    private const val JPEG_QUALITY = 70

    /** 两次截屏（不是说话）之间的最小间隔 */
    private const val FRAME_INTERVAL_MS = 1_200L

    /** 灰度签名边长：16×16 足够判断"画面变没变" */
    private const val SIG_N = 16

    /** 画面平均绝对差超过它才算"动了"（0~255 灰度） */
    private const val MOTION_THRESHOLD = 4.0

    private const val MAX_LOG = 20
    private const val MAX_SIMILAR = 0.75
    private const val ERROR_BACKOFF_MS = 15_000L

    /** 这些包名整包不截不发：支付、聊天、系统设置 */
    private val SENSITIVE_PACKAGES = setOf(
        "com.eg.android.AlipayGphone",
        "com.tencent.mm",
        "com.android.settings"
    )

    /** 人设（1.0.4：名字读设置页「助手身份」，不再写死） */
    private fun persona(ctx: Context): String =
        "你是${CopilotConfig.assistantName(ctx)}，一个二十出头、话不多但不冷场的女生，" +
            "正坐在朋友旁边看他打手机游戏。" +
            "你只看屏幕，不碰他的手机，也不指挥他怎么打。"

    // ---------------------------------------------------------------- 状态

    @Volatile private var appCtx: Context? = null
    @Volatile private var running = false

    /**
     * 世代号：start 一次 +1、stop 一次 +1。
     *
     * 防的是「stop 后立刻 start」的竞态：旧线程还没从 sleep/interrupt 里退出来，
     * running 又被置回 true，两个循环会同时跑（两倍 API 调用、两句话叠着出）。
     * 旧线程看到 gen != generation 就安静退出，不碰状态字段。
     */
    @Volatile private var generation = 0
    @Volatile private var phase = "未启动"
    @Volatile private var spokenCount = 0
    @Volatile private var errorCount = 0
    @Volatile private var lastError = ""
    @Volatile private var lastLine = ""
    @Volatile private var lastMotion = 0.0
    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastSpokenAt = 0L

    private var thread: Thread? = null
    private var tts: TtsSpeaker? = null
    private val recentSays = ArrayDeque<String>()
    private val recentLog = ArrayDeque<String>()

    data class Status(
        val running: Boolean,
        val phase: String,
        val spoken: Int,
        val errors: Int,
        val lastError: String,
        val lastLine: String,
    )

    fun status(): Status = Status(
        running = running,
        phase = phase,
        spoken = spokenCount,
        errors = errorCount,
        lastError = lastError,
        lastLine = lastLine,
    )

    fun recentLines(): List<String> = synchronized(recentLog) { recentLog.toList() }

    fun isRunning(): Boolean = running

    /** 冷启动时调用：开关开着才起 */
    fun startIfEnabled(context: Context) {
        if (CompanionConfig.isEnabled(context)) start(context)
    }

    // ---------------------------------------------------------------- 启停

    fun start(context: Context): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx
        if (running) return true

        // 打游戏时宏月在后台：没有前台服务顶着，进程会被冻结，循环直接停摆
        runCatching {
            if (!NexusForegroundService.isRunning()) NexusForegroundService.start(ctx)
        }.onFailure { Log.w(TAG, "拉起前台服务失败", it) }

        running = true
        phase = "启动中"
        generation += 1
        val gen = generation
        thread = Thread({ loop(gen) }, "luna-game-companion").apply {
            isDaemon = true
            start()
        }
        log("启动")
        return true
    }

    fun stop() {
        if (!running && thread == null) return
        running = false
        generation += 1
        thread?.interrupt()
        thread = null
        phase = "已停止"
        log("停止")
    }

    /** 设置页「试一句」：不走云端，直接出气泡 + 外放 */
    fun sayNow(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        say(t, t)
    }

    // ---------------------------------------------------------------- 主循环

    private fun loop(gen: Int) {
        var prevSig: ByteArray? = null
        var lastSpoke = 0L
        var backoffUntil = 0L
        try {
            while (running && gen == generation) {
                val ctx = appCtx
                if (ctx == null || !CompanionConfig.isEnabled(ctx)) {
                    phase = "开关已关"
                    break
                }
                if (!NexusAccessibilityService.isBound()) {
                    phase = "等无障碍服务"
                    pause(1_500)
                    continue
                }

                val now = System.currentTimeMillis()
                val minInt = CompanionConfig.minIntervalMs(ctx)
                val maxSil = CompanionConfig.maxSilenceMs(ctx)

                if (now - lastSpoke < minInt) {
                    phase = "冷却中"
                    pause(800)
                    continue
                }
                if (now < backoffUntil) {
                    phase = "出错退避中"
                    pause(800)
                    continue
                }

                // --- 看一眼
                val bitmap = ScreenCapture.captureBitmap(FRAME_MAX_SIDE)
                if (bitmap == null) {
                    phase = "截不到屏：" + (ScreenCapture.lastFailureReason ?: "未知")
                    pause(1_500)
                    continue
                }
                lastFrameAt = now

                val sig = signature(bitmap)
                val mv = motionOf(prevSig, sig)
                prevSig = sig
                lastMotion = mv

                if (mv < MOTION_THRESHOLD && lastSpoke > 0 && now - lastSpoke < maxSil) {
                    phase = String.format(Locale.US, "画面没动（%.1f）", mv)
                    bitmap.recycle()
                    pause(FRAME_INTERVAL_MS)
                    continue
                }

                // --- 敏感界面不看
                if (isSensitive(ctx)) {
                    phase = "敏感界面，跳过"
                    bitmap.recycle()
                    pause(1_200)
                    continue
                }

                // --- 问云端
                phase = "看图…"
                val reply: String
                try {
                    reply = askCloud(ctx, bitmap)
                } catch (e: Throwable) {
                    bitmap.recycle()
                    errorCount++
                    lastError = (e.message ?: e.javaClass.simpleName).take(80)
                    backoffUntil = System.currentTimeMillis() + ERROR_BACKOFF_MS
                    phase = "出错：$lastError"
                    log("出错：$lastError")
                    pause(1_500)
                    continue
                }
                bitmap.recycle()

                val (bubble, speak) = parseReply(reply)
                if (bubble.isEmpty()) {
                    phase = "她没说话"
                    pause(FRAME_INTERVAL_MS)
                    continue
                }
                if (tooSimilar(bubble)) {
                    phase = "和上一句太像，跳过"
                    pause(FRAME_INTERVAL_MS)
                    continue
                }

                say(bubble, speak)
                lastSpoke = System.currentTimeMillis()
                lastSpokenAt = lastSpoke
                spokenCount++
                phase = "刚说完"
                pause(FRAME_INTERVAL_MS)
            }
        } catch (_: InterruptedException) {
            // stop() 打断
        } catch (e: Throwable) {
            errorCount++
            lastError = (e.message ?: e.javaClass.simpleName).take(80)
            Log.e(TAG, "循环异常", e)
        }
        // 只有当前世代的退出才允许改状态；旧线程（被新一次 start 顶掉）安静离场
        if (gen == generation) {
            running = false
            phase = "已停止"
        }
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // 让循环条件去判断；这里不吞掉标志，直接返回
            Thread.currentThread().interrupt()
        }
    }

    // ---------------------------------------------------------------- 说话

    private fun say(bubble: String, speak: String) {
        val ctx = appCtx ?: return
        val speech = speak.ifBlank { bubble }

        synchronized(recentSays) {
            recentSays.addLast(bubble)
            while (recentSays.size > 6) recentSays.removeFirst()
        }
        lastLine = bubble
        log("说：$bubble")

        if (CompanionConfig.isBubbleEnabled(ctx)) {
            runCatching { CopilotIslandOverlay.speak(bubble) }
                .onFailure { Log.w(TAG, "气泡失败", it) }
        }
        if (CompanionConfig.isTtsEnabled(ctx)) {
            val speaker = tts ?: TtsSpeaker(ctx).also {
                it.init()
                tts = it
            }
            runCatching { speaker.speak(speech) }
                .onFailure { Log.w(TAG, "TTS 失败", it) }
        }
    }

    private fun tooSimilar(text: String): Boolean {
        if (text.isBlank()) return true
        synchronized(recentSays) {
            for (old in recentSays) {
                if (ratio(text, old) >= MAX_SIMILAR) return true
            }
        }
        return false
    }

    private fun ratio(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val sa = a.toSet()
        val sb = b.toSet()
        if (sa.isEmpty() || sb.isEmpty()) return 0.0
        return (sa intersect sb).size.toDouble() / maxOf(sa.size, sb.size)
    }

    // ---------------------------------------------------------------- 云端

    private fun askCloud(ctx: Context, bitmap: Bitmap): String {
        val provider = LlmClientFactory.getProvider(ctx)
        val (key, _, model) = LlmClientFactory.getConfig(ctx, provider)
        if (key.isBlank()) {
            throw IllegalStateException("还没配 API Key（设置 → LLM 配置）")
        }
        if (!LlmClientFactory.supportsVision(provider, model)) {
            throw IllegalStateException("主模型 $model 看不了图，请改用 deepseek-flash")
        }

        val recent = synchronized(recentSays) { recentSays.toList() }
        val message = LlmClient.Message(
            role = "user",
            content = listOf(
                LlmClient.ContentPart(type = "text", text = buildPrompt(ctx, recent)),
                LlmClient.ContentPart(type = "image_url", imageUrl = toDataUri(bitmap))
            )
        )
        val client = LlmClientFactory.create(provider, ctx)
        return runBlocking {
            client.chat(listOf(message), temperature = 0.8, maxTokens = 220)
        }
    }

    private fun buildPrompt(ctx: Context, recent: List<String>): String = buildString {
        append(persona(ctx)).append("\n")
        // 1.0.4：她怎么称呼你
        val addr = CopilotConfig.userAddress(ctx)
        if (addr.isNotBlank()) append("你平时叫他「$addr」。\n")
        append("\n")
        append("这是一张他手机屏幕上的截图（大概率是游戏画面）。看懂画面里正在发生什么，")
        append("像坐在旁边的朋友一样自然地说一句。\n\n")
        append("要求：\n")
        append("- 只依据画面里能看清的东西说；看不清就别编具体细节。\n")
        append("- 不指挥操作、不评价技术好坏、不贬低游戏或队友、不说丧气话。\n")
        append("- 说人话，像随口冒出来的一句；不要每次都用感叹号，不要「哈哈哈哈哈」。\n")
        append("- 不重复最近说过的话；真没什么可说的就换个角度。\n")
        if (recent.isNotEmpty()) {
            append("\n最近说过（别重复）：\n")
            recent.takeLast(5).forEach { append("- ").append(it).append("\n") }
        }
        append("\n只输出一个 JSON，不要解释、不要 markdown 代码块：\n")
        append("{\"bubble\":\"飘在屏幕上的内心话，10~20字\",\"speak\":\"念出来的口语版，8~22字，和 bubble 同一个意思\"}")
    }

    private fun toDataUri(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
    }

    private fun parseReply(text: String): Pair<String, String> {
        val raw = text.trim()
        val m = Regex("\\{[\\s\\S]*\\}").find(raw)
        if (m != null) {
            runCatching {
                val obj = JSONObject(m.value)
                val b = obj.optString("bubble").trim()
                val s = obj.optString("speak").trim()
                if (b.isNotEmpty() || s.isNotEmpty()) {
                    return b.ifEmpty { s } to s.ifEmpty { b }
                }
            }
        }
        val one = raw.replace(Regex("\\s+"), " ").trim('"', '“', '”', '。').take(26)
        return one to one
    }

    // ---------------------------------------------------------------- 敏感界面

    private fun isSensitive(ctx: Context): Boolean {
        val svc = NexusAccessibilityService.getInstance() ?: return true
        val pkg = svc.getCurrentPackageName() ?: return true
        if (pkg == ctx.packageName) return true
        if (pkg == "com.android.systemui") return true
        if (pkg in SENSITIVE_PACKAGES) return true

        // 游戏是 SurfaceView，通常没有无障碍节点树：root == null 不能当成敏感
        val root = svc.getRootNode() ?: return false
        return runCatching { hasPassword(root, 0) }.getOrDefault(true)
    }

    private fun hasPassword(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (node.isPassword) return true
        if (depth >= 12) return false
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (hasPassword(child, depth + 1)) return true
        }
        return false
    }

    // ---------------------------------------------------------------- 画面变化

    private fun signature(bmp: Bitmap): ByteArray {
        val out = ByteArray(SIG_N * SIG_N)
        val w = bmp.width
        val h = bmp.height
        for (y in 0 until SIG_N) {
            val py = (h - 1) * y / (SIG_N - 1)
            for (x in 0 until SIG_N) {
                val px = (w - 1) * x / (SIG_N - 1)
                val c = bmp.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                out[y * SIG_N + x] = ((r * 3 + g * 6 + b) / 10).toByte()
            }
        }
        return out
    }

    private fun motionOf(a: ByteArray?, b: ByteArray): Double {
        if (a == null || a.size != b.size) return 255.0
        var sum = 0
        for (i in a.indices) {
            sum += abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
        }
        return sum.toDouble() / a.size
    }

    // ---------------------------------------------------------------- 日志

    private fun log(line: String) {
        val stamp = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis()).toString()
        synchronized(recentLog) {
            recentLog.addFirst("$stamp  $line")
            while (recentLog.size > MAX_LOG) recentLog.removeLast()
        }
        Log.i(TAG, line)
    }

    /** 给设置页展示的最近动作（诊断用） */
    fun debugState(): String {
        val ago = if (lastSpokenAt > 0) (System.currentTimeMillis() - lastSpokenAt) / 1000 else -1
        return "motion=${String.format(Locale.US, "%.1f", lastMotion)} " +
            "frameAge=${if (lastFrameAt > 0) (System.currentTimeMillis() - lastFrameAt) / 1000 else -1}s " +
            "spokeAgo=${ago}s"
    }
}
