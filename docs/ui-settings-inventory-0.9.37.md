# 设置页 UI 全量清单与有效性判定 · 0.9.37

> 生成：2026-12-06　代码基线：`SettingsTab.kt`（2703 行）/ `MplSection.kt` / `PersonaSettingsScreen.kt`
> 判定方法：不只看「有没有写配置」，而是**顺着每个配置项去找谁读它**。写了没人读 = 死；读了但入口不可达 = 藏；读得到但只在特定条件下才动 = 有条件。

## 标记口径

| 标记 | 含义 |
|---|---|
| ✅ | 有真实消费者，且当前入口可达 |
| ⚠️ | 生效有条件（依赖权限 / 模型 / 其它开关 / 机型），或作用域和文案说的不一致 |
| ❌ | 写了没人读、或说明文案与实现不符、或入口不可达 |
| 🕳 | 反向缺失：有配置、有代码消费，但界面上没有开关 |

---

## 一、页头与陪玩（SettingsTab.kt 194–358）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 1 | 助手名称 | 输入框 | `CopilotConfig.assistantName` | ⚠️ | 人格提示词确实读它（`PersonaEngine.kt:799`），弹幕也读（`CopilotEngine.kt:116`）。但 desc 写「聊天/弹幕里它就用这个名字」——聊天板块已隔离，现在只剩弹幕 |
| 2 | 灵动岛 | 开关 | `isIslandEnabled` | ✅ | `MainActivity.kt:245` 首页恢复时自动拉起；`CopilotIslandOverlay.kt:338/496`、`ThinkingOverlay.kt:161/743` 都拦 |
| 3 | 情绪陪玩 | 开关 | `isCompanionEnabled` | ✅ | `CopilotEngine.kt:191/1160`，开启即 `CopilotEngine.start`；需无障碍 + 悬浮窗 |
| 4 | 允许它操作手机 | 开关 | `AutomationPolicy` | ✅ | 关掉后 `AutomationPolicy.kt:56` 不注入工具 Schema、`:68` 拦截动作 |
| 5 | 查看保活设置步骤 | 按钮 | 无持久化 | ⚠️ | 只有 `RomProfile.isMimu()` 命中才显示（`SettingsTab.kt:308`），非小米机型看不到这个入口 |
| — | 隐私熔断说明 | 纯文本 | — | ✅ | 不是空话：`CopilotEngine.kt:972/1165` 在截图前判 `isSensitiveUi`，且**不看** `SafetyPolicy.isEnabled`，所以关掉「安全策略」也不影响熔断 |

## 二、LLM 与视觉（363–661）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 6 | 配置 LLM | 按钮 → 弹窗 | provider/key/baseUrl/model | ✅ | `LlmClientFactory` 全链路消费 |
| 7 | 测试连通性 & 查余额 | 按钮 | 无持久化 | ✅ | `ApiDiagnostics` |
| 8 | 预热并看一屏 | 按钮 | 无持久化 | ⚠️ | `VisionHub.diagnose`：装载 + 截一屏 + 描述 |
| 9 | 测试视觉模型 | 按钮 | 无持久化 | ⚠️ | `VisionWorkerClient.testInfer`：独立进程再跑一遍 |
| 10 | 读屏模型：xxx | 下拉 | `saveVisionProvider` | ⚠️ | 只被 `CopilotVision.kt:230`（陪玩看屏）和 `PersonaEngine.kt:1596` 读；**发图链路 `VisionRouter` 完全不看它**（只看主 provider + 独立视觉 Key）。用户以为改了读屏模型，发图行为不变 |
| 11 | 配置云端视觉 | 按钮 → 弹窗 | `vision_api_key/model/baseUrl` | ✅ | `VisionRouter.kt:270` 直接读 |

> 8/9 与日志区的「读屏自检」（#29）是**三套都在做「截图→视觉模型」**，结果口径还不一样，排障时容易互相打架。

## 三、跨端接入（667–739）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 12 | 允许外部设备连接 | 开关 | `LocalAgentServer.isEnabled` | ✅ | `NexusApplication.kt:109` 冷启动 `startIfEnabled`；`/api/chat`、`/api/status` 两个口 |
| 13 | 复制 Token / 重置 Token | 按钮 | `LocalAgentServer.token` | ✅ | — |

