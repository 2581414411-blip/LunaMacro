package com.nexus.agent.copilot

import android.util.Log

/**
 * 视觉路由记账 —— 「这一轮到底有没有人看屏幕」的唯一记账处。
 *
 * 1.0.4 起本地识图隔离后，只剩三条路：
 *  - [Choice.CLOUD_VISION]：云端多模态看图；
 *  - [Choice.UI_TEXT]：无障碍文字直读（有字就不截图）；
 *  - [Choice.CLOUD_TEXT]：纯文本 —— **这一轮没人看屏幕**，日志里最该被盯着的取值。
 *
 * 日志格式（grep `[路由]` 可见）：
 * ```
 * [路由] 截图存在=true, 最终选择=CloudVision ｜ provider=deepseek model=deepseek-flash
 * [路由] 截图失败，降级纯文本 —— 原因=无障碍未连接
 * ```
 */
object VisionRoute {

    /** 和 [CopilotVision] 用同一个 TAG，logcat 过滤 `CopilotVision` 能一网打尽 */
    const val TAG = "CopilotVision"

    /** 这一轮最终选了哪条通道 */
    enum class Choice(val label: String) {
        /** 云端多模态模型看图 */
        CLOUD_VISION("CloudVision"),

        /** 纯文本 —— **这一轮没人看屏幕**，日志里最该被盯着的取值 */
        CLOUD_TEXT("CloudText"),

        /** 无障碍文字直读：屏幕上有字就不截图，几百毫秒拿到内容 */
        UI_TEXT("UiText")
    }

    /** 把截图翻成一句话描述（少数仍需要先描述再喂纯文本模型的场景用） */
    const val SCREEN_DESCRIBE_PROMPT =
        "请用中文描述这张手机截图里正在显示什么：这是什么应用或界面、主要内容是什么、" +
            "用户大概在做什么。只输出两三句描述，不要输出 JSON，不要列坐标，不要逐个分析按钮。"

    /** 描述结果注入提示词前的长度上限（再长会把角色 LLM 的上下文挤走） */
    const val SCREEN_DESC_MAX = 240

    /**
     * 拼一行路由日志（不打印）。
     *
     * 纯字符串入参是刻意的：单测里不需要初始化任何模型就能验格式。
     */
    internal fun routeLine(hasShot: Boolean, choice: String): String =
        "[路由] 截图存在=$hasShot, 最终选择=$choice"

    /**
     * 打一条完整路由日志并原样返回。
     *
     * @param detail 附加说明（模型名 / 降级原因），非必填
     */
    fun log(hasShot: Boolean, choice: Choice, detail: String? = null): String {
        val line = routeLine(hasShot, choice.label)
        val full = if (detail.isNullOrBlank()) line else "$line ｜ $detail"
        Log.i(TAG, full)
        return full
    }

    /** 截图失败：这一轮注定纯文本，先把原因摆出来 */
    fun logShotFailed(reason: String? = null): String {
        val line = "[路由] 截图失败，降级纯文本"
        Log.w(TAG, if (reason.isNullOrBlank()) line else "$line —— 原因=$reason")
        return line
    }

    /**
     * 截干净模型输出，压成一段短文本。
     */
    fun cleanScreenDescription(raw: String?): String? {
        var s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        listOf(
            "这张图片显示的是", "这张图片显示", "这张截图显示的是", "这张截图显示",
            "图片内容：", "图片内容:", "描述：", "描述:", "画面描述：", "画面描述:"
        ).forEach { s = s.removePrefix(it) }
        s = s.replace(Regex("\\s+"), " ").trim()
        s = s.trimStart('：', ':', '，', ',', ' ').trim('"', '\'', '“', '”', '「', '」', '：', ':')
        if (s.isEmpty()) return null
        return if (s.length > SCREEN_DESC_MAX) s.take(SCREEN_DESC_MAX) + "…" else s
    }
}
