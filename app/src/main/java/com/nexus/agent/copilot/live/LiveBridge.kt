package com.nexus.agent.copilot.live

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.nexus.agent.overlay.CopilotIslandOverlay
import com.nexus.agent.speech.TtsSpeaker
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * 直播助手（PC 端 lunamac）的接收端。
 *
 * 1.0.2-video：手机只做 WebSocket **客户端**，PC 是服务端。
 *
 * ## 收到一句话之后做两件事，互相独立
 * 1. **灵动岛气泡** —— 她自己看得到的"内心 OS"，不是直播弹幕的镜像；
 * 2. **本机 TTS 外放** —— 给她自己听，也顺便走手机麦克风给队内语音（能不能被队友听到另说）。
 *
 * 两条都能单独关：直播时想安静只留气泡，或者只想出声不飘字，设置页各有一个开关。
 *
 * ## 为什么是"常连 + 3 秒重连"
 * 直播一场两三个小时，WiFi 掉一下、PC 睡眠一下都会断。断了不重连，她就永远不说话了，
 * 而用户看到的只是"她突然哑了"。所以这里不做次数上限，一直重试到 stop() 为止。
 * 状态字符串会一路反馈给设置页，用户能看见"正在重连"而不是干等。
 */
object LiveBridge {

    private const val TAG = "LiveBridge"

    /** 断线后多久重试；直播场景宁可密一点，3 秒不会造成压力 */
    private const val RECONNECT_MS = 3_000L

    /** 设置页最多看到几条 */
    private const val MAX_LOG = 20

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            // WebSocket 是长连接，读超时必须关掉，否则 10 秒后自己断
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val handler = Handler(Looper.getMainLooper())

    private var ws: WebSocket? = null
    private var tts: TtsSpeaker? = null
    private var appCtx: Context? = null
    private var wantRunning = false
    private var reconnectRunnable: Runnable? = null

    @Volatile
    private var connected = false

    @Volatile
    private var state: String = "未连接"

    /** 状态变化回调（设置页用） */
    var onState: ((String) -> Unit)? = null

    private val recent = ArrayDeque<String>()

    fun recentLines(): List<String> = synchronized(recent) { recent.toList() }

    fun isConnected(): Boolean = connected

    fun stateText(): String = state

    fun isRunning(): Boolean = wantRunning

    /**
     * 开始连接。地址没填就直接返回 false（设置页据此提示"先把 PC 地址填上"）。
     */
    fun start(context: Context): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx

        // 直播时手机前台是游戏，宏月待在后台。没有前台服务撑着，进程会被系统冻结：
        // 连接断了、连重连的定时器都跑不起来，表现就是「她说着说着就哑了」。
        runCatching {
            if (!com.nexus.agent.userservice.NexusForegroundService.isRunning()) {
                com.nexus.agent.userservice.NexusForegroundService.start(ctx)
            }
        }

        wantRunning = true
        val url = LiveConfig.endpoint(ctx)
        if (url == null) {
            setState("未连接：还没填 PC 地址")
            log("没有配置地址，不连接")
            return false
        }
        connect(url)
        return true
    }

    fun stop() {
        wantRunning = false
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        ws?.close(1000, "bye")
        ws?.cancel()
        ws = null
        connected = false
        setState("已关闭")
        log("已断开")
    }

    /**
     * 设置页的「试一句」：不经过 PC，直接走本地那两条通道。
     * 用来单独验证悬浮窗权限 / TTS 有没有坏，排除网络因素。
     */
    fun testSay(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        bubble(t)
        speakText(t)
        log("本地演练：$t")
    }

    // ---------------------------------------------------------------- 连接

    private fun connect(url: String) {
        if (!wantRunning) return
        ws?.cancel()
        ws = null
        setState("连接中… $url")
        log("连接 $url")
        val req = Request.Builder().url(url).build()
        ws = client.newWebSocket(req, listener)
    }

    private val listener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            connected = true
            setState("已连接")
            log("已连上 PC")
            val hello = JSONObject()
                .put("type", "hello")
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("version", "1.0.2-video")
            runCatching { webSocket.send(hello.toString()) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handle(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            connected = false
            setState("连接失败：${t.message ?: t.javaClass.simpleName}")
            log("连接失败：${t.message ?: t.javaClass.simpleName}")
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            setState("已断开（$code）")
            log("PC 关闭了连接：$code $reason")
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (!wantRunning) return
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            if (!wantRunning) return@Runnable
            val ctx = appCtx ?: return@Runnable
            val url = LiveConfig.endpoint(ctx)
            if (url != null) {
                setState("重连中…")
                connect(url)
            }
        }
        reconnectRunnable = r
        handler.postDelayed(r, RECONNECT_MS)
    }

    // ---------------------------------------------------------------- 收消息

    private fun handle(text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: run {
            log("收到非 JSON 内容，忽略")
            return
        }
        val ctx = appCtx
        when (obj.optString("type")) {
            "say" -> {
                val content = obj.optString("text").trim()
                if (content.isEmpty()) return
                // 气泡和播报可以是两句不同的话：气泡是"心里想的"，播报是"嘴上说的"。
                // PC 没给 text_tts 时退回同一条，兼容老版本。
                val speech = obj.optString("text_tts").trim().ifEmpty { content }
                val bubble = obj.optBoolean("bubble", ctx?.let { LiveConfig.isBubbleEnabled(it) } ?: true)
                val speak = obj.optBoolean("tts", ctx?.let { LiveConfig.isTtsEnabled(it) } ?: true)
                log("说：$content")
                if (bubble) this.bubble(content)
                if (speak) speakText(speech)
            }

            "ping" -> runCatching { ws?.send("""{"type":"pong"}""") }

            "hint" -> {
                val msg = obj.optString("text").trim()
                if (msg.isNotEmpty()) {
                    log("PC 提示：$msg")
                    setState(msg)
                }
            }

            else -> Unit
        }
    }

    // ---------------------------------------------------------------- 两条输出

    /**
     * 灵动岛气泡。没有悬浮窗权限时不报错，只记一条 —— 直播中途弹权限框比不显示更糟。
     */
    private fun bubble(text: String) {
        val ctx = appCtx ?: return
        if (!LiveConfig.isBubbleEnabled(ctx)) return
        if (!Settings.canDrawOverlays(ctx)) {
            log("没有悬浮窗权限，气泡跳过")
            return
        }
        runCatching { CopilotIslandOverlay.speak(text) }
            .onFailure { Log.w(TAG, "气泡失败", it) }
    }

    private fun speakText(text: String) {
        val ctx = appCtx ?: return
        if (!LiveConfig.isTtsEnabled(ctx)) return
        val t = tts ?: TtsSpeaker(ctx).also {
            it.init()
            tts = it
        }
        handler.post { runCatching { t.speak(text) }.onFailure { Log.w(TAG, "TTS 失败", it) } }
    }

    // ---------------------------------------------------------------- 状态与日志

    private fun setState(s: String) {
        state = s
        onState?.let { cb -> handler.post { cb(s) } }
    }

    private fun log(line: String) {
        val stamp = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis()).toString()
        synchronized(recent) {
            recent.addFirst("$stamp  $line")
            while (recent.size > MAX_LOG) recent.removeLast()
        }
        Log.i(TAG, line)
    }
}
