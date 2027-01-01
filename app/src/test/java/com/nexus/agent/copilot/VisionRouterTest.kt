package com.nexus.agent.copilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VisionRouter] 的纯逻辑单测。
 *
 * `processImage` 本身依赖网络，纯 JVM 测不了，所以这里只覆盖
 * 可以脱离 Android 环境验证的决策逻辑：云端可用性判断、路由标签、失败兜底文案。
 * 1.0.4 起本地识图已隔离，只剩云端一条腿。
 */
class VisionRouterTest {

    // ---------------------------------------------------------- 云端可用性

    @Test
    fun `有独立视觉 Key 时优先走云端`() {
        assertTrue(
            VisionRouter.shouldUseCloud(
                visionApiKey = "sk-xxx",
                mainCanVision = false,
                mainApiKey = ""
            )
        )
    }

    @Test
    fun `主模型自己会看图且有 Key 时也能走云端`() {
        assertTrue(
            VisionRouter.shouldUseCloud(
                visionApiKey = "",
                mainCanVision = true,
                mainApiKey = "sk-deepseek"
            )
        )
    }

    @Test
    fun `主模型是纯文本且没有独立视觉 Key 时不走云端`() {
        assertFalse(
            VisionRouter.shouldUseCloud(
                visionApiKey = "",
                mainCanVision = false,
                mainApiKey = "sk-deepseek"
            )
        )
    }

    @Test
    fun `主模型会看图但没配 Key 时也不走云端`() {
        assertFalse(
            VisionRouter.shouldUseCloud(
                visionApiKey = "",
                mainCanVision = true,
                mainApiKey = ""
            )
        )
    }

    // ---------------------------------------------------------- 路由标签

    @Test
    fun `路由标签与用户要求的命名一致`() {
        assertEquals("Cloud_VL", VisionRouter.Route.CLOUD_VL.label)
        assertEquals("Local_VL", VisionRouter.Route.LOCAL_VL.label)
        assertEquals("Failed", VisionRouter.Route.FAILED.label)
    }

    // ---------------------------------------------------------- 失败兜底文案

    @Test
    fun `失败兜底文案明确说明没看成`() {
        assertTrue(VisionRouter.FAIL_NOTICE.contains("没看成"))
        assertTrue(VisionRouter.FAIL_NOTICE.contains("没有能看图的模型"))
    }

    @Test
    fun `Result 的 ok 只认非空描述`() {
        assertTrue(VisionRouter.Result(VisionRouter.Route.CLOUD_VL, "一只橘猫").ok)
        assertFalse(VisionRouter.Result(VisionRouter.Route.FAILED, null, VisionRouter.FAIL_NOTICE).ok)
        assertFalse(VisionRouter.Result(VisionRouter.Route.LOCAL_VL, "  ").ok)
    }

    // ---------------------------------------------------------- UI 红字兜底（0.9.9）

    @Test
    fun `所有失败分类都给得出红字文案，且带统一前缀`() {
        VisionRouter.FailKind.values().forEach { kind ->
            val hint = VisionRouter.userHintOf(kind, "细节")
            assertTrue("${kind.code} 缺少统一前缀", hint.startsWith(VisionRouter.FAIL_UI_PREFIX))
            assertTrue("${kind.code} 文案太短，用户看不出该修哪", hint.length > 30)
        }
    }

    @Test
    fun `没配视觉能力时直接指向设置页换 deepseek-flash`() {
        val hint = VisionRouter.userHintOf(VisionRouter.FailKind.NO_VISION_AT_ALL)
        assertTrue(hint.contains("设置"))
        assertTrue(hint.contains("deepseek-flash"))
    }

    @Test
    fun `401 必须把状态码原样带到界面上`() {
        val hint = VisionRouter.userHintOf(VisionRouter.FailKind.CLOUD_AUTH, "HTTP 401")
        assertTrue(hint.contains("401"))
        assertTrue(hint.contains("设置"))
    }

    // ---------------------------------------------------------- 发图前预检（0.9.10）

    @Test
    fun `云端可用就算能看图，且本地腿恒为 false`() {
        val ok = VisionRouter.Readiness(
            cloudReady = true,
            mainProvider = "deepseek",
            mainModel = "deepseek-flash",
            mainCanVision = true
        )
        assertTrue(ok.ready)
        assertFalse(ok.localReady)
        assertEquals("", ok.summary)

        val notReady = VisionRouter.Readiness(
            cloudReady = false,
            mainProvider = "deepseek",
            mainModel = "deepseek-chat",
            mainCanVision = false
        )
        assertFalse(notReady.ready)
    }

    @Test
    fun `预检说明要区分纯文本缺 Key 和主模型能看图但没 Key`() {
        val textOnly = VisionRouter.Readiness(
            cloudReady = false,
            mainProvider = "deepseek",
            mainModel = "deepseek-chat",
            mainCanVision = false
        )
        assertTrue("要指出主模型是纯文本", textOnly.summary.contains("纯文本"))
        assertTrue(textOnly.summary.contains("deepseek"))
        assertTrue("要指向能看图的模型", textOnly.summary.contains("deepseek-flash"))

        val visionModel = VisionRouter.Readiness(
            cloudReady = false,
            mainProvider = "openai",
            mainModel = "gpt-4o",
            mainCanVision = true
        )
        assertTrue("能看图但没 Key 要说的是 Key 的事", visionModel.summary.contains("Key"))
    }
}
