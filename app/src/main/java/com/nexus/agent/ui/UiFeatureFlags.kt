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

    /**
     * 设置页「情感」整块（连续情感 PAD / 情绪调制的记忆召回 / 会话日记）。
     *
     * 三个开关的生效点全在 `PersonaEngine.recordTurn`，而那条线只由
     * [com.nexus.agent.copilot.CopilotEngine]（赛博陪玩）与
     * `RoomBehaviorEngine`（房间）触发 —— 对话板块关着时，设置页里那行
     * 实时读数永远显示「—」，用户看到的就是「开了没反应」。
     *
     * 收起来等对话板块回来，不改任何后台行为（PAD/召回/日记的配置值照旧生效）。
     */
    const val EMOTION_SECTION = false

    /**
     * 运行时「自我学习」（0.9.11 的 `HabitCollector` 三态机）。
     *
     * 0.9.38 起整块下线：方向改成「离线用 AVD 沙盒采数据、训练专用指令集」，
     * 不再让 App 在真机上边用边学。设置页入口已移除，这里同时切断后台入口：
     * - `NexusApplication` 冷启动的 `maybeLearnDaily`；
     * - `NexusAccessibilityService` 的事件钩子（否则用户以前打开过开关，
     *   就会在界面上再也关不掉的情况下继续采）。
     *
     * 历史数据（`habit` 表 / `skills.dat`）不删、不迁移；改回 `true` 即恢复采集。
     */
    const val SELF_LEARNING = false

    /**
     * 运行时「外挂记忆」（0.9.13：白天记轨迹、凌晨巩固成记忆资产）。
     *
     * 同样因为改走离线训练而下线。它的输入侧其实是自我学习那套采集
     * （`AccessibilityTraceAdapter.accept` 只被 `HabitCollector` 调用），
     * 所以这里主要停的是排程与巩固：`MemoryRouter.init`、
     * `MemoryNightShift.schedule` / `maybeRunOnLaunch` / `LegacyHabitImporter`。
     *
     * 既有记忆资产保留可读（`MemoryRouter` 的读路径不受影响），只是不再产出新的。
     */
    const val OFFLINE_MEMORY = false
}
