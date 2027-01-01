package com.nexus.agent.copilot

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.nexus.agent.agent.LlmClient
import com.nexus.agent.agent.LlmClientFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * 副驾驶的「眼睛」—— 把当前屏幕截图塞进大模型请求。
 *
 * 1.0.4：本地 Qwen2-VL（:vision 子进程）已随识图链路隔离，这里只走**云端多模态**：
 * 主模型（如 deepseek-flash）能看图就直接带图；不能看图就降级纯文本并在回复里注明
 * 「本轮未读取屏幕」。
 *
 * 截图统一压到 [MAX_DIM] 长边、JPEG q[QUALITY]，Base64 后约 200KB，避免请求体过大。
 */
object CopilotVision {

    private const val TAG = "CopilotVision"

    /** 送模型的截图最长边（像素）。太大会拖慢云端请求 */
    private const val MAX_DIM = 900

    /** JPEG 压缩质量 */
    private const val QUALITY = 78

    /** 云端失败原因（显式分类，不再统一 null 静默吞掉） */
    enum class CloudError(val label: String) {
        /** 视觉与主 provider 都没有 Key */
        NoKey("未配置 Key"),

        /** 401 / 403 */
        AuthError("授权失败（401/403）"),

        /** 超时 / DNS / 断网 / 其它 HTTP 错误 */
        NetworkError("连接失败"),

        /** 200 但内容为空 */
        EmptyReply("模型返回空内容")
    }

    /** 云端请求结果（要么带内容，要么带明确的失败分类） */
    sealed class CloudResult {
        data class Ok(
            val text: String,
            val provider: String,
            val model: String,
            val usedVision: Boolean
        ) : CloudResult()

        data class Fail(
            val error: CloudError,
            val detail: String? = null
        ) : CloudResult()
    }

    /** 一次图文问答的结果 */
    data class Answer(
        val raw: String?,
        /** "cloud" / "none" —— 供日志与 UI 提示 */
        val source: String,
        /** 本轮是否真的把截图喂给了模型（false = 纯文本回复） */
        val usedVision: Boolean = false,
        /** 实际使用的模型标识（provider/model），供日志 */
        val modelLabel: String = "",
        /** 需要追加给用户的提示（如「本轮未读取屏幕」），空串表示无 */
        val notice: String = "",
        /** 失败分类（仅 source=="none" 时有值） */
        val error: CloudError? = null,
        /** 失败细节（HTTP 状态码 / 异常名），供日志与错误提示 */
        val errorDetail: String? = null
    ) {
        val ok: Boolean get() = !raw.isNullOrBlank()
    }

