package com.nexus.agent.agent

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * LLM 客户端工厂。
 *
 * 根据 provider 名称创建对应的 [LlmClient]：
 * - "openai"    → OpenAI 官方接口
 * - "deepseek"  → DeepSeek 接口（纯文本备选）
 * - "qwen"      → 通义千问（DashScope 兼容 OpenAI 模式）
 * - "qwen-vl"   → 通义千问视觉模型（DashScope 兼容 OpenAI 模式，多模态）
 *
 * apiKey / baseUrl / model 优先从 SharedPreferences 读取，
 * 未配置时回退到 BuildConfig 或内置默认值。
 */
object LlmClientFactory {

    private const val TAG = "LlmClientFactory"

    private const val PREFS_NAME = "nexus_llm_config"

    /** Keystore 中 AES 密钥别名（用于加密 apiKey） */
    private const val KEY_ALIAS = "nexus_llm_api_key"

    /** 加密值前缀：带此前缀表示已加密，否则视为明文旧数据 */
    private const val ENC_PREFIX = "enc:"

    /** 默认 provider（无配置时回退） */
    const val DEFAULT_PROVIDER = "deepseek"

    /** 默认视觉 provider（UI 树元素过少时用截图找目标） */
    const val DEFAULT_VISION_PROVIDER = "qwen-vl"

    /** SharedPreferences 里保存当前 provider 的 key */
    private const val KEY_PROVIDER = "provider"

    /** SharedPreferences 里保存视觉 provider 的 key */
    private const val KEY_VISION_PROVIDER = "vision_provider"

    /**
     * DeepSeek 默认模型（2027-01）：deepseek-chat 已停止维护，deepseek-flash =
     * DeepSeek-V4.1-Flash，原生多模态（能直接看图），纯文本同样是它，便宜且快。
     */
    private const val DEFAULT_MODEL = "deepseek-flash"

    /** 各 provider 默认 baseUrl（OpenAI 兼容地址） */
    private val DEFAULT_BASE_URLS = mapOf(
        "openai" to "https://api.openai.com/v1",
        "deepseek" to "https://api.deepseek.com/v1",
        "qwen" to "https://dashscope.aliyuncs.com/compatible-mode/v1",
        "qwen-vl" to "https://dashscope.aliyuncs.com/compatible-mode/v1",
        // 本地 Ollama：需要 cleartext 放行（res/xml/network_security_config.xml），
        // 且 PC 端要 OLLAMA_HOST=0.0.0.0 才会监听局域网；手机与 PC 不在同一台机器时
        // 把 127.0.0.1 换成 PC 的局域网 IP（例如 http://192.168.31.46:11434/v1）
        "ollama" to "http://127.0.0.1:11434/v1"
    )

    /** 各 provider 默认模型 */
    private val DEFAULT_MODELS = mapOf(
        "openai" to "gpt-4o",
        "deepseek" to "deepseek-flash",
        "qwen" to "qwen-plus",
        "qwen-vl" to "qwen-vl-max",
        // 本机 Ollama 上实际 `ollama list` 里有的名字，模型名必须完全一致
        "ollama" to "qwen2.5:14b"
    )

    /**
     * 创建 LLM 客户端。
     *
     * @param provider 提供方标识（openai / deepseek / qwen）
     * @param context  用于读取 SharedPreferences（可为 null，则仅用内置默认值）
     * @return 配置好的 [LlmClient]
     */
    fun create(provider: String, context: Context? = null): LlmClient {
        val p = provider.lowercase().trim()

        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val apiKey = decryptApiKey(prefs?.getString("${p}_api_key", null) ?: "")

        val baseUrl = sanitizeBaseUrl(p, prefs?.getString("${p}_base_url", null))
            ?: DEFAULT_BASE_URLS[p]
            ?: "https://api.deepseek.com/v1"

        val model = sanitizeModel(p, prefs?.getString("${p}_model", null))
            ?: DEFAULT_MODELS[p]
            ?: DEFAULT_MODEL

        // 0.9.1：路由留痕。用户报「配了 Key 却像没配」时，日志里这三行能立刻回答
        // 「到底用哪个 provider / 哪个地址 / 有没有 Key」——不要只打 key 本身。
        Log.d(
            TAG,
            "创建客户端 provider=$p baseUrl=$baseUrl model=$model keyLen=${apiKey.length}" +
                if (apiKey.isBlank()) "（无 Key）" else ""
        )

        return LlmClient(apiKey = apiKey, baseUrl = baseUrl, modelName = model)
    }

