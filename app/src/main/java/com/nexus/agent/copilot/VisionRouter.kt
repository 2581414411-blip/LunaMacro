package com.nexus.agent.copilot

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.nexus.agent.agent.LlmClient
import com.nexus.agent.agent.LlmClientFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 视觉路由 —— 用户发来的那张图「到底由谁看」，统一走这里。
 *
 * 1.0.4：本地识图（Qwen2-VL / MNN / `:vision` 子进程）整条链路已隔离到 `isolated/`，
 * 这里只剩一条腿：**云端多模态**。
 *
 * ```
 * Cloud_VL → 有独立视觉 Key（或主模型自己能看图）
 * Failed   → 没配能看图的模型 / Key 错 / 超时 / 断网
 * ```
 *
 * 约定不变：无论走哪条腿，最终只产出**一段文字描述**拼进用户原话，
 * 纯文本主模型永远不会收到 base64。
 */
object VisionRouter {

    /** 全链路日志 TAG */
    private const val TAG = "VisionRoute"

    /**
     * 发图全链路排障用的统一 TAG（0.9.9）。
     *
     * 排查「发了图她装傻」只需要一条命令：`adb logcat -s VisionDebug`。
     */
    const val DEBUG_TAG = "VisionDebug"

    /** 云端视觉请求超时（秒）。超时就报失败，别让用户干等 */
    private const val CLOUD_TIMEOUT_MS = 25_000L

    /** 云端视觉描述图的提示词 */
    private const val CLOUD_DESCRIBE_PROMPT =
        "请用两三句话客观描述这张图片：画面里有什么、大概在做什么、有什么值得注意的细节。" +
            "不要评价、不要给建议、不要猜测拍摄者的心情。只输出描述本身。"

    /**
     * 一次视觉提取的结果。
     *
     * @param route 走了哪条腿：[Route]
     * @param description 提取出的文字描述（null = 失败，由 [failNotice] 给出人设话术）
     * @param failNotice 失败时注入提示词的说明（route==Failed 时非空）
     * @param detail 附加说明（模型名 / 失败原因），供日志
     * @param failKind 失败分类（决定 UI 红字怎么说）
     * @param userHint 失败时给用户看的**红字系统气泡**文案（route==Failed 时非空）
     */
    data class Result(
        val route: Route,
        val description: String?,
        val failNotice: String? = null,
        val detail: String? = null,
        val failKind: FailKind? = null,
        val userHint: String? = null
    ) {
        val ok: Boolean get() = !description.isNullOrBlank()
    }

    /** 路由结果（LOCAL_VL 仅保留枚举值兼容旧日志，1.0.4 起不会再产生） */
    enum class Route(val label: String) {
        CLOUD_VL("Cloud_VL"),
        LOCAL_VL("Local_VL"),
        FAILED("Failed")
    }

    /**
     * 失败原因。分类的意义在于「用户该改哪里」：
     * 没配能看图的模型要去换模型/填 Key，鉴权失败要去重填 Key，超时要换网络。
     */
    enum class FailKind(val code: String) {
        /** 连图都没有（解码失败 / 位图被回收） */
        NO_BITMAP("no_bitmap"),

        /** 没有能看图的模型可用（主模型纯文本且没配视觉 Key） */
        NO_VISION_AT_ALL("no_vision"),

        /** 云端 401/403：Key 错或过期 */
        CLOUD_AUTH("cloud_auth"),

        /** 云端超时（25s 预算用尽） */
        CLOUD_TIMEOUT("cloud_timeout"),

        /** 云端连不上：DNS / 断网 / 其它 IO */
        CLOUD_NETWORK("cloud_network"),

        /** 云端 200 但内容是空的 */
        CLOUD_EMPTY("cloud_empty"),

        /** 图片编码成 base64 失败 */
        CLOUD_ENCODE("cloud_encode")
    }

    /** 失败时注入提示词的兜底文案（模型据此知道自己没看成） */
    const val FAIL_NOTICE =
        "（系统：用户发了一张图片，但这轮没看成——当前没有能看图的模型或请求失败）"

    /** 给用户看的红字前缀（UI 系统气泡统一用它，方便测试时肉眼/Robot 匹配） */
    const val FAIL_UI_PREFIX = "⚠️ 用户发了一张图片，但视觉解析失败"