    /**
     * 图文问答（云端多模态）。
     *
     * @param systemPrompt   系统提示词（身份声明 / 工具清单 / JSON 契约）
     * @param userText       用户这句话
     * @param bitmap         当前屏幕截图（null = 没截到 / 敏感界面不截）
     * @param localPrompt    1.0.4 起本地模型已移除，保留参数仅为兼容旧调用方
     * @param localTextPrompt 同上
     * @param preferCloud    同上
     * @param history        多轮历史（最近的在最后）
     * @param noShotHint     没截到屏幕的具体原因（只影响提示文案）
     * @param onStage        阶段回调（主线程 UI 用）
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun ask(
        context: Context,
        systemPrompt: String,
        userText: String,
        bitmap: Bitmap?,
        localPrompt: String = "",
        localTextPrompt: String = "",
        preferCloud: Boolean = false,
        history: List<LlmClient.Message> = emptyList(),
        noShotHint: String? = null,
        onStage: ((String) -> Unit)? = null
    ): Answer {
        if (bitmap == null) VisionRoute.logShotFailed(noShotHint)

        // 云端（可能是视觉，也可能是纯文本降级）
        return when (val cloud = askCloud(context, systemPrompt, userText, bitmap, history)) {
            is CloudResult.Ok -> Answer(
                raw = cloud.text,
                source = "cloud",
                usedVision = cloud.usedVision,
                modelLabel = "${cloud.provider}/${cloud.model}",
                notice = when {
                    cloud.usedVision -> ""
                    !LlmClientFactory.supportsVision(cloud.provider, cloud.model) -> TEXT_ONLY_NOTICE
                    // 模型支持视觉，但这轮没截到图
                    else -> noShotNotice(noShotHint)
                }
            )

            is CloudResult.Fail -> {
                Log.w(TAG, "云端失败：${cloud.error.label} 细节=${cloud.detail ?: "-"}")
                Answer(
                    raw = null,
                    source = "none",
                    error = cloud.error,
                    errorDetail = cloud.detail
                )
            }
        }
    }

    /**
     * 云端请求：视觉 provider 优先 → 主 provider 兜底 → 不支持视觉就纯文本。
     *
     * 四种失败原因分别返回，UI 能给出「没配 Key」「401」「网络」这类可执行提示。
     */
    private suspend fun askCloud(
        context: Context,
        systemPrompt: String,
        userText: String,
        bitmap: Bitmap?,
        history: List<LlmClient.Message> = emptyList()
    ): CloudResult = withContext(Dispatchers.IO) {
        val visionProvider = LlmClientFactory.getEffectiveVisionProvider(context)
        var provider = visionProvider
        var (apiKey, _, model) = LlmClientFactory.getConfig(context, visionProvider)

        if (apiKey.isBlank()) {
            // 显式指定的视觉 provider 没配 Key → 回退主 provider
            val main = LlmClientFactory.getProvider(context)
            if (main != visionProvider) {
                val cfg = LlmClientFactory.getConfig(context, main)
                Log.i(TAG, "视觉 provider($visionProvider) 无 Key，回退主 provider=$main")
                provider = main
                apiKey = cfg.first
                model = cfg.third
            }
        }
        if (apiKey.isBlank()) {
            Log.w(TAG, "云端无 Key：视觉=$visionProvider 主=${LlmClientFactory.getProvider(context)}")
            return@withContext CloudResult.Fail(
                CloudError.NoKey,
                "视觉=$visionProvider 主=${LlmClientFactory.getProvider(context)}"
            )
        }

        val canVision = LlmClientFactory.supportsVision(provider, model)
        val sendImage = bitmap != null && canVision
        VisionRoute.log(
            hasShot = bitmap != null,
            choice = if (sendImage) VisionRoute.Choice.CLOUD_VISION else VisionRoute.Choice.CLOUD_TEXT,
            detail = if (sendImage) "provider=$provider model=$model"
            else "provider=$provider model=$model 不支持视觉"
        )

        val parts = mutableListOf<LlmClient.ContentPart>()
        if (sendImage) {
            val shot = bitmap!!
            val b64 = toBase64(shot)
            if (b64 == null) {
                return@withContext CloudResult.Fail(CloudError.EmptyReply, "截图编码失败")
            }
            parts.add(
                LlmClient.ContentPart(
                    type = "image_url",
                    imageUrl = "data:image/jpeg;base64,$b64"
                )
            )
        }
        parts.add(LlmClient.ContentPart(type = "text", text = userText))

        // 不支持视觉时，必须换掉「你能看到屏幕」的声明，否则模型会对着空气描述画面。
        val name = CopilotConfig.assistantName(context)
        val system = if (sendImage) {
            systemPrompt
        } else {
            systemPrompt.replace(visionHeader(name), textOnlyHeader(name))
        }

        try {
            val client = LlmClientFactory.create(provider, context)
            Log.i(TAG, "云端请求 provider=$provider model=$model 图=$sendImage")
            val messages = buildList {
                add(LlmClient.Message("system", system))
                if (history.isNotEmpty()) {
                    Log.i(TAG, "带上历史 ${history.size / 2} 轮")
                    addAll(history)
                }
                add(LlmClient.Message("user", parts))
            }
            val raw = client.chat(messages).trim()
            if (raw.isBlank()) {
                CloudResult.Fail(CloudError.EmptyReply, "${provider}/${model} 返回空")
            } else {
                CloudResult.Ok(raw, provider, model, sendImage)
            }
        } catch (e: LlmClient.ApiException) {
            val kind = if (e.statusCode == 401 || e.statusCode == 403) {
                CloudError.AuthError
            } else {
                CloudError.NetworkError
            }
            Log.w(TAG, "云端 HTTP ${e.statusCode} → ${kind.label}")
            CloudResult.Fail(kind, "HTTP ${e.statusCode}: ${e.responseBody.take(120)}")
        } catch (e: Throwable) {
            Log.w(TAG, "云端请求异常 → ${CloudError.NetworkError.label}：${e.javaClass.simpleName} ${e.message}")
            CloudResult.Fail(
                CloudError.NetworkError,
                "${e.javaClass.simpleName}: ${e.message?.take(100) ?: ""}"
            )
        }
    }