    /**
     * 当前生效的路由（0.9.1）。
     *
     * 给「测试连通性 & 查余额」弹窗用：用户看到的就是**真正会发出去的**那组值，
     * 而不是界面上输入框里残留的内容。
     */
    data class Routing(
        val provider: String,
        val baseUrl: String,
        val model: String,
        val hasKey: Boolean,
        /** Key 末尾 4 位，便于确认「填的是哪一把」而不泄露全量 */
        val keyTail: String
    )

    /** 读一次路由快照（与 [create] 用的是同一套回退规则） */
    fun routing(context: Context?, provider: String? = null): Routing {
        val p = (provider ?: getProvider(context)).lowercase().trim()
        val (key, baseUrl, model) = context?.let { getConfig(it, p) } ?: Triple(
            "",
            DEFAULT_BASE_URLS[p] ?: "https://api.deepseek.com/v1",
            DEFAULT_MODELS[p] ?: DEFAULT_MODEL
        )
        return Routing(
            provider = p,
            baseUrl = baseUrl,
            model = model,
            hasKey = key.isNotBlank(),
            keyTail = if (key.length >= 4) key.takeLast(4) else ""
        )
    }

    /** 主 provider 是否真的能用（有 Key，或本地 ollama 不需要 Key） */
    fun hasUsableProvider(context: Context?): Boolean {
        val p = getProvider(context)
        return p == "ollama" || getConfig(context!!, p).first.isNotBlank()
    }