    /**
     * 是否走云端视觉（纯函数，供单测）。
     *
     * 规则：有独立视觉 Key 就走云端；否则主模型自己能看图且配了 Key，也能复用主 Key 走云端。
     */
    internal fun shouldUseCloud(
        visionApiKey: String,
        mainCanVision: Boolean,
        mainApiKey: String
    ): Boolean = visionApiKey.isNotBlank() || (mainCanVision && mainApiKey.isNotBlank())

    /**
     * 「现在发一张图，她到底能不能看见？」—— 发图前的现场预检（0.9.10）。
     *
     * 只看配置，不装载模型、不发任何请求。
     */
    data class Readiness(
        val cloudReady: Boolean,
        /** 1.0.4 起本地识图已隔离，恒为 false（字段保留兼容调用方） */
        val localReady: Boolean = false,
        val mainProvider: String,
        val mainModel: String,
        val mainCanVision: Boolean
    ) {
        val ready: Boolean get() = cloudReady || localReady

        /** 给用户看的一句话（ready 时为空） */
        val summary: String
            get() = when {
                ready -> ""
                mainCanVision -> "主模型 $mainModel 本身能看图，但当前没有可用的 Key"
                else -> "主模型 $mainProvider 是纯文本、看不了图；请在设置 → LLM 配置里换成 deepseek-flash"
            }
    }

    fun readiness(context: Context): Readiness {
        val app = context.applicationContext ?: context
        val cloudKey = runCatching { LlmClientFactory.getVisionApiKey(app) }.getOrDefault("")
        val provider = runCatching { LlmClientFactory.getProvider(app) }.getOrDefault("")
        val cfg = runCatching { LlmClientFactory.getConfig(app, provider) }
            .getOrDefault(Triple("", "", ""))
        val canVision = runCatching { LlmClientFactory.supportsVision(provider, cfg.third) }
            .getOrDefault(false)

        val r = Readiness(
            cloudReady = shouldUseCloud(cloudKey, canVision, cfg.first),
            localReady = false,
            mainProvider = provider,
            mainModel = cfg.third,
            mainCanVision = canVision
        )
        Log.d(
            DEBUG_TAG,
            "发图预检: ready=${r.ready} 云端=${r.cloudReady}（视觉Key=${if (cloudKey.isBlank()) "未配" else "已配"}，" +
                "主模型=$provider/${cfg.third} canVision=$canVision）"
        )
        return r
    }

    /**
     * 失败时的红字文案（纯函数，供单测）。
     *
     * 每条都必须回答三件事：① 发生了什么；② 因为什么；③ 该去哪修。
     */
    internal fun userHintOf(kind: FailKind, detail: String? = null): String {
        val why = when (kind) {
            FailKind.NO_BITMAP -> "这张图没读出来"
            FailKind.NO_VISION_AT_ALL -> "当前模型看不了图（主模型不支持视觉，也没配云端视觉 Key）"
            FailKind.CLOUD_AUTH -> "视觉 Key 无效（${detail ?: "401/403"}）"
            FailKind.CLOUD_TIMEOUT -> "看图超时（${detail ?: "25 秒"}）"
            FailKind.CLOUD_NETWORK -> "看图请求连不上（${detail ?: "网络错误"}）"
            FailKind.CLOUD_EMPTY -> "模型返回了空内容"
            FailKind.CLOUD_ENCODE -> "图片编码失败"
        }
        val fix = when (kind) {
            FailKind.NO_VISION_AT_ALL, FailKind.CLOUD_AUTH ->
                "请前往 设置 → LLM 配置：模型用 deepseek-flash 并检查 Key。"
            FailKind.CLOUD_TIMEOUT, FailKind.CLOUD_NETWORK, FailKind.CLOUD_EMPTY ->
                "请检查网络后重发。"
            else -> "请重发一次试试。"
        }
        return "$FAIL_UI_PREFIX（$why），$fix"
    }

