package com.nexus.agent.ui

/**
 * 界面板块开关（0.9.35）。
 *
 * 这一版把「对话」和「插件」两个板块先隔离掉，专心做控制面与 MPL 桥。
 * **代码全部保留、继续参与编译**，只是不进入口——不是删除，随时可以打开。
 *
 * ## 为什么隔离要连带停掉后台任务
 *
 * 光把导航项拿掉是不够的：[com.nexus.agent.persona.HeartbeatScheduler] 由
 * `NexusApplication` 排程，跟界面是否可见无关。她会照常每半小时判一次、
 * 照常写消息、照常发通知 —— 而通知点进来对应的 tab 已经不存在了。
 * 那就变成「点通知没反应」，一个比不隔离更糟的静默故障。
 *
 * 同理还有未读红点：`badgeTabs` 指向对话 tab，tab 不在就永远清不掉。
 *
 * 所以这两个开关改动的地方是三处：导航列表、[com.nexus.agent.NexusApplication]
 * 的排程、MainActivity 里 `openPersona` / `badgeTabs` 的落点。
 * 以后要恢复，把常量改回 true 即可，后台任务会自然重新排上（见 schedule 的幂等语义）。
 */
object UiFeatureFlags {

    /**
     * 底部导航「对话」（人格聊天）。
     *
     * 关掉后：
     * - 导航里不出现；
     * - 心跳与心智引擎不再排程（否则产出无人可见）；
     * - 通知里不再带 `EXTRA_OPEN_PERSONA`，点进来落首页。
     */
    const val CHAT_TAB = false

    /**
     * 底部导航「插件」（游戏配置 / 每日任务 / 触点采集）。
     *
     * 这块没有后台任务，关掉只是不进导航。设置页里也没有它的二级入口，
     * 所以不存在「从别处点进来」的漏网路径。
     */
    const val PLUGIN_TAB = false
}
