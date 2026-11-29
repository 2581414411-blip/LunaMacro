package com.nexus.agent.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `changed` 三态判定（协议 v1.2）。
 *
 * 这里钉的不是"相似度算得准不准"，而是**什么时候必须说"不知道"**。
 * 报 `false` 的后果是客户端进重试阶梯再点一次 —— 对「发送」按钮就是重复发消息；
 * 报 `null` 的后果只是多观察一轮。两者不对称，所以宁可 null。
 */
class MplSettleTest {

    private val fpIdA = "fp-v1:id#aaaaaaaaaaaa"
    private val fpIdB = "fp-v1:id#bbbbbbbbbbbb"
    private val fpClsA = "fp-v1:cls#cccccccccccc"

    @Test
    fun `换了应用一定算变`() {
        // 指纹字符串故意给成同一个：包名变了就是换了 App，比指纹更权威
        assertEquals(
            true,
            MplSettle.judge("com.a", "com.b", fpIdA, fpIdA)
        )
    }

    @Test
    fun `读不到界面时是不知道，不是没变`() {
        assertNull(MplSettle.judge("com.a", "com.a", "", fpIdA))
        assertNull(MplSettle.judge("com.a", "com.a", fpIdA, ""))
    }

    @Test
    fun `跨档不比较，直接不知道`() {
        // 动作前有 id、动作后控件被复用成没 id：两套 key 空间，Jaccard 没有意义
        assertNull(MplSettle.judge("com.a", "com.a", fpIdA, fpClsA))
    }

    @Test
    fun `同档不同算变了`() {
        assertEquals(true, MplSettle.judge("com.a", "com.a", fpIdA, fpIdB))
    }

    @Test
    fun `同档相同才是没变`() {
        assertEquals(false, MplSettle.judge("com.a", "com.a", fpIdA, fpIdA))
        assertEquals(false, MplSettle.judge("com.a", "com.a", fpClsA, fpClsA))
    }

    @Test
    fun `包名拿不到时退回指纹判定`() {
        // null 不能当成"变了"，否则无障碍刚重连那一下会把成功判成变化
        assertEquals(false, MplSettle.judge(null, "com.a", fpIdA, fpIdA))
        assertEquals(true, MplSettle.judge(null, "com.a", fpIdA, fpIdB))
    }
}