    /**
     * Bitmap → Base64（按 [MAX_DIM] 缩放后 JPEG 压缩）。不回收传入的 bitmap。
     */
    fun toBase64(bitmap: Bitmap): String? = try {
        val maxEdge = maxOf(bitmap.width, bitmap.height)
        val scaled = if (maxEdge > MAX_DIM) {
            val ratio = MAX_DIM.toFloat() / maxEdge
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        } else {
            null
        }
        val target = scaled ?: bitmap
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
        val bytes = out.toByteArray()
        out.close()
        if (scaled != null && scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        Log.d(TAG, "截图编码 ${target.width}x${target.height} → ${bytes.size / 1024}KB")
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    } catch (e: Throwable) {
        Log.e(TAG, "截图编码失败", e)
        null
    }

    // ---------------------------------------------------------------- 提示词

    /**
     * 身份声明：让模型知道自己「看得见」屏幕。
     */
    fun visionHeader(name: String): String =
        "你是$name AI 助手。你可以看到用户当前的手机屏幕截图。请结合屏幕内容回答用户的问题。" +
            "如果用户问你\u201C屏幕里是什么\u201D或\u201C我现在在干嘛\u201D，请根据截图直接回答。"

    /** 纯文本降级时替换掉 [visionHeader]，防止模型对着空气描述画面 */
    fun textOnlyHeader(name: String): String =
        "你是$name AI 助手。本轮没有屏幕截图，你看不到屏幕内容；" +
            "请不要假装看得见，也不要描述画面，只根据用户文字回答。"

    /** 模型不支持视觉时的用户提示 */
    const val TEXT_ONLY_NOTICE = "（注意：当前模型不支持视觉，本轮未读取屏幕，仅纯文本回复）"

    /** 有视觉能力但这轮没截到图时的用户提示 */
    const val NO_SHOT_NOTICE = "（注意：本轮没截到屏幕，仅纯文本回复）"

    /** 截到了图，但没人看得懂（云端模型不支持视觉）时的提示 */
    const val NO_VISION_NOTICE = "（注意：本轮没看成屏幕，仅纯文本回复）"

    /**
     * 没截到图时的提示，带上具体原因。
     */
    private fun noShotNotice(hint: String?): String =
        if (hint.isNullOrBlank()) NO_SHOT_NOTICE
        else "（注意：本轮没截到屏幕——$hint，只能纯文本回复）"

    /**
     * 完整系统提示词：视觉 + 工具 Schema + JSON 输出契约。
     */
    fun buildFullSystemPrompt(
        toolSchemaJson: String,
        foregroundApp: String?,
        assistantName: String = CopilotConfig.DEFAULT_ASSISTANT_NAME,
        chatty: Boolean = false
    ): String = buildString {
        append(visionHeader(assistantName)).append("\n\n")
        append("当前前台应用：").append(foregroundApp ?: "未知").append("\n\n")
        // 0.9.0 批次三：自动化关掉时一行工具 Schema 都不给，直接换成纯对话契约。
        if (toolSchemaJson.isBlank()) {
            append(com.nexus.agent.system.AutomationPolicy.PURE_CHAT_RULE).append("\n\n")
            append("【输出格式】必须只输出一个 JSON 对象，不要 Markdown 代码块、不要额外解释：\n")
            append("{\"type\":\"chat\",\"reply\":\"你的回答\"}\n\n")
            append("规则：\n")
            if (chatty) {
                append("- reply 是你对用户说的话，口语化，一般 1~3 句；不要用列表、加粗、标题；\n")
            } else {
                append("- reply 是你对用户说的话，口语化、不超过 40 个字；\n")
            }
            append("- 永远不要输出 action 或 task 类型，也不要提「工具」「执行」这些词；\n")
            append("- 用户要你做事时，告诉他具体点哪一屏的哪个按钮。")
            return@buildString
        }
        append("你可调用的工具（JSON Schema）：\n")
        append(toolSchemaJson).append("\n\n")
        append("【输出格式】必须只输出一个 JSON 对象，不要 Markdown 代码块、不要额外解释：\n")
        append("1) 普通聊天 / 吐槽 / 回答问题：\n")
        append("{\"type\":\"chat\",\"reply\":\"哈哈，被炸飞了吧\"}\n")
        append("2) 让某个工具做一件事（单步操作，如打开应用、返回、滑动、点击文字）：\n")
        append("{\"type\":\"action\",\"tool\":\"open_app\",\"params\":{\"appName\":\"抖音\"},\"reply\":\"好的，正在为你打开抖音\"}\n")
        append("3) 需要多步才能完成的任务（如\u201C帮我把原神的每日委托领了\u201D\u201C去设置里连上 WiFi\u201D）：\n")
        append("{\"type\":\"task\",\"goal\":\"打开设置并连接 WiFi\",\"reply\":\"好，我去弄\"}\n\n")
        append("规则：\n")
        if (chatty) {
            append("- reply 是你对用户说的话，口语化，一般 1~3 句；不要用列表、加粗、标题；\n")
        } else {
            append("- reply 是你对用户说的话，口语化、不超过 40 个字；\n")
        }
        append("- 能用单步工具解决就别用 task；打开应用一律用 open_app；\n")
        append("- 参数值必须是字符串 / 数字，不要写表达式；\n")
        append("- 如果用户只是闲聊、感慨、提问，一律 chat，不要硬找工具。")
    }
}