## 四、语音识别（744–754）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 14 | 配置 ASR Key | 按钮 → 弹窗 | `asr_api_key` / `asr_model` | ❌ | **死配置**。`getAsrApiKey()` 全仓没有任何调用者（只有定义在 `LlmClientFactory.kt:440`），`getAsrModel()` 只在设置页弹窗里回显。真实语音走本地 `LocalAsr`（SenseVoice），模型在「本地模型」区下载 |

## 五、权限与安全（759–796）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 15 | 悬浮窗 | 跳转 | 系统设置 | ✅ | — |
| 16 | 无障碍 | 跳转 | 系统设置 | ✅ | — |
| 17 | 电池优化 | 跳转 | 系统设置 | ✅ | — |
| 18 | 自启动 | 跳转 | 系统设置 | ⚠️ | `StabilityHelper.kt:218` 只列 vivo/iQOO 的 4 个 Intent，失败兜底到应用详情页 |
| 19 | 后台耗电 | 跳转 | 系统设置 | ⚠️ | `StabilityHelper.kt:270` 只认 `com.vivo.pem`，其它机型直接落应用详情页 |
| 20 | 安全策略 | 开关（无标题文案） | `SafetyPolicy` | ✅ | `Executor.kt:712`、`MplSafety.kt:83`、`AgentRunner.kt:99` 三处拦截 |

## 六、自我学习（1788–2225）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 21 | 自我学习 | 开关（需 20 秒免责声明） | `isHabitLearningEnabled` | ✅ | `HabitCollector.kt:90/294`、`HabitMemory.kt:42/58`、`HabitSkillBridge.kt:73` 全部先查开关 |
| 22 | 看她学到了什么 | 按钮 | `HabitStore.loadBrief` | ✅ | — |
| 23 | 现在学一下 | 按钮 | `HabitCollector.learnNow` | ✅ | — |
| 24 | 查看免责声明 | 按钮 → 弹窗 | 无持久化 | ✅ | — |
| 25 | 清除学习数据 | 按钮 → 确认 | `HabitCollector.clearAll` | ✅ | — |
| 26 | 她学会的动作：收下 / 不要 / 让她做 / 忘记 / 清掉记录 | 按钮组 | `HabitSkillStore.setState` | ⚠️ | 状态机完整，但 `HabitSkillBridge.toMacro` 目前**只产 CLICK_TEXT**，7 个 MPL 动作一个都接不进来；复杂路径（多步跨应用）跑不了 |

## 七、外挂记忆（2360–2500）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 27 | 启用外挂记忆 | 开关 | `isMemoryEnabled` | ✅ | `MemoryConsolidator.kt:135`、`MemoryAcceptance.kt:43`、`AccessibilityTraceAdapter.kt:238` |
| 28 | 夜间自动整理 | 开关 | `isAutoConsolidateEnabled` | ✅ | `MemoryNightShift.kt:92/117`，受总闸约束 |
| 29 | 现在整理一次 | 按钮 | `MemoryConsolidator.consolidate` | ✅ | — |

## 八、情感（2247–2344）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 30 | 连续情感（PAD） | 开关 | `isPadEnabled` | ⚠️ | `PadRuntime.kt:178/197/235`、`EmotionEngine.kt:174` 都在用，但 PAD 只在 `PersonaEngine.recordTurn` 被调用时才推进——那条线由 `CopilotEngine.kt:630/647/674/691` 与 `RoomBehaviorEngine.kt:512` 触发。**不陪玩、不进房间，这行实时读数会一直显示「—」** |
| 31 | 情绪调制的记忆召回 | 开关 | `isAffectRecallEnabled` | ⚠️ | `PersonaEngine.kt:371`、`PersonaStore.kt:186`；同上有触发才有效 |
| 32 | 会话日记 | 开关 | `isDiaryEnabled` | ⚠️ | 夜间任务**不受 CHAT_TAB 影响**照常排（`NexusApplication.kt:128/142`），但日记素材来自对话；聊天板块关着时多半「没内容可写」 |

