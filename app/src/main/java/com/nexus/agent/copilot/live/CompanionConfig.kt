package com.nexus.agent.copilot.live

import android.content.Context

/**
 * 游戏陪玩（1.0.3）本地配置。
 *
 * 和 [LiveConfig]（PC 直播助手）分开存：那份是"接谁的话"，这份是"她自己看不看游戏"。
 * 清其中一个的配置不该连另一个一起动。
 *
 * 所有输出都走手机自己：无障碍截屏 → 云端多模态 → 灵动岛气泡 + 系统 TTS。
 * 不依赖 PC、不依赖悬浮窗以外的任何权限。
 */
object CompanionConfig {

    private const val PREFS = "luna_companion"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_CHATTER = "chatter"
    private const val KEY_BUBBLE = "bubble"
    private const val KEY_TTS = "tts"

    const val CHATTER_QUIET = 0
    const val CHATTER_NORMAL = 1
    const val CHATTER_TALKATIVE = 2

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 游戏陪玩总开关（默认关，用户自己在设置页打开） */
    fun isEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_ENABLED, false)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    /** 话痨程度：安静 / 正常 / 话多（默认正常） */
    fun chatter(c: Context): Int =
        prefs(c).getInt(KEY_CHATTER, CHATTER_NORMAL).coerceIn(CHATTER_QUIET, CHATTER_TALKATIVE)

    fun setChatter(c: Context, v: Int) {
        prefs(c).edit().putInt(KEY_CHATTER, v.coerceIn(CHATTER_QUIET, CHATTER_TALKATIVE)).apply()
    }

    /** 收到一句话时是否在灵动岛飘气泡 */
    fun isBubbleEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_BUBBLE, true)

    fun setBubbleEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_BUBBLE, on).apply()
    }

    /** 是否用系统 TTS 外放（开免提时会被游戏麦拾到，队友能听到） */
    fun isTtsEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_TTS, true)

    fun setTtsEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_TTS, on).apply()
    }

    /** 两句之间最短间隔：话痨程度决定节奏 */
    fun minIntervalMs(c: Context): Long = when (chatter(c)) {
        CHATTER_QUIET -> 20_000L
        CHATTER_TALKATIVE -> 7_000L
        else -> 12_000L
    }

    /** 画面长时间不动也要说一句（不然一局下来她一声不吭） */
    fun maxSilenceMs(c: Context): Long = when (chatter(c)) {
        CHATTER_QUIET -> 45_000L
        CHATTER_TALKATIVE -> 15_000L
        else -> 25_000L
    }

    fun chatterLabel(v: Int): String = when (v) {
        CHATTER_QUIET -> "安静"
        CHATTER_TALKATIVE -> "话多"
        else -> "正常"
    }
}
