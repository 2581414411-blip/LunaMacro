package com.nexus.agent.bridge

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 桥的本地指标（0.9.36 新增）。
 *
 * ## 为什么要它
 *
 * 0.9.35 之前，桥只有 `MplLog` 的逐条流水，没有聚合。于是「成功率 92%」这种话
 * 谁都能说，没人能证明 —— 而**没有基线的优化等于赌博**：
 * 后面加自学习、加小模型，改完根本不知道是变好还是变坏。
 *
 * ## 三条边界
 *
 * 1. **不上传**。写 `filesDir/mpl_metrics-yyyyMMdd.jsonl`，只在本机。
 * 2. **不存内容**。只有动作名、结果码、耗时、`changed` 三态，没有文字、没有包名。
 * 3. **有大小上限**。单文件 2MB、保留 7 天 —— 否则长跑半年会把手机填满。
 *
 * ## 重复点击率为什么是红线
 *
 * 它的定义是「同一个请求 id 实际执行了不止一次」。这个数不为 0，
 * 说明幂等账本或 `changed` 语义有洞，其余指标全部不可信 —— 因为
 * 「成功率 95%」里可能有一半是重复点出来的。
 */
object MplMetrics {

    private const val TAG = "MplMetrics"
    private const val KEEP_DAYS = 7
    private const val MAX_BYTES = 2L * 1024 * 1024

    private class Stat {
        var total = 0
        var ok = 0
        var needHuman = 0
        var unknown = 0
        var nullChanged = 0
        var sumMs = 0L
        var maxMs = 0L
    }

    private val stats = ConcurrentHashMap<String, Stat>()
    private val lock = Any()

    @Volatile
    private var loadedDay: String = ""

    private fun dayKey(now: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(now))

    /** 当天键（给 `GET /v1/metrics` 用：让对端知道这份聚合覆盖哪一天） */
    fun today(): String = dayKey()

    private fun fileOf(ctx: Context, day: String) = File(ctx.filesDir, "mpl_metrics-$day.jsonl")

    /**
     * 记一条动作结果。
     *
     * @param changed `changed` 三态；没有这个概念的动作传 null
     * @param waitedMs settle 实际等待；没有传 -1
     */
    fun record(
        ctx: Context,
        action: String,
        ok: Boolean,
        code: String?,
        ms: Long,
        changed: Boolean? = null,
        waitedMs: Long = -1
    ) {
        val day = dayKey()
        ensureLoaded(ctx, day)

        val st = stats.getOrPut(action) { Stat() }
        synchronized(st) {
            st.total++
            if (ok) st.ok++
            when (code) {
                MplProtocol.Code.NEED_HUMAN -> st.needHuman++
                MplProtocol.Code.UNKNOWN_RESULT, MplProtocol.Code.TIMEOUT -> st.unknown++
            }
            if (changed == null && action == "click_text") st.nullChanged++
            st.sumMs += ms
            if (ms > st.maxMs) st.maxMs = ms
        }

        appendLine(ctx, day, action, ok, code, ms, changed, waitedMs)
        prune(ctx)
    }

    /** 聚合快照（给 health / 设置页用） */
    fun snapshot(): JSONObject {
        val out = JSONObject()
        for ((action, st) in stats) {
            synchronized(st) {
                out.put(
                    action,
                    JSONObject().apply {
                        put("total", st.total)
                        put("ok", st.ok)
                        put("rate", if (st.total == 0) 0.0 else st.ok.toDouble() / st.total)
                        put("needHuman", st.needHuman)
                        put("unknown", st.unknown)
                        put("nullChanged", st.nullChanged)
                        put("avgMs", if (st.total == 0) 0L else st.sumMs / st.total)
                        put("maxMs", st.maxMs)
                    }
                )
            }
        }
        return out
    }

    // ---------------------------------------------------------------- 落盘

    private fun appendLine(
        ctx: Context,
        day: String,
        action: String,
        ok: Boolean,
        code: String?,
        ms: Long,
        changed: Boolean?,
        waitedMs: Long
    ) {
        runCatching {
            val f = fileOf(ctx, day)
            if (f.exists() && f.length() > MAX_BYTES) return
            val line = JSONObject().apply {
                put("at", System.currentTimeMillis())
                put("a", action)
                put("ok", if (ok) 1 else 0)
                if (code != null) put("c", code)
                put("ms", ms)
                if (changed != null) put("ch", if (changed) 1 else 0) else put("ch", -1)
                if (waitedMs >= 0) put("w", waitedMs)
            }.toString()
            f.appendText(line + "\n")
        }.onFailure { Log.w(TAG, "指标写入失败：${it.message}") }
    }

    /** 只重建「当天」的聚合：跨天的历史值意义不大，保留文件是为了查具体某次 */
    private fun ensureLoaded(ctx: Context, day: String) {
        if (loadedDay == day) return
        synchronized(lock) {
            if (loadedDay == day) return
            stats.clear()
            val f = fileOf(ctx, day)
            if (f.exists()) {
                runCatching {
                    f.forEachLine { line ->
                        val o = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                        val action = o.optString("a")
                        if (action.isEmpty()) return@forEachLine
                        val st = stats.getOrPut(action) { Stat() }
                        st.total++
                        if (o.optInt("ok") == 1) st.ok++
                        when (o.optString("c")) {
                            MplProtocol.Code.NEED_HUMAN -> st.needHuman++
                            MplProtocol.Code.UNKNOWN_RESULT, MplProtocol.Code.TIMEOUT -> st.unknown++
                        }
                        if (o.optInt("ch", -1) == -1 && action == "click_text") st.nullChanged++
                        val ms = o.optLong("ms")
                        st.sumMs += ms
                        if (ms > st.maxMs) st.maxMs = ms
                    }
                }.onFailure { Log.w(TAG, "指标读回失败：${it.message}") }
            }
            loadedDay = day
        }
    }

    /** 删掉超过 7 天的文件；顺手处理跨天（loadedDay 变了就重建） */
    private fun prune(ctx: Context) {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 60 * 60 * 1000
        runCatching {
            ctx.filesDir.listFiles { f ->
                f.name.startsWith("mpl_metrics-") && f.lastModified() < cutoff
            }?.forEach { it.delete() }
        }
    }
}