## 九、MPL 桥（MplSection.kt）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 33 | 开启 MPL 桥 | 开关 | `MplServer.isEnabled` | ✅ | 7 动作、`/v1/metrics`、18081 事件通道都在这一版 |
| 34 | 监听端口 + 应用 | 输入 + 按钮 | `MplServer.setPort` | ✅ | 1024–65535 校验，占用有提示 |
| 35 | 配对码 + 保存 / 清除 | 输入 + 按钮 | `MplServer.setToken` | ✅ | 只显示掩码，不显示全文 |
| 36 | 去设置电池不限制 | 按钮 | 系统设置 | ✅ | 条件显示（未忽略电池优化时） |
| 37 | 最近一次连接 / 最近调用 | 只读列表 | `MplLog` | ✅ | 每 2 秒刷新 |
| — | 区块说明文案 | 纯文本 | — | ❌ | 写「这一版开了读屏、打开应用、点击、叫停**四个**动作；会输入文字的还没放开」（`MplSection.kt:78`）。实际 0.9.37 是**七个**动作，含 `input_text` / `run_macro` / `list_macros`。旧文案会让联调方按四个动作设计 |

## 十、预设（2623–2700）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 38 | 导出预设 / 导入预设 | 按钮 + 输入框 | `PresetIO` | ⚠️ | 导出字段含 `heartbeat`（`PresetIO.kt:68`），但设置页**没有心跳开关**；导入会改一个界面上看不见的值 |

## 十一、日志（828–927）

| # | 控件 | 类型 | 绑定 | 判定 | 依据 / 说明 |
|---|---|---|---|---|---|
| 39 | 一键导出日志 | 按钮 | `LogExporter.export` | ✅ | — |
| 40 | 导出模型初始化日志 | 按钮 | `LogExporter.exportVisionInit` | ✅ | — |
| 41 | 读屏自检 | 按钮 → 弹窗 | `VisionSelfCheck.run` | ⚠️ | 与 #8 #9 功能重叠（见上） |
| 42 | 导出所有审计日志 | 按钮 | `AuditLogger.exportAll` | ✅ | — |
| 43 | 导出崩溃日志 / 清空 | 按钮 | `CrashHandler` | ✅ | — |

## 十二、本地模型（ModelDownloadSection 1053–1425）

| # | 控件 | 类型 | 判定 | 依据 / 说明 |
|---|---|---|---|---|
| 44 | 方案选择（PlanOptionRow） | 单选 | ✅ | 瘦身包必须从这里取模型 |
| 45 | 下载 / 安装并生效 / 回滚备份 | 按钮 | ✅ | 暂存 → 备份 → 回滚三段式 |
| 46 | 导入 zip / 导入文件夹 | 按钮 | ✅ | 离线装机路径 |
| 47 | 下载语音模型（SenseVoice，约 229MB） | 按钮 | ✅ | 这才是真正在用的 ASR |

## 十三、关于（937–967）

| # | 控件 | 类型 | 判定 | 依据 |
|---|---|---|---|---|
| 48 | 检查更新 | 按钮 | ✅ | `UpdateChecker` |
| 49 | 实验版 vX · 点这里安装 | 条件按钮 | ✅ | `experimentalUpdate != null` 时出现 |
| 50 | 任务记录与审计 | 按钮 | ✅ | `onOpenTaskArchive` |

---

## 汇总

- **控件总数 50**（12 个开关、4 个输入框、1 个下拉，其余为按钮 / 只读区）
- ✅ 生效 **36**
- ⚠️ 有条件或作用域不符 **13**
- ❌ 无效 **1 个控件 + 1 处文案**：ASR 云端配置（#14）写了没人读；MPL 区块说明写死「四个动作」
- 🕳 反向缺失 **1**：心跳开关（`isHeartbeatEnabled`）只有 `PersonaTab.kt:187` 一个 UI，而那个人格页当前不可达

## ❌ 与 ⚠️ 的处理建议

| 优先级 | 对象 | 建议 |
|---|---|---|
| 高 | ASR 云端配置整块 | 直接删（连同 `getAsrApiKey`/`getAsrModel`/弹窗），或改成「语音模型在本地模型区下载」的一行说明。现在它会让人以为语音要配云端 Key |
| 高 | MPL 区块说明 | 改成「七个动作」，并点明 `input_text` 已有三道闸。这条会直接误导联调 |
| 高 | 心跳隐形开关 | 要么在设置页补一个「主动找你」开关，要么把 `PresetIO` 里的 `heartbeat` 字段去掉 |
| 中 | 视觉三件套（#8 #9 #41） | 合并成一个「视觉自检」，分步显示：权限→截图→装载→推理 |
| 中 | 读屏模型下拉（#10） | 文案改成「陪玩看屏用的模型」，并注明「发图走下面的云端视觉配置」，否则两条视觉链路永远说不清 |
| 中 | 情感三开关文案 | 各自加一句「需要先开启情绪陪玩或进房间」，避免读数恒「—」被当成 bug |
| 低 | 自启动 / 后台耗电 | 按钮文案标注「仅 vivo / iQOO」，其它机型直接落应用详情页 |

