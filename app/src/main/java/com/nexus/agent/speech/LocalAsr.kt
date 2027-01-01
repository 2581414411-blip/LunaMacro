package com.nexus.agent.speech

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地语音识别（sherpa-onnx + SenseVoice INT8）。
 *
 * 完全离线，中文识别，替换云端 DashScope paraformer。
 */
object LocalAsr {

    private const val TAG = "LocalAsr"
    const val SAMPLE_RATE = 16000

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    private var assetManager: AssetManager? = null

    private var appContext: Context? = null

    /**
     * 仅保存 Context/AssetManager，不加载模型（懒加载准备）。
     * 开启语音助手时只调用 prepare，SenseVoice 模型推迟到首次识别时才加载，
     * 避免开启瞬间在主线程加载 229M 模型导致卡顿/崩溃。
     */
    /**
     * 语音模型目录（1.0.4：原 ModelManager 随本地视觉一起隔离，这里只保留路径约定）。
     * 与旧位置一致：getExternalFilesDir()/sensevoice（旧版用户已下载的模型可直接复用）。
     */
    private fun senseVoiceDir(context: Context): File =
        File(context.getExternalFilesDir(null), "sensevoice")

    fun prepare(context: Context) {
        appContext = context.applicationContext
        assetManager = context.applicationContext.assets
    }

    /**
     * 加载 SenseVoice 模型（懒加载，首次识别时调用）。
     *
     * 优先从外部存储加载（瘦身版 APK 由 ModelManager 下载的模型）；
     * 外部存储没有则回退 assets（完整版 APK）。
     */
    private fun ensureInit(): Boolean {
        if (recognizer != null) return true

        // 1. 优先外部存储（ModelManager 下载的瘦身版模型）
        val ctx = appContext
        if (ctx != null) {
            val dir = senseVoiceDir(ctx)
            val modelFile = File(dir, "model.int8.onnx")
            val tokensFile = File(dir, "tokens.txt")
            if (modelFile.exists() && modelFile.length() > 0) {
                return try {
                    val config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            senseVoice = OfflineSenseVoiceModelConfig(
                                model = modelFile.absolutePath,
                                useInverseTextNormalization = true,
                            ),
                            tokens = tokensFile.absolutePath,
                            numThreads = 2,
                        ),
                    )
                    recognizer = OfflineRecognizer(null, config)
                    Log.i(TAG, "SenseVoice 从外部存储加载成功")
                    true
                } catch (e: Throwable) {
                    Log.e(TAG, "SenseVoice 外部存储加载失败", e)
                    recognizer = null
                    false
                }
            }
        }

        // 2. 回退 assets（完整版 APK 内置模型）
        val am = assetManager ?: return false
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = "sensevoice/model.int8.onnx",
                    useInverseTextNormalization = true,
                ),
                tokens = "sensevoice/tokens.txt",
                numThreads = 2,
            ),
        )
        return try {
            recognizer = OfflineRecognizer(am, config)
            Log.i(TAG, "SenseVoice 从 assets 加载成功")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "SenseVoice 初始化失败", e)
            recognizer = null
            false
        }
    }

    /**
     * 初始化 SenseVoice 模型（保留旧接口：保存 + 立即加载）。
     */
    fun init(context: Context): Boolean {
        prepare(context)
        return ensureInit()
    }

    /**
     * 识别模型是否可用：外部导入的（瘦身版）或 APK 内嵌的（完整版）任一存在即可。
     *
     * 瘦身版 APK 的 assets 里没有 SenseVoice，用户没导入就用不了识别 —— 必须
     * 提前判断并明确告知，不能让用户对着「没听清，请再说一遍」猜半天。
     */
    fun isModelAvailable(context: Context): Boolean {
        try {
            val dir = senseVoiceDir(context)
            if (File(dir, "model.int8.onnx").length() > 0 && File(dir, "tokens.txt").length() > 0) {
                return true
            }
        } catch (e: Throwable) {
            Log.w(TAG, "检查外部模型失败", e)
        }
        return try {
            context.assets.list("sensevoice")?.contains("model.int8.onnx") == true
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * 识别一段音频（float 采样，归一化 [-1,1]，16kHz 单声道）。
     * @return 识别文本；失败返回空串
     */
    suspend fun recognize(samples: FloatArray): String = withContext(Dispatchers.IO) {
        if (!ensureInit()) return@withContext ""
        val r = recognizer ?: return@withContext ""
        return@withContext try {
            val stream = r.createStream()
            stream.acceptWaveform(samples, SAMPLE_RATE)
            r.decode(stream)
            val result = r.getResult(stream)
            stream.release()
            result.text.trim()
        } catch (e: Throwable) {
            Log.e(TAG, "本地识别失败", e)
            ""
        }
    }

    /**
     * 释放模型。
     */
    fun release() {
        try { recognizer?.release() } catch (e: Throwable) { Log.e(TAG, "释放失败", e) }
        recognizer = null
    }
}
