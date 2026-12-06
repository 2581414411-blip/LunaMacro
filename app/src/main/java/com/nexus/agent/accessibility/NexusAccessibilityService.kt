package com.nexus.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.nexus.agent.macro.MacroRecorder
import com.nexus.agent.userservice.NexusForegroundService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Nexus Agent 无障碍服务。
 *
 * 职责：
 * 1. 监听窗口状态 / 内容变化，记录当前前台应用包名
 * 2. 对外提供当前活动窗口根节点（供 UiTreeParser 解析）
 * 3. 通过 dispatchGesture 提供备用点击能力（与 Shizuku 注入互为补充）
 *
 * 通过 companion object 持有静态实例，其它组件（如 Agent 主循环、
 * UiTreeParser 调用方）可直接获取服务实例。
 */
open class NexusAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "NexusAccessibilityService"

        /** 当前服务实例（服务连接时赋值，断开时清空） */
        @Volatile
        private var instance: NexusAccessibilityService? = null

        /**
         * 内容变化事件序号（0.9.34）。
         *
         * settle 判定要用："动作发出后是否还有新事件"。
         * 只靠时间戳不够 —— 上一屏的动画事件可能正好在动作发出后落地，
         * 那会被当成"这次点击产生的变化"。序号能区分：动作前记下的号段之外的才算。
         *
         * 每事件一次原子写，开销可以忽略（滑动时每秒几十次）。
         */
        private val eventSeq = java.util.concurrent.atomic.AtomicLong(0)

        /** 最近一次内容变化事件的时间（`SystemClock.elapsedRealtime`，0 = 还没有过） */
        @Volatile
        private var lastContentEventAt = 0L

        /** 当前事件序号。动作发出前后各取一次，比大小。 */
        fun eventSeq(): Long = eventSeq.get()

        /**
         * 距最近一次内容变化事件过去了多久。
         *
         * @return 毫秒；从没收到过事件时返回 -1（游戏 / SurfaceView / FLAG_SECURE 就是这种，
         *         调用方必须走"无事件直接取"的分支，不能死等静默）
         */
        fun msSinceLastContentEvent(now: Long): Long {
            val at = lastContentEventAt
            if (at <= 0L) return -1L
            return (now - at).coerceAtLeast(0L)
        }

        /**
         * 获取当前无障碍服务实例。
         *
         * @return 服务实例；未启动 / 已断开时返回 null
         */
        fun getInstance(): NexusAccessibilityService? = instance

        /**
         * 服务实例是否真的已绑定。
         *
         * onServiceConnected 后为 true；onUnbind / onDestroy 后为 false。
         * 这是「服务真的活着、真的能读屏」的核心判据。
         */
        fun isBound(): Boolean = instance != null

        /**
         * 是否在系统启用列表中（仅反映「开关被打开过」，不反映服务是否真活着）。
         *
         * 单独暴露出来，供首页区分「未开开关」与「开了但还在连接中/被系统禁用」。
         */
        fun isEnabledInSettings(context: Context): Boolean {
            // 对外声明的类名是伪装后的 Google「朗读」服务类名（见 AndroidManifest）。
            // 系统 ENABLED_ACCESSIBILITY_SERVICES 里登记的是伪装类名，必须用它对账，
            // 否则检测永远失败。
            val expected = "${context.packageName}/com.google.android.accessibility.selecttospeak.SelectToSpeakService"
            val enabled = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (e: Throwable) {
                null
            }
            return enabled?.split(':')?.any { it.equals(expected, ignoreCase = true) } == true
        }

        /**
         * 完整检测无障碍服务是否真的开启且可用。
         *
         * 只读 ENABLED_ACCESSIBILITY_SERVICES 并不可靠：vivo/iQOO 上
         * 服务被系统后台杀掉后，设置里仍显示「已开启」，但 instance 已为 null、
         * getRootInActiveWindow() 拿不到内容。因此这里做双重校验：
         *  1. 设置列表里是否登记了本服务（用户开过开关）
         *  2. 服务实例是否真正绑定（onServiceConnected 已发生）
         * 两者同时满足，才判定为「真的开启」。
         */
        fun isServiceRunning(context: Context): Boolean {
            return isEnabledInSettings(context) && instance != null
        }

        /**
         * 当前前台应用的包名（供情绪陪玩的隐私熔断判断）。
         *
         * 服务未连接时返回 null —— 调用方应把 null 视为「不知道」，不要误判成敏感应用。
         */
        fun currentForegroundPackage(): String? = instance?.currentPackageName
    }

    /** 当前前台应用包名 */
    @Volatile
    private var currentPackageName: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "AccessibilityService connected")

        // 拉起前台常驻服务，防止进程被 vivo/iQOO 省电机制回收
        NexusForegroundService.start(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        // 0.9.34：settle 的"有没有新事件"判据。
        //
        // 只认内容类事件（滚动、列表刷新、文字变化、界面切换）。
        // 点击事件不算 —— 那是动作自己发出的回声，把它当"界面变了"会让每次点击都判成 changed。
        // 放在最前面：后面的分支里有 return 的话，序号就漏记了。
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                eventSeq.incrementAndGet()
                lastContentEventAt = android.os.SystemClock.elapsedRealtime()
            }
        }

        // 0.9.11：自我学习采集。
        //
        // 只转发这两种事件：进界面（WINDOW_STATE_CHANGED）和点控件（CLICKED）。
        // CONTENT_CHANGED 在滑动时每秒能刷几十次，既没有学习价值，又会把
        // 主线程拖进无谓的判定 —— 先在类型上就掐掉。
        //
        // 隐私规则全部在 HabitCollector / HabitPrivacy 里（纯函数，可单测），
        // 服务这边只负责「原样递过去」，不在服务里写任何脱敏逻辑 ——
        // 规则散落在各处，迟早有一处漏掉。
        // 0.9.38：自我学习整块下线，事件不再递进去（设置页也没有开关可关）。
        // 这里多一层判定，是为了防止老用户 prefs 里那个 true 还在 —— 界面上已经
        // 找不到开关，却还在后台采，那种状态比关掉更糟。
        if (com.nexus.agent.ui.UiFeatureFlags.SELF_LEARNING) {
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ->
                    com.nexus.agent.habit.HabitCollector.onAccessibilityEvent(this, event)
            }
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                // 转发点击/长按给 Macro 录制器
                MacroRecorder.onAccessibilityClick(event)
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                // 转发文本变化给 Macro 录制器
                MacroRecorder.onTextChanged(event)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val pkg = event.packageName?.toString()
                if (!pkg.isNullOrBlank()) {
                    currentPackageName = pkg
                    Log.d(TAG, "foreground package: $pkg")
                }
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "onInterrupt —— 系统请求中断，尝试自动恢复")
        // 若 instance 丢失则重新挂上，并确保前台服务在跑
        if (instance == null) {
            instance = this
        }
        try {
            NexusForegroundService.start(this)
        } catch (e: Throwable) {
            Log.e(TAG, "onInterrupt 恢复前台服务失败", e)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        currentPackageName = null
        Log.i(TAG, "onUnbind")
        // 返回 true 表示下次（用户重新开启无障碍服务时）会回调 onRebind，
        // 用于自愈恢复 instance；即使系统短暂解绑，也能在重连时自动恢复。
        return true
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        instance = this
        Log.i(TAG, "onRebind —— 服务自愈恢复 instance")
        // 重连后再次确保前台服务在跑
        NexusForegroundService.start(this)
    }

    override fun onDestroy() {
        instance = null
        Log.w(TAG, "onDestroy —— 无障碍服务被销毁（可能被系统回收）")
        super.onDestroy()
    }

    /**
     * 获取当前前台应用包名。
     *
     * @return 前台应用包名；未知时返回 null
     */
    fun getCurrentPackageName(): String? = currentPackageName

    /**
     * 获取当前活动窗口的根节点。
     *
     * 处理 getRootInActiveWindow() 返回 null 的情况（如受保护的系统弹窗、
     * 锁屏界面等），此时返回 null 并记录日志，调用方需自行判空。
     *
     * 容错：首次拿到 null 时短暂等待后重试一次，规避窗口切换瞬间的抖动。
     *
     * @return 根节点；获取失败返回 null。调用方使用后应 recycle()。
     */
    fun getRootNode(): AccessibilityNodeInfo? {
        return try {
            rootInActiveWindow ?: run {
                // 窗口切换瞬间可能拿不到，等 50ms 重试一次
                Log.w(TAG, "getRootInActiveWindow() returned null, retrying once")
                try {
                    Thread.sleep(50)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                rootInActiveWindow ?: run {
                    Log.w(TAG, "getRootInActiveWindow() returned null (protected window?)")
                    null
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "getRootNode failed", e)
            null
        }
    }

    /**
     * 通过 dispatchGesture 实现备用点击。
     *
     * 与 Shizuku 的 IInputManager 注入不同，此路径依赖无障碍的
     * canPerformGestures 能力，作为后备方案。
     *
     * @param x 屏幕 X 坐标（像素）
     * @param y 屏幕 Y 坐标（像素）
     * @return 手势是否已成功派发
     */
    fun performClick(x: Float, y: Float): Boolean {
        return try {
            val path = Path().apply {
                moveTo(x, y)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (e: Throwable) {
            Log.e(TAG, "performClick($x, $y) failed", e)
            false
        }
    }

    /**
     * 通过无障碍 `takeScreenshot` 截图（Android 11+ / API 30+，无需 Shizuku）。
     *
     * 同步等待回调结果。**必须在非主线程调用**（内部用 CountDownLatch 阻塞等待，
     * 主线程调用会因 mainExecutor 无法回调而死锁）。
     *
     * @param maxDimension 最长边缩放目标；<=0 表示不缩放
     * @param waitMs       等待回调的超时（毫秒）
     * @return 截图 Bitmap；失败（API<30 / 服务未连接 / 超时 / 系统拒绝）返回 null
     */
    /**
     * 最近一次截图失败的原因（成功则为 null）。
     *
     * 之前截图失败只在 Log 里留一行，用户在对话框里只看到「本轮没截到屏幕」，
     * 完全不知道该开无障碍还是该重装。现在原因能一路带到气泡里。
     */
    @Volatile
    var lastCaptureError: String? = null
        private set

    fun captureScreen(maxDimension: Int = 1280, waitMs: Long = 3000): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastCaptureError = "系统版本低于 Android 11，无障碍截图不支持"
            Log.w(TAG, lastCaptureError!!)
            return null
        }
        // 回调走 mainExecutor：在主线程里阻塞等待必然死锁
        if (Looper.myLooper() == Looper.getMainLooper()) {
            lastCaptureError = "截图在主线程被调用（内部错误）"
            Log.e(TAG, lastCaptureError!!)
            return null
        }

        var attempt = 0
        while (attempt < 2) {
            val shot = captureOnce(waitMs)
            if (shot.bitmap != null) {
                lastCaptureError = null
                return scaleTo(shot.bitmap, maxDimension)
            }
            lastCaptureError = shot.error
            // 「间隔太短」是连续截图最常见的一次性失败，等 320ms 再试基本都能成
            if (!shot.retryable || attempt == 1) return null
            attempt++
            try {
                Thread.sleep(320)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private class ShotResult(val bitmap: Bitmap?, val error: String?, val retryable: Boolean)

    private fun captureOnce(waitMs: Long): ShotResult {
        val latch = CountDownLatch(1)
        var raw: Bitmap? = null
        var failure: String? = null
        var retryable = false
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer, screenshot.colorSpace
                            )
                            raw = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            wrapped?.recycle()
                            if (raw == null) failure = "系统返回的截图为空"
                        } catch (e: Throwable) {
                            Log.e(TAG, "wrapHardwareBuffer 失败", e)
                            failure = "解码截图失败（${e.javaClass.simpleName}）"
                            raw = null
                        } finally {
                            try { screenshot.hardwareBuffer.close() } catch (_: Throwable) {}
                        }
                        latch.countDown()
                    }

                    override fun onFailure(errorCode: Int) {
                        failure = describeShotError(errorCode)
                        retryable = errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
                        Log.w(TAG, "takeScreenshot onFailure: $errorCode -> $failure")
                        latch.countDown()
                    }
                }
            )
            if (!latch.await(waitMs, TimeUnit.MILLISECONDS)) {
                failure = "截图超时（${waitMs}ms 无回调）"
                retryable = true
            }
        } catch (e: Throwable) {
            Log.e(TAG, "takeScreenshot 异常", e)
            failure = "截图异常：${e.javaClass.simpleName} ${e.message.orEmpty().take(40)}"
        }
        return ShotResult(raw, failure, retryable)
    }

    /** 系统截图错误码 → 用户看得懂的一句话 */
    private fun describeShotError(code: Int): String = when (code) {
        ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "系统内部错误（code 1）"
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
            "无障碍没有截图权限（把无障碍关掉再打开一次）"
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "两次截图间隔太短（code 3）"
        else -> "系统拒绝截图（code $code）"
    }

    private fun scaleTo(bitmap: Bitmap, maxDimension: Int): Bitmap {
        if (maxDimension <= 0) return bitmap
        val maxEdge = maxOf(bitmap.width, bitmap.height)
        if (maxEdge <= maxDimension) return bitmap
        val ratio = maxDimension.toFloat() / maxEdge
        val w = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val h = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }
}