## 附：当前不可达的整套 UI（不属于设置页，但挂「设置」名）

| 页面 | 入口 | 状态 |
|---|---|---|
| `PersonaSettingsScreen`（人格调教：名字/身份/口癖/三滑条/模板） | `PersonaTab.kt:365` | 对话板块被 `UiFeatureFlags.CHAT_TAB=false` 隔离 → 不可达 |
| `PluginTab` / `PluginSection` / `DatasetAnnotatorScreen` | `MainActivity.kt:945` | 插件板块 `PLUGIN_TAB=false` → 不可达 |
| `BondCard`（主动找你卡片） | `PersonaTab.kt:438` | 同对话板块 → 不可达 |
| `ScheduleSection`（定时任务） | `MainActivity.kt:1277` | 在首页，**可达** |

> 结论：设置页 12 个开关里，与「对话板块」强绑定的有 4 个（助手名称的作用面、PAD、召回、日记）。它们在 0.9.35 之后不会报错，但**不动**——用户看到的是「开了没反应」。这是整理 UI 时最该先定的事：这四个是留着等对话板块回来，还是收进「高级」折叠区。

---

## 附二：设置页收口结果（2026-12-06，10:10 定稿）

做法沿用 `UiFeatureFlags.CHAT_TAB` / `PLUGIN_TAB`：**常量关掉 = 不进界面**，代码与历史数据都保留，改回 `true` 即恢复。

| 常量 | 默认 | 影响范围 | 原因 |
|---|---|---|---|
| `UiFeatureFlags.EMOTION_SECTION` | `false` | 情感区整块（PAD / 情绪调制的记忆召回 / 会话日记）+ 夜间日记启动兜底 | 三个开关的生效点都在 `PersonaEngine.recordTurn`，只由赛博陪玩 / 房间触发；对话板块关着时读数恒「—」，开了不动 |
| `UiFeatureFlags.SELF_LEARNING` | `false` | **自我学习整块（界面入口删除）** + 冷启动 `maybeLearnDaily` + 无障碍事件钩子 | 方向改为「离线用 AVD 沙盒采数据、训练专用指令集」，不在真机上边用边学 |
| `UiFeatureFlags.OFFLINE_MEMORY` | `false` | **外挂记忆整块（界面入口删除）** + `MemoryRouter.init` / `MemoryNightShift.schedule` / `maybeRunOnLaunch` / `LegacyHabitImporter` | 轨迹池的输入侧就是自我学习那套采集；采集停了，巩固也没了意义 |

最终设置页开关 **9 个**：灵动岛、情绪陪玩、允许它操作手机、允许外部设备连接、安全策略、开启 MPL 桥（其余为输入框 / 按钮 / 只读区）。

**语音识别（ASR）保留**：按 10:10 的决定从隐藏改回常显，`ASR_CLOUD_CONFIG` 常量已删。

改的 3 处误导文案（只动文字）：

| 位置 | 原文 | 改后 |
|---|---|---|
| `MplSection.kt:78` | 「开了读屏、打开应用、点击、叫停**四个**动作；会输入文字的还没放开」 | 「七个动作全开：读屏、打开应用、按文字点、叫停、输入文字、跑宏、列宏；输入文字只回长度，系统页 / 敏感界面 / 密码框三道闸一律拒」 |
| `SettingsTab.kt` 读屏模型 | 「副驾驶问答会带上当前屏幕截图」 | 「陪玩看屏用这个模型；发图不经过这里，走下面的云端视觉模型」 |
| `SettingsTab.kt` 助手名称 | 「聊天/弹幕里它就用这个名字自称」 | 「陪玩弹幕里它就用这个名字自称」 |

**没删的**：`HabitLearningSection` / `MemorySection` 两个 composable 函数体（约 700 行）仍留在 `SettingsTab.kt`，只是没有调用点 —— 要彻底删我再动手。历史数据（`habit` 表、`skills.dat`、`action_memory`、`raw_trace`）一律不删、不迁移，既有记忆仍可读。

`compileDebugKotlin` 通过（46s，BUILD SUCCESSFUL）。版本号未 bump、未出包。
