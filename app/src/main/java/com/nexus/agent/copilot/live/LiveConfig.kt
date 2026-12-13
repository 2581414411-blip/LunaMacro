package com.nexus.agent.copilot.live

import android.content.Context

/**
 * 直播助手（PC 端 lunamac）的连接配置。
 *
 * 与 [com.nexus.agent.copilot.CopilotConfig] 分开存：那一份是"她是什么样的人"，
 * 这一份是"她的眼睛和嘴挂在哪个地址"，清配置/换电脑时不该连人设一起动。
 *
 * 1.0.2-video 起：手机只做客户端，PC 是服务端。
 * 方向固定为 PC → 手机（say / ping），手机 → PC 只回 hello / pong，
 * 不做双向对话流 —— 那是延迟地狱，规划里 §5 写过了。
 */
object LiveConfig {

    private const val PREFS = "luna_live"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"
    private const val KEY_TTS = "tts"
    private const val KEY_BUBBLE = "bubble"

    /** PC 端控制台默认端口，与 lunamac 的 config.json 对齐 */
    const val DEFAULT_PORT = 8090

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_ENABLED, false)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    /** PC 的局域网地址（IP 或主机名），空表示还没配 */
    fun host(c: Context): String = prefs(c).getString(KEY_HOST, "")?.trim().orEmpty()

    fun setHost(c: Context, host: String) {
        prefs(c).edit().putString(KEY_HOST, host.trim()).apply()
    }

    fun port(c: Context): Int {
        val p = prefs(c).getInt(KEY_PORT, DEFAULT_PORT)
        return if (p in 1024..65535) p else DEFAULT_PORT
    }

    fun setPort(c: Context, port: Int) {
        prefs(c).edit().putInt(KEY_PORT, port).apply()
    }

    /** 收到一句话时是否本机外放（给队内语音/自己听） */
    fun isTtsEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_TTS, true)

    fun setTtsEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_TTS, on).apply()
    }

    /** 收到一句话时是否在灵动岛飘气泡（只有自己看得到） */
    fun isBubbleEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_BUBBLE, true)

    fun setBubbleEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_BUBBLE, on).apply()
    }

    /** 完整地址；host 为空时返回 null（调用方直接判"没配"） */
    fun endpoint(c: Context): String? {
        val h = host(c)
        if (h.isEmpty()) return null
        return "ws://$h:${port(c)}/ws"
    }
}