    /**
     * 视觉提取的唯一入口：把一张图变成文字描述（云端多模态）。
     *
     * @param bitmap 用户发来的图（不回收，调用方负责）
     */
    suspend fun processImage(context: Context, bitmap: Bitmap?): Result {
        if (bitmap == null || bitmap.isRecycled) {
            val why = if (bitmap == null) "bitmap 为空" else "位图已被回收（recycled）"
            Log.e(DEBUG_TAG, "[断点] 路由层: 没有图可看 —— $why")
            return failed(FailKind.NO_BITMAP, why)
        }

        val cloudKey = LlmClientFactory.getVisionApiKey(context)
        val mainProvider = LlmClientFactory.getProvider(context)
        val mainConfig = LlmClientFactory.getConfig(context, mainProvider)
        val mainCanVision = LlmClientFactory.supportsVision(mainProvider, mainConfig.third)
        val useCloud = shouldUseCloud(cloudKey, mainCanVision, mainConfig.first)

        Log.d(
            DEBUG_TAG,
            "路由层: 检测到图片 ${bitmap.width}×${bitmap.height}（${bitmap.byteCount / 1024}KB），" +
                "主模型=$mainProvider/${mainConfig.third}，是否支持视觉: $mainCanVision，" +
                "云端可用=$useCloud（独立视觉Key=${if (cloudKey.isBlank()) "未配" else "已配(…${cloudKey.takeLast(4)})"}）"
        )

        if (!useCloud) {
            val why = if (cloudKey.isBlank() && !mainCanVision) {
                "无独立视觉 Key，主模型 $mainProvider/${mainConfig.third} 纯文本"
            } else {
                "云端条件不满足（没有可用 Key）"
            }
            Log.w(DEBUG_TAG, "路由层: 跳过云端 —— $why")
            return failed(FailKind.NO_VISION_AT_ALL, why)
        }

        val startedAt = android.os.SystemClock.elapsedRealtime()
        var cloudError: Throwable? = null
        val attempt = runCatching {
            withTimeoutOrNull(CLOUD_TIMEOUT_MS) { describeCloud(context, bitmap) }
        }.onFailure {
            if (it is CancellationException) throw it
            cloudError = it
            Log.e(DEBUG_TAG, "路由层: 云端视觉调用抛异常 ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
        val cost = android.os.SystemClock.elapsedRealtime() - startedAt

        when {
            attempt == null && cloudError != null -> {
                val detail = "${cloudError?.javaClass?.simpleName}: " +
                    (cloudError?.message ?: "").take(80)
                Log.e(DEBUG_TAG, "路由层: ✗ 云端视觉异常中止，耗时 ${cost}ms：$detail")
                return failed(FailKind.CLOUD_NETWORK, detail)
            }
            attempt == null -> {
                val detail = "预算 ${CLOUD_TIMEOUT_MS}ms / 实际 ${cost}ms"
                Log.e(DEBUG_TAG, "路由层: ✗ 云端视觉超时（$detail）")
                return failed(FailKind.CLOUD_TIMEOUT, detail)
            }
            attempt.text != null -> {
                val desc = VisionRoute.cleanScreenDescription(attempt.text) ?: attempt.text.trim()
                Log.d(
                    DEBUG_TAG,
                    "路由层: ✓ 云端视觉成功 HTTP ${attempt.code ?: 200}，耗时 ${cost}ms，" +
                        "描述 ${desc.length} 字：${desc.take(80)}"
                )
                Log.i(TAG, "[视觉] 云端提取成功 route=Cloud_VL，${desc.length} 字：" + desc.take(80))
                return Result(Route.CLOUD_VL, desc, detail = "云端多模态")
            }
            else -> {
                val kind = attempt.kind ?: FailKind.CLOUD_NETWORK
                Log.e(
                    DEBUG_TAG,
                    "路由层: ✗ 云端视觉失败 kind=${kind.code} HTTP=${attempt.code ?: "无"} " +
                        "耗时=${cost}ms：${attempt.reason ?: "未知"}"
                )
                return failed(kind, attempt.reason, attempt.code)
            }
        }
    }

    /** 组装失败结果 */
    private fun failed(kind: FailKind, detail: String?, httpCode: Int? = null): Result {
        val detailText = buildString {
            append(detail.orEmpty())
            if (httpCode != null) append("（HTTP ").append(httpCode).append("）")
        }.trim()
        Log.e(DEBUG_TAG, "[断点] 路由层: ✗ route=Failed kind=${kind.code} —— ${detailText.ifBlank { "未知" }}")
        return Result(
            route = Route.FAILED,
            description = null,
            failNotice = "$FAIL_NOTICE 原因：${kind.code}" +
                if (detailText.isNotBlank()) " —— ${detailText.take(80)}" else "",
            detail = detailText,
            failKind = kind,
            userHint = userHintOf(kind, detailText.ifBlank { null })
        )
    }

    /**
     * 云端多模态：把图直接发给视觉模型，拿文字描述。
     *
     * 独立视觉 Key 优先；没有就用主 provider 的 Key（此时主模型必能看图）。
     */
    private suspend fun describeCloud(context: Context, bitmap: Bitmap): CloudAttempt =
        withContext(Dispatchers.IO) {
            val cloudKey = LlmClientFactory.getVisionApiKey(context)
            val baseUrl = LlmClientFactory.getVisionBaseUrl(context)
            val model = LlmClientFactory.getVisionModel(context)

            val (apiKey, provider, actualModel) = if (cloudKey.isNotBlank()) {
                Triple(cloudKey, "vision", model)
            } else {
                val main = LlmClientFactory.getProvider(context)
                val cfg = LlmClientFactory.getConfig(context, main)
                Triple(cfg.first, main, cfg.third)
            }

            if (apiKey.isBlank()) {
                Log.e(DEBUG_TAG, "路由层: 云端视觉没有可用 Key，放弃")
                return@withContext CloudAttempt(null, null, FailKind.NO_VISION_AT_ALL, "无 Key")
            }

            val b64 = CopilotVision.toBase64(bitmap) ?: run {
                Log.e(DEBUG_TAG, "路由层: 图片编码 base64 失败（图太大或压缩异常）")
                return@withContext CloudAttempt(null, null, FailKind.CLOUD_ENCODE, "base64 编码失败")
            }

            val client = if (cloudKey.isNotBlank()) {
                LlmClient(apiKey = apiKey, baseUrl = baseUrl, modelName = actualModel)
            } else {
                LlmClientFactory.create(provider, context)
            }

            Log.d(
                DEBUG_TAG,
                "路由层: 请求云端视觉 model=$actualModel baseUrl=$baseUrl " +
                    "图=${bitmap.width}×${bitmap.height} b64=${b64.length} 字符"
            )

            val parts = listOf(
                LlmClient.ContentPart(type = "image_url", imageUrl = "data:image/jpeg;base64,$b64"),
                LlmClient.ContentPart(type = "text", text = CLOUD_DESCRIBE_PROMPT)
            )
            val messages = listOf(
                LlmClient.Message("system", "你是图片描述助手，只输出画面描述。"),
                LlmClient.Message("user", parts)
            )
            try {
                val raw = client.chat(messages).trim()
                if (raw.isBlank()) {
                    Log.e(DEBUG_TAG, "路由层: 云端视觉 HTTP 200 但返回空内容")
                    CloudAttempt(null, 200, FailKind.CLOUD_EMPTY, "返回空内容")
                } else {
                    CloudAttempt(raw, 200, null, null)
                }
            } catch (e: LlmClient.ApiException) {
                Log.e(
                    DEBUG_TAG,
                    "路由层: ✗ 云端视觉 HTTP ${e.statusCode} " +
                        "（${httpHint(e.statusCode)}）返回体: ${e.responseBody.take(300)}"
                )
                val kind = when (e.statusCode) {
                    401, 403 -> FailKind.CLOUD_AUTH
                    408, 504 -> FailKind.CLOUD_TIMEOUT
                    else -> FailKind.CLOUD_NETWORK
                }
                CloudAttempt(null, e.statusCode, kind, "HTTP ${e.statusCode}")
            } catch (e: SocketTimeoutException) {
                Log.e(DEBUG_TAG, "路由层: ✗ 云端视觉读超时：${e.message}")
                CloudAttempt(null, null, FailKind.CLOUD_TIMEOUT, "SocketTimeout")
            } catch (e: UnknownHostException) {
                Log.e(DEBUG_TAG, "路由层: ✗ 云端视觉域名解析失败（多半是断网/被墙）：${e.message}")
                CloudAttempt(null, null, FailKind.CLOUD_NETWORK, "UnknownHost")
            } catch (e: IOException) {
                Log.e(DEBUG_TAG, "路由层: ✗ 云端视觉 IO 异常：${e.javaClass.simpleName} ${e.message}")
                CloudAttempt(null, null, FailKind.CLOUD_NETWORK, e.javaClass.simpleName)
            }
        }

    /** 一次性返回云端的成/败与原因（内部用） */
    private data class CloudAttempt(
        val text: String?,
        val code: Int?,
        val kind: FailKind?,
        val reason: String?
    )

    /** 状态码人话翻译，写进日志方便非开发同学也能看懂 */
    private fun httpHint(code: Int): String = when (code) {
        401 -> "Key 无效或过期，去设置重填 Key"
        403 -> "Key 没有该模型权限"
        404 -> "Base URL 或模型名不对"
        429 -> "限流 / 欠费"
        in 500..599 -> "服务端故障"
        else -> "请求被拒"
    }
}