    /**
     * 保存某 provider 的配置到 SharedPreferences。
     *
     * 供设置界面调用，实现运行期动态切换 API 配置。
     */
    fun saveConfig(
        context: Context,
        provider: String,
        apiKey: String,
        baseUrl: String? = null,
        model: String? = null
    ) {
        val p = provider.lowercase().trim()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString("${p}_api_key", encryptApiKey(apiKey.trim()))
            baseUrl?.let { putString("${p}_base_url", it) }
            model?.let { putString("${p}_model", it) }
        }.apply()
    }

    /**
     * 读取当前生效的 provider（默认 "deepseek"）。
     *
     * 供 Planner / Executor / AgentRunner 等调用方统一获取，
     * 避免在多处硬编码 provider。
     */
    fun getProvider(context: Context?): String {
        val p = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_PROVIDER, null)
        return if (p.isNullOrBlank()) DEFAULT_PROVIDER else p.lowercase().trim()
    }

    /**
     * 保存当前 provider（供设置界面切换）。
     */
    fun saveProvider(context: Context, provider: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PROVIDER, provider.lowercase().trim()).apply()
    }

    /**
     * 读取当前生效的视觉 provider（默认 "qwen-vl"）。
     *
     * 供 Executor 在视觉模式（UI 树元素过少时）使用。
     */
    fun getVisionProvider(context: Context?): String {
        val p = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_VISION_PROVIDER, null)
        return if (p.isNullOrBlank()) DEFAULT_VISION_PROVIDER else p.lowercase().trim()
    }

    /**
     * 保存视觉 provider。
     */
    fun saveVisionProvider(context: Context, provider: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_VISION_PROVIDER, provider.lowercase().trim()).apply()
    }

    /**
     * 清除视觉 provider 的显式设置，回退到「跟随主模型」。
     */
    fun clearVisionProvider(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_VISION_PROVIDER).apply()
    }

    /**
     * 视觉 provider 是否处于「跟随主模型」状态（用户没显式指定过）。
     */
    fun isVisionFollowMain(context: Context?): Boolean {
        val v = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_VISION_PROVIDER, null)
        return v.isNullOrBlank()
    }

    /**
     * 副驾驶实际该用的 provider。
     *
     * 之前这里直接返回 `getVisionProvider()`（默认 `qwen-vl`），
     * 而设置页从来只写主 provider 的 key —— 结果用户配好 DeepSeek 后，
     * 副驾驶去读一个永远为空的 `qwen-vl_api_key`，连 HTTP 请求都发不出去。
     *
     * 现在的规则：显式指定过就用它，否则**跟随主 provider**。
     */
    fun getEffectiveVisionProvider(context: Context): String {
        val explicit = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_VISION_PROVIDER, null)
        return if (explicit.isNullOrBlank()) getProvider(context) else explicit.lowercase().trim()
    }

    /**
     * 判断 provider / model 是否支持图片输入。
     *
     * 只做名称匹配（各家视觉模型命名都有明显标识），
     * 判断错了也不会崩：最坏情况是把图发过去被服务端拒掉，上层按 [NetworkError] 处理。
     */
    fun supportsVision(provider: String, model: String? = null): Boolean {
        val p = provider.lowercase().trim()
        val m = model.orEmpty().lowercase().trim()
        if (p == "qwen-vl") return true
        // DeepSeek V4.1 Flash 起主模型原生多模态（API 名 deepseek-flash）；旧 deepseek-chat 仍是纯文本
        if (m.contains("deepseek-flash") || m.contains("deepseek-v4")) return true
        val hints = listOf(
            "vl", "vision", "gpt-4o", "gpt-4.1", "gpt-5", "o3", "o4",
            "gemini", "claude-3", "claude-4", "glm-4v", "internvl", "llava",
            "pixtral", "step-1v", "qvq"
        )
        return hints.any { m.contains(it) } || hints.any { p.contains(it) }
    }

    /**
     * 返回某 provider 的默认 baseUrl（不读已保存值）。
     *
     * 供配置界面在切换 provider 时填充，避免被历史保存的旧值污染。
     */
    fun getDefaultBaseUrl(provider: String): String {
        val p = provider.lowercase().trim()
        return DEFAULT_BASE_URLS[p] ?: "https://api.deepseek.com/v1"
    }

    /**
     * 返回某 provider 的默认模型名（不读已保存值）。
     */
    fun getDefaultModel(provider: String): String {
        val p = provider.lowercase().trim()
        return DEFAULT_MODELS[p] ?: DEFAULT_MODEL
    }

    /**
     * 自愈：若保存的 baseUrl 恰好等于「另一个 provider 的默认地址」，
     * 说明是历史 bug（切换 provider 时没同步）污染的值，返回 null 让它回退默认值。
     */
    private fun sanitizeBaseUrl(p: String, saved: String?): String? {
        if (saved.isNullOrBlank()) return null
        val isOtherProviderDefault = DEFAULT_BASE_URLS.any { (k, v) -> k != p && v == saved }
        if (isOtherProviderDefault) {
            // 0.9.1：以前这里是**静默**改写，用户改完地址发现没生效、怎么查都查不出来。
            // 现在留一行日志：真出现「配了不用」时，先看这行。
            Log.w(TAG, "baseUrl 命中其它 provider 的默认地址，判定为历史污染并回退默认值：$saved")
            return null
        }
        return saved
    }

    /**
     * 自愈：若保存的 model 恰好等于「另一个 provider 的默认模型名」，同样判定为污染。
     */
    private fun sanitizeModel(p: String, saved: String?): String? {
        if (saved.isNullOrBlank()) return null
        val isOtherProviderDefault = DEFAULT_MODELS.any { (k, v) -> k != p && v == saved }
        if (isOtherProviderDefault) return null
        // deepseek-chat 官方已停止维护（兼容名），存量配置一律回落到默认 deepseek-flash
        if (p == "deepseek" && saved == "deepseek-chat") return null
        return saved
    }

    /**
     * 获取或创建 Android Keystore 中的 AES 密钥。
     */
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    /**
     * 加密 apiKey。失败时兜底返回明文，绝不让「加密失败」导致功能不可用。
     */
    private fun encryptApiKey(plain: String): String {
        return try {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ct, 0, combined, iv.size, ct.size)
            ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (e: Throwable) {
            Log.e(TAG, "encrypt apiKey failed, fallback to plaintext", e)
            plain
        }
    }

    /**
     * 解密 apiKey。无前缀（历史明文）或解密失败时直接返回原值，保证向后兼容。
     */
    private fun decryptApiKey(stored: String): String {
        if (stored.isBlank() || !stored.startsWith(ENC_PREFIX)) return stored
        return try {
            val key = getOrCreateKey()
            val combined = Base64.decode(stored.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
            val iv = combined.copyOfRange(0, 12) // GCM 默认 IV 长度 12 字节
            val ct = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Throwable) {
            Log.e(TAG, "decrypt apiKey failed, return raw", e)
            stored
        }
    }

    /**
     * 读取某 provider 当前生效的配置（含默认值回退）。
     *
     * @return 三元组 (apiKey, baseUrl, model)
     */
    fun getConfig(context: Context, provider: String): Triple<String, String, String> {
        val p = provider.lowercase().trim()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = decryptApiKey(prefs.getString("${p}_api_key", "") ?: "")
        val baseUrl = sanitizeBaseUrl(p, prefs.getString("${p}_base_url", null))
            ?: DEFAULT_BASE_URLS[p]
            ?: "https://api.deepseek.com/v1"
        val model = sanitizeModel(p, prefs.getString("${p}_model", null))
            ?: DEFAULT_MODELS[p]
            ?: DEFAULT_MODEL
        return Triple(apiKey, baseUrl, model)
    }

    // ===== 云端视觉独立配置（0.9.7 批次一/二）=====

    /**
     * 云端视觉模型的独立 Key。
     *
     * 为什么独立：主模型（如 deepseek-chat）是纯文本，读不了图；
     * 想要「云端视觉优先」就必须有一把独立的视觉 Key（如 qwen-vl-max），
     * 跟主模型的 Key 彻底分开，互不污染。
     *
     * 回退链：vision_api_key → 主 provider 的 Key（若主模型本身支持视觉）。
     */
    fun getVisionApiKey(context: Context?): String {
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return ""
        return decryptApiKey(prefs.getString("vision_api_key", "") ?: "")
    }

    /** 保存云端视觉独立 Key（加密存储） */
    fun saveVisionApiKey(context: Context, apiKey: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("vision_api_key", encryptApiKey(apiKey.trim())).apply()
    }

    /** 云端视觉模型名（默认 qwen-vl-max） */
    fun getVisionModel(context: Context?): String {
        val m = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString("vision_model", null)
        return if (m.isNullOrBlank()) DEFAULT_MODELS["qwen-vl"] ?: "qwen-vl-max" else m.trim()
    }

    /** 保存云端视觉模型名 */
    fun saveVisionModel(context: Context, model: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("vision_model", model.trim()).apply()
    }

    /** 云端视觉 Base URL（默认 dashscope 兼容模式地址） */
    fun getVisionBaseUrl(context: Context?): String {
        val u = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString("vision_base_url", null)
        return if (u.isNullOrBlank()) {
            DEFAULT_BASE_URLS["qwen-vl"] ?: "https://dashscope.aliyuncs.com/compatible-mode/v1"
        } else u.trim()
    }

    /** 保存云端视觉 Base URL */
    fun saveVisionBaseUrl(context: Context, baseUrl: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("vision_base_url", baseUrl.trim()).apply()
    }

    /** 云端视觉是否可用：有独立视觉 Key，或主模型自己就能看图且配了 Key */
    fun hasUsableVision(context: Context?): Boolean {
        if (getVisionApiKey(context).isNotBlank()) return true
        val main = getProvider(context)
        if (!supportsVision(main, getConfig(context ?: return false, main).third)) return false
        return getConfig(context, main).first.isNotBlank()
    }

    // ===== ASR 独立配置 =====

    /**
     * 读取 ASR 的 API Key：优先独立配置 asr_api_key，为空回退 qwen Key。
     *
     * 两者都为空返回空字符串（调用方据此提示用户配置）。
     */
    fun getAsrApiKey(context: Context?): String {
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return ""
        val asrKey = decryptApiKey(prefs.getString("asr_api_key", "") ?: "")
        if (asrKey.isNotBlank()) return asrKey
        return decryptApiKey(prefs.getString("qwen_api_key", "") ?: "")
    }

    /** 保存 ASR 独立 Key（加密存储） */
    fun saveAsrApiKey(context: Context, apiKey: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("asr_api_key", encryptApiKey(apiKey.trim())).apply()
    }

    /** 读取 ASR 模型（默认 paraformer-realtime-v2） */
    fun getAsrModel(context: Context?): String {
        val model = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString("asr_model", null)
        return if (model.isNullOrBlank()) "paraformer-realtime-v2" else model
    }

    /** 保存 ASR 模型 */
    fun saveAsrModel(context: Context, model: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("asr_model", model).apply()
    }
}
