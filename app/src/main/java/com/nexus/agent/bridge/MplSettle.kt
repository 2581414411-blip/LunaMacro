package com.nexus.agent.bridge

import android.os.SystemClock
import android.util.Log
import com.nexus.agent.accessibility.NexusAccessibilityService
import com.nexus.agent.memory.ScreenFingerprint
import kotlinx.coroutines.delay

/**
 * 动作之后「等界面稳定」再取指纹（协议 v1.2）。
 *
 * ## 为什么不能点完立刻取
 *
 * 无障碍事件是异步的：点击返回 true 只说明"事件派出去了"，界面要 300~600ms 才变。
 * 立刻取第二次指纹，会拿到和点击前同一个界面 —— 于是 `changed=false`，
 * 调用方按协议进重试阶梯，**再点一次**。对「发送」按钮，这就是重复发消息。
 *
 * ## 两个数怎么用（协议常量，两边共一份）
 *
 * ```
 * 收到第一条 seq > seq0 的事件后 → 再静默 SETTLE_QUIET_MS → 取
 * 到 SETTLE_MAX_MS 还没等到静默 → 取（不等了）
 * ```
 *
 * **上限不是保险，是主路径**：
 * - 游戏 / SurfaceView / FLAG_SECURE 一个事件都不产生 → 每次都走满上限；
 * - 列表惯性滚动 16ms 一个事件 → 静默条件永远不成立 → 也走满上限。
 *
 * ## 为什么这里只认「序号大于动作发出时」的事件
 *
 * 点击那一瞬间，上一屏的动画事件还在往上传。不过滤的话，第一条"老事件"
 * 就会被当成新变化，然后立刻判定"已经静默"—— 等于没等。
 */
object MplSettle {

    private const val TAG = "MplSettle"

    /** 轮询间隔。20ms 对 120/800 这两个数足够细，又不会把主线程（这里是 worker）压住 */
    private const val POLL_MS = 20L

    /**
     * 三态判定。
     *
     * @return `true` 变了 / `false` 没变 / `null` **算不出来**
     *
     * `null` 是这套判定里最重要的一个值：它表示"不知道"，而调用方对
     * `false`（进重试、再点一次）和 `null`（只能再观察）必须做不同的事。
     * 把 `null` 说成 `false`，代价是重复点击。
     */
    fun judge(
        pkgBefore: String?,
        pkgAfter: String?,
        fpBefore: String,
        fpAfter: String
    ): Boolean? {
        // 换了 App：一定算变。这里不能判 null —— 判 null 会让调用方白等一轮观察
        if (!pkgBefore.isNullOrBlank() && !pkgAfter.isNullOrBlank() && pkgBefore != pkgAfter) {
            return true
        }
        // 读不到界面：不知道有没有变
        if (fpBefore.isEmpty() || fpAfter.isEmpty()) return null
        // 跨档：两套 key 空间，比出来的相似度没有意义（协议 v1.2 定死）
        if (!ScreenFingerprint.sameTier(fpBefore, fpAfter)) return null
        return fpBefore != fpAfter
    }

    /**
     * 等到界面稳定，返回实际等了多久（毫秒）。
     *
     * @param seq0 动作发出瞬间的事件序号
     */
    suspend fun waitForSettle(seq0: Long): Long {
        val t0 = SystemClock.elapsedRealtime()
        var sawNewEvent = false
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val waited = now - t0

            if (!sawNewEvent && NexusAccessibilityService.eventSeq() > seq0) {
                sawNewEvent = true
            }
            if (sawNewEvent) {
                val quiet = NexusAccessibilityService.msSinceLastContentEvent(now)
                // quiet == -1 不可能到这里（sawNewEvent 说明至少来过一条），
                // 但真出现了也当"已经静默"，免得死等
                if (quiet < 0 || quiet >= MplProtocol.SETTLE_QUIET_MS) {
                    Log.d(TAG, "settle 完成：${waited}ms（静默 ${quiet}ms）")
                    return waited
                }
            }
            if (waited >= MplProtocol.SETTLE_MAX_MS) {
                Log.d(TAG, "settle 到上限：${waited}ms（新事件=$sawNewEvent）")
                return waited
            }
            delay(POLL_MS)
        }
    }
}
