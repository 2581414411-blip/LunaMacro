# MPL × 宏月（LunaMacro）整合方案

> 基准：宏月 **0.9.30**（versionCode 128，229 个 Kotlin 文件 / 65,739 行，59 个测试文件）
> 输入：`MPL-宏月-接口规格.md`（2026-11-22 草案）
> 本文所有"现状"结论都对着真实代码核对过，标注了文件与行号，可以直接拿去改。
>
> **⚠️ 已被 `宏月-MPL-回应-v3.md` 部分取代**：§四（传输/鉴权/幂等）、§五处理链、§十一错误码以 v3 为准。
> 本文保留作为"宏月现状盘点 + 三处冲突的原始论证"，§二（家底）与 §六（红线）仍然有效。

---

## 一、结论先行

MPL 那边的分工判断是对的：**MPL 是脑，宏月是手**。协议骨架（v/id/action/args/risk/error code）也基本能直接落。

但草案里有 **3 处跟宏月现状物理冲突**，必须改；另有 **2 项能力宏月其实没有**，草案当成"已经有了"。

### 必须改的 3 处

| # | 草案说法 | 宏月真实情况 | 处置 |
|---|---|---|---|
| 1 | "宏月已经带 HTTP 服务，加两个端点即可"，端口 8080 | `server/LocalAgentServer.kt` 确实有 8080，但它是**给另一块屏幕（手表/PC）用的局域网口**：`ServerSocket(p)` 绑所有网卡、默认关闭、token 只有 12 位且要用户手输、语义是"外部设备接入" | **不要复用**。新开 loopback-only 端口（建议 18080）+ 独立开关 + 独立 32 字节 token。混在一起 = 开了 MPL 就顺手把聊天口暴露到 WiFi |
| 2 | 鉴权三层："发起方包名 / 签名 SHA-256 在白名单里" | **HTTP 上做不到**。127.0.0.1 的 TCP 连接没有 uid 信息，`/proc/net/tcp` 在 Android 10+ 对普通 App 已隐藏他人 socket（只能靠 Shizuku shell 尽力而为，不可靠）。只有 AIDL 的 `Binder.getCallingUid()` 才是可信身份 | v1 只做 **loopback + token**，并在协议里预留 `auth` 字段；v2 上 AIDL，那时"包名+签名"才成立 |
| 3 | "一票否决两个 App 都要挡" | 宏月现有的 `SafetyPolicy.checkToolCall`（`safety/SafetyPolicy.kt:100`）**只拦 `open_app` 一个工具**，其余 17 个工具直接放行；草案的 forbidden 词表（红包/下单/结算/验证码…）宏月侧完全没有 | 新建 `MplSafety`，把 forbidden 词表、敏感界面、密码框三件事在服务端实打实挡一遍；同时把 `checkToolCall` 升级为按风险分级（这个洞对话入口也一直存在） |

### 草案当成"已有"、实际要新建的 2 项

| 能力 | 宏月现状 | 结论 |
|---|---|---|
| `read_screen` | `accessibility/UiTreeParser.kt` 只输出**可交互元素**（最多 30 条，带 center 坐标的 JSON），**没有纯文本读屏**这一层 | 新建 `ScreenTextReader`（~150 行），走无障碍树抽 text/contentDescription，去重、按屏序拼接、限长、跳过密码框 |
| `screenshot` 返回路径 | `agent/ScreenCapture.kt` 只在内存里出 Bitmap；`AuditLogger.saveScreenshot()` 必须先 `startTask()` 才有目录 | 新建落盘路径（`filesDir/mpl/shots/`）+ 返回**相对路径**；但建议 v1 **不开放**（见 §六.7） |

---

## 二、宏月真实家底（核对过的）

| 能力 | 实现 | 对 MPL 的可用性 |
|---|---|---|
| HTTP 服务 | `server/LocalAgentServer.kt`（550 行，原生 `ServerSocket`，零三方依赖）<br>端点：`/api/ping`、`/api/status`、`/api/chat` | **架构可复用**（HTTP 原语抽出来共用），**端口与鉴权不复用** |
| 动作工具 | `agent/tools/ToolRegistry.kt` 注册 **18 个**：click_text / click_id / input_text / open_app / press_back / press_home / scroll / wait / long_press / drag / double_tap / multi_touch / play_macro / list_macros / start_game_auto / stop_game_auto / web_search / schedule_task | 覆盖草案 action 清单 5/6 |
| 执行闸（四道） | `agent/Executor.kt:692` `executeTool()`：插件白名单 → 自动化总闸 → 安全策略 → 审计日志，出口 `executeToolGuarded()` | **MPL 必须走这里**，别自己 `ToolRegistry.get().execute()` |
| 无障碍 | `accessibility/NexusAccessibilityService.kt`（373 行）：读树、`performClick` 降级、`captureScreen`（API 30+，必须非主线程） | 直接可用。注意：对外声明的类名伪装成 `SelectToSpeakService`，设置页提示文案要一致 |
| 注入 | `agent/tools/ToolSupport.kt`：Shizuku 优先 → 无障碍 `dispatchGesture` 降级（**只有 tap 有降级**，swipe/long_press/drag/multi_touch 纯 Shizuku） | 环境探测要如实回报，否则 MPL 会一直重试 |
| 宏引擎 | `macro/MacroPlayer.kt`（280 行）：`CLICK_TEXT`（text/index/expectPkg，**找不到绝不退回坐标**）、`OPEN_APP`、`TAP/SWIPE/LONG_PRESS/...` 坐标类 | `CLICK_TEXT` 完全符合草案原则；坐标类步骤要单独处理（见 §六.5） |
| 安全策略 | `safety/SafetyPolicy.kt`（190 行）：任务文本级 / `open_app` 级 / 敏感界面 / 敏感参数词 | 部分可复用，覆盖面不够 |
| 自动化总闸 | `system/AutomationPolicy.allowsAction()` | 必须接，用户关掉就一点都不能动 |
| 插件作用域 | `plugin/PluginScope.blockReason(toolName)` | MPL 场景下为 null（不限），但执行路径会自动走一遍，无需特殊处理 |
| 审计 | `audit/AuditLogger.kt`：**必须先 `startTask()`**，否则 `recordStep` 直接 return | 不适合按动作记，新建轻量 `MplLog` |
| 超时熔断 | `copilot/CognitiveScheduler.kt`：`runLimited(limitMs, stage){}`、`Source.HTTP(background=true)` 已存在 | 直接复用，别再写一套 |
| 记账边界 | `persona/LocalDigitalBeing.recordTurn()` 是唯一汇点（0.9.28/29 的血教训） | **MPL 的动作一律不记账**，见 §六.1 |

---

## 三、动作映射表（逐项对着代码）

| MPL action | 宏月落点 | 参数差异 | 结论 |
|---|---|---|---|
| `read_screen {maxChars}` | **新建** `ScreenTextReader` | — | 新建（无现成） |
| `open_app {app \| packageName}` | `OpenAppTool`（读 `args["appName"]`，中文名→包名解析） | 宏月只认 `appName`，不认 `packageName`；包名要新增一条解析分支（`getLaunchIntentForPackage` 直接可用） | 包装 |
| `click_text {text, index}` | `ClickTextTool`（`text` / `index`，忽略大小写，多命中按 Y 排序） | **完全一致** | 直接可用 |
| `input_text {text, target}` | `InputTextTool`（`text` / `target` / `pressEnter`，三级兜底：SET_TEXT → 剪贴板+PASTE → shell） | 一致，且更强 | 直接可用 |
| `run_macro {macroId}` | `PlayMacroTool` 读的是 **`macroName`**，`MacroStore.findByName()`；按 id 取用 `MacroStore.load(id)`（已存在） | 需改路由：先按 id，取不到再按名字 | 包装 |
| `screenshot {}` | `ScreenCapture.captureBitmap(720)`（内存 Bitmap） | 无落盘、无路径 | 新建（建议 v1 不做） |

> ⚠️ 还有一个草案没写、但必须补的：`run_macro` 用的是 `MacroPlayer.play(macro)`，**默认 `stopOnFail=false`**（错一步继续往下走）。MPL 场景必须传 `stopOnFail=true` —— 否则"卡在第二步"会被报成"跑完了"。

---

## 四、三件必须先定的事

### 4.1 传输：新开一条 loopback 通道，别碰 8080

```kotlin
// bridge/MplServer.kt 核心三行
val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
val ss = ServerSocket(port, 8, loopback)   // ← 只绑 127.0.0.1，物理上外部连不进来
```

| | 现有 8080（LocalAgentServer） | 新建 18080（MplServer） |
|---|---|---|
| 绑定 | `ServerSocket(p)` → 所有网卡 | 只绑 `127.0.0.1` |
| Token | 12 位、去掉 0/O/1/I，给人手输 | 32 字节随机 hex，配对时机器写 |
| 语义 | 外部设备接入（手表/PC） | 同机协作（MPL） |
| 默认 | 关 | 关（首次配对后开） |
| 端点 | ping / status / chat | health / action |

好处很实在：MPL 这边什么权限都没给，也不会因为开了 MPL 而让 WiFi 上多一个口。

### 4.2 鉴权：v1 只能到 token，v2 才谈身份

事实层面：

- **HTTP**：服务端能拿到的只有 IP（恒为 127.0.0.1）、端口、Header。**拿不到包名**。想反查只能读 `/proc/net/tcp` 拿 uid —— Android 10+ 对 App 隐藏他人 socket，只有走 Shizuku（shell uid 2000）读到的才完整，而且不同 ROM 行为不一致。**不能当唯一防线**。
- **AIDL**：`Binder.getCallingUid()` 是内核给的，不可伪造；再 `PackageManager.getPackagesForUid(uid)` → 签名 SHA-256 比对 → 自定义 `signature` 级权限按包签名授予。这才是草案第三层的真正形态。

所以：

```
v1（HTTP，本次）：loopback + 32 字节 token（HMAC 常量时间比对）
v2（AIDL，0.10.x）：签名级权限 + getCallingUid 校验 + token 继续保留
```

配对流程（v1）：

```
MPL 生成 32 字节随机串 → 显示成 64 位 hex 二维码 / 文本
  ↓ 用户在宏月「设置 → MPL 桥」粘贴
宏月存入自己的 SharedPreferences（不落日志、不进备份）
  ↓ 双方各持一份，MPL 侧存在自己私有目录
```

### 4.3 幂等：必须真的做，`id` 就是全部意义

草案说"同一个 id 只执行一次"，理由是"MPL 超时会重发"。这个理由是对的，而且后果很具体：**重发一次 `click_text("发送")` = 发两条消息**。

`ActionLedger` 设计（一个文件，~90 行）：

```
内存 LinkedHashMap LRU，容量 64，TTL 10 分钟
   命中 → 直接返回上次的完整响应（byte-identical），不再执行
未命中 → 执行 → 写回
落盘：filesDir/mpl/ledger.jsonl（只追加，启动时读最后 200 条重建，防进程被杀）
并发：同一 id 并发进来 → 后来的等前一个完成（CountDownLatch），不是各跑一次
```

---

## 五、落位架构

新增一个包 `com.nexus.agent.bridge`，**不动现有任何业务代码**（只加调用），这是最小改动原则：

```
app/src/main/java/com/nexus/agent/bridge/
├─ MplServer.kt        ~260 行  loopback HTTP 服务，2 个端点，独立开关
├─ MplProtocol.kt      ~200 行  请求/响应数据类 + 解析 + 版本 + 错误码常量
├─ MplActionRouter.kt  ~220 行  action → 工具映射（6 个白名单动作）
├─ MplSafety.kt        ~150 行  forbidden 词表 / 敏感界面 / 密码框 / 风险重算
├─ ActionLedger.kt     ~90 行   幂等 + TTL
├─ MplLog.kt           ~110 行  按动作的轻量日志（审计独立，不复用 AuditLogger）
├─ MplEventClient.kt   ~120 行  反向通道 POST /v1/event + 失败待发队列
└─ ScreenTextReader.kt ~150 行  read_screen 真实实现

server/HttpPrimitives.kt  ~150 行  ← 从 LocalAgentServer 抽出（readHead/readBody/writeJson/quote）
ui/MplSection.kt          ~180 行  ← 设置页：开关/端口/配对码/最近 20 条调用
```

### 请求处理链（顺序不能变）

```
POST http://127.0.0.1:18080/v1/action
  ①  版本闸    v != 1                        → UNSUPPORTED_VERSION
  ②  鉴权闸    token 常量时间比对              → 401（不算错误码，直接拒）
  ③  幂等闸    ActionLedger.hit(id)          → 原样返回上次结果
  ④  忙闸      全局 ActionGate（Mutex）        → BUSY
  ⑤  白名单    MplActionRouter.known(action) → UNKNOWN_ACTION
  ⑥  风险闸    MplSafety.evaluate()          → FORBIDDEN / NEEDS_CONFIRM
  ⑦  总闸      AutomationPolicy.allowsAction → FORBIDDEN(automation_off)
  ⑧  环境闸    无障碍绑定 / Shizuku 可用       → PERMISSION_DENIED
  ⑨  执行      Executor.executeToolGuarded() + withTimeout(timeoutMs)
  ⑩  记账      ActionLedger.put(id, result) + MplLog.append()
  ⑪  回报      同步 HTTP 响应 ＋ 异步发 /v1/event
```

**④ 忙闸为什么必要**：宏月的模型实例只有一份，`CopilotEngine.isBusy` 为真时 UI 正在跟用户聊天；`MacroPlayer.isPlaying` 为真时宏正在回放。MPL 这时候插一个 `click_text`，等于在用户打字时抢鼠标。

```kotlin
// 复用已有的语义，不新造轮子
if (CopilotEngine.isBusy || MacroPlayer.isPlaying) return BUSY
```

**⑨ 超时怎么给**：草案默认 15000 上限 60000。宏月实际耗时参考：

| 动作 | 典型耗时 | 建议默认 |
|---|---|---|
| read_screen | 30–80ms | 3000 |
| click_text | 100–300ms | 5000 |
| input_text | 300–800ms（含 `Thread.sleep(350)` 聚焦重试） | 8000 |
| open_app | **冷启动 1.2–4s**（`MacroPlayer` 里都硬等 1200ms） | **20000** |
| run_macro | 不定 | 60000 |
| screenshot | 200–900ms（主线程调用会死锁，必须 IO 线程） | 5000 |

按上表 clamp，避免 MPL 给 15s 却在 `open_app` 上误判超时然后重发。

---

## 六、七条红线（宏月侧）

### 6.1 不记账 —— 记忆归 MPL，宏月只回报

`LocalDigitalBeing.recordTurn()` 是唯一记账汇点（好感度、PAD、长期记忆）。0.9.29 加认知调度器时踩过一次：本地应答**不记账**，否则拿机器拼的话去喂情绪引擎就是假数据。

MPL 的动作同理：**执行完只回报，绝不写 `recordTurn`、绝不 `markChatNow`**。否则"帮点了一个按钮"会变成一条人格记忆，两边记忆还会打架。

### 6.2 确认只由 MPL 弹一次

草案 §2.1 有 `confirm`，§5 时序里 MPL 弹一次窗。宏月这边**不再弹**——两个 App 各弹一次，用户会以为点了两件事。

宏月只做一件事：`risk=caution` 且 `confirm=false` → 返回 `NEEDS_CONFIRM`，不执行。

### 6.3 不信 MPL 报的 `risk`，自己重算取更严

`reason` 字段只用于日志和弹窗文案，**绝不参与任何判断**（防提示注入）。风险等级由宏月按 `action + args + 当前前台包名` 自己算，与 MPL 报的取更严者。

### 6.4 敏感界面整体拒绝

复用 `SafetyPolicy.isSensitiveUi()`（包名关键词 + 应用中文名）。在支付宝/银行/证券里，MPL 发什么动作都返回 `FORBIDDEN`，理由就是现有的 `SENSITIVE_UI_MSG`。这条宏月已经写在 `CopilotEngine.runAgentTask` 里了，桥接层抄同一句话，用户看到的措辞才一致。

### 6.5 `run_macro` 要按步骤类型分级

`MacroPlayer` 支持坐标类步骤（`TAP/SWIPE/LONG_PRESS/MULTI_TOUCH`）。草案原则是"坐标一律不用"，那 `run_macro` 就跑不了录制的游戏脚本。

建议：

```
宏的所有步骤 ⊆ {CLICK_TEXT, OPEN_APP, WAIT}  → 允许，risk=safe
宏含任何坐标类步骤                            → risk=caution，且必须 confirm=true
                                               并回报 warnings:["包含 3 个坐标步骤"]
宏来自「她学会的动作」（CLICK_TEXT 为主）      → 永远 stopOnFail=true
```

### 6.6 `input_text` 遇密码框直接拒

`InputTextTool.verifyWritten()` 对 `node.isPassword` 是"信任返回值"—— 对 LLM 自我校验够了，对"另一个 App 远程让我填密码"不够。桥接层前置判断：目标节点 `isPassword=true` → `FORBIDDEN`。

### 6.7 v1 不开放 `screenshot`

三个理由：

1. 跨 App 读私有目录不行，要么 base64（大、慢、走 HTTP body），要么 `FileProvider` + 临时授权（多一层权限面）；
2. 截图里可能有支付、聊天、验证码，MPL 拿到就等于把整屏交出去；
3. `read_screen` 已经能覆盖"她要判断界面是什么"的绝大多数场景。

如果 MPL 确实需要，v2 走 `content://` + 一次性 URI 授权 + 用户当次确认，而不是"返回一个路径"。

---

## 七、和宏月已有机制的咬合点

| 宏月机制 | 桥接层怎么接 | 为什么重要 |
|---|---|---|
| `Executor.executeToolGuarded()` | 所有 action 最终都调它 | 那 4 道闸是 0.9.13 特意留的底线，绕过去等于"关掉自动化以后，外部还能替你点屏幕" |
| `AutomationPolicy.allowsAction()` | 第 ⑦ 道闸再查一次 | UI 入口已拦，但外部入口是新面，必须显式查 |
| `CognitiveScheduler.runLimited()` | 长动作（`run_macro`）套 60 分钟总闸 | 已有实现，不重复造 |
| `CognitiveScheduler.Source.HTTP` | 日志与超时策略沿用 | 枚举已经有 `HTTP(true)`，加个 `MPL(true)` 即可 |
| `NexusAccessibilityService.isServiceRunning()` | health 端点如实回报 | 宏月自己都被 vivo/iQOO 杀过，要让 MPL 看到真状态而不是乐观值 |
| `ShizukuManager.isShizukuAvailable()` | health 里分 `shizuku / accessibility / none` | swipe/long_press 只有 Shizuku 能跑，MPL 得知道哪些动作此刻根本不可用 |
| `MacroPlayer.isPlaying` | 忙闸 | 防两个回放同时跑，`stopRequested` 是全局单例（`@Volatile`），并发会互相踩 |

### health 端点定稿（比草案多给 MPL 一些真话）

```json
{
  "v": 1,
  "app": "LunaMacro",
  "version": "0.9.30",
  "ready": true,
  "injection": "shizuku",          // shizuku | accessibility | none
  "accessibility": true,
  "foreground": "com.tencent.mm",
  "sensitiveUi": false,
  "busy": false,
  "actions": ["read_screen", "open_app", "click_text", "input_text", "run_macro"],
  "limits": { "defaultTimeoutMs": 15000, "maxTimeoutMs": 60000 }
}
```

`injection: none` 时 MPL 应该立刻停手，而不是发一堆动作收一堆 `PERMISSION_DENIED`。

---

## 八、分阶段路线图

### 阶段 0 — `0.9.31`「只读与打开」（约 1 个版本周期）

| 交付 | 内容 |
|---|---|
| 端点 | `GET /v1/health`、`POST /v1/action`（仅 `read_screen` / `open_app`） |
| 安全 | `MplSafety` 全量（forbidden 词表 + 敏感界面 + 风险重算） |
| 机制 | `ActionLedger` 幂等、`ActionGate` 忙闸、`MplLog` |
| UI | 设置页「MPL 桥」：开关 / 端口 / 配对码（显示·重置·复制）/ 最近 20 条调用 |
| 测试 | 协议解析 20 例、风控 20 例、幂等 8 例、超时 clamp 6 例 |
| 验收 | MPL 发 `read_screen` 能拿到当前屏文本；在支付宝里发任何动作一律 `FORBIDDEN`；同一 id 连发 3 次只执行 1 次 |

**只开放两个动作是有意的**：先让"看得见"和"打得开"跑通，把协议、鉴权、幂等、风控四条腿站稳，再往上加点击。点的能力一旦放开，出问题就是真在别人手机上点错了。

### 阶段 1 — `0.9.32`「动作闭环」

| 交付 | 内容 |
|---|---|
| 端点 | 补 `click_text` / `input_text` / `run_macro`；反向通道 `/v1/event` |
| 安全 | `run_macro` 步骤分级（§六.5）、密码框拒绝、`click_text` 只按文字（已有） |
| 机制 | 事件待发队列（MPL 没开就落盘，30 分钟有效）、3 次指数退避 |
| 测试 | 动作映射 18 例、`run_macro` 分级 10 例、事件重试 6 例 |
| 验收 | 端到端跑通草案 §5 时序：MPL 判意图 → 确认 → 执行 → 回报 → 记忆写入 MPL |

### 阶段 2 — `0.10.x`「AIDL」

| 交付 | 内容 |
|---|---|
| 接口 | `IMacroService`：`execute` / `cancel` / `isReady` / `protocolVersion` / `onStep` |
| 鉴权 | `signature` 级自定义权限 + `getCallingUid` + 签名白名单（草案第三层这时才真正成立） |
| 兼容 | HTTP 保留但默认关，供旧 MPL / 调试用 |
| 收益 | 跨进程零拷贝、`cancel(id)` 真实可中断、进度回调不必轮询 |

### 阶段 3 — `0.11+`「反过来喂她」

- MPL 把「意图 + 为什么」发过来，宏月回报「执行后的界面摘要」，形成一次纠错闭环（仍不给截图）。
- 宏月的 `HabitMemory`（她学会的动作）**不直接暴露给 MPL**，只通过 `list_macros` 给人看；要不要开放给 MPL 调用，等 v1 跑稳再谈。
- 多端复用同一协议：手表看 `status`、PC 发 `action`，MPL 只是众多客户端之一。

---

## 九、未来规划（宏月自己的线，不只围着 MPL）

```
0.9.31  MPL 桥·只读 ─┐
0.9.32  MPL 桥·闭环 ─┴→ 0.10.0 拆 God Object（PersonaEngine 2377 行/70 函数）
                            ↓
                       0.10.x AIDL + 安全闸改 riskLevel（覆盖全部 18 个工具）
                            ↓
                       0.11  房间/语音打磨 + 记忆衰减漏斗调参
                            ↓
                       0.12  多端协议（手表/PC/车机）+ 插件市场雏形
                            ↓
                       1.0   宏月 = 手（执行），MPL = 脑（记忆与意图），第三端 = 眼（穿戴/眼镜）
```

长期形态值得写清楚，因为它决定了协议该长什么样：

| 角色 | 谁来做 | 关键约束 |
|---|---|---|
| 脑（判断、记忆、人格） | MPL | 永不直接操作界面 |
| 手（点击、输入、读屏） | 宏月 | 永不生成动作语义，只执行 JSON |
| 眼（感知、在场） | 第三端（穿戴/眼镜） | 只上报，不下指令 |

三方之间只走一种东西：**带版本号的 JSON 动作与结果**。这样任何一个角色换实现，其余两个都不用改。

### 宏月这边必须先还的技术债（做桥会踩到）

| 债 | 现状 | 影响 |
|---|---|---|
| 安全闸只覆盖 1/18 工具 | `SafetyPolicy.checkToolCall` 只判 `open_app` | MPL 一放开 `click_text` 就绕过了。**阶段 1 之前必须改成按 riskLevel 判**，否则桥接层只是给一个漏的闸加了第二个门 |
| 6 个 God Object | SettingsTab 2698 / PersonaEngine 2377 / MainActivity 1798 / RoomScreen 1658 / CopilotIslandOverlay 1472 / CopilotEngine 1349 | 加 MPL 设置项会继续喂胖 SettingsTab，先抽 `MplSection` 独立文件 |
| 28 个 `CoroutineScope(SupervisorJob())` 永不取消 | 全局单例 | `MplServer` 的 scope 必须可 `stop()`，别再加第 29 个 |
| 记账边界 | `respond()` 无不记账开关 | 桥接层自己调工具，天然不记账；但**千万别顺手加 `addAssistantItem`** |

---

## 十、需要 MPL 作者确认的 6 个问题

| # | 问题 | 宏月建议 |
|---|---|---|
| 1 | 端口谁定？ | 18080 固定，宏月设置页可改并显示，MPL 侧填 |
| 2 | 配对码谁显示？ | MPL 生成 → 用户在宏月粘贴 → 宏月回 `{"paired":true}`。反向（宏月显示、MPL 输入）也行，但 MPL 有键盘更好输入 |
| 3 | 反向通道端口固定吗？宏月要不要缓存待发事件？ | 建议 MPL 固定一个端口写在配对响应里；宏月侧做 30 分钟待发队列 |
| 4 | `run_macro` 的 `macroId` 是宏月侧 id 还是 MPL 侧映射？ | 宏月侧 `MacroStore` 的 UUID。MPL 通过 `list_macros` 拿清单（阶段 1 加这个只读动作） |
| 5 | `screenshot` 到底要不要？ | v1 不要。`read_screen` 足够；真要图就 v2 走 `content://` 一次性授权 |
| 6 | `timeoutMs` 15s 对 `open_app` 不够（冷启动 1.2–4s，弱机更久） | `open_app` 单独给 20s，其余按 §五 表格 |

---

## 十一、错误码对齐表（宏月侧实现口径）

| code | 宏月触发条件 | HTTP |
|---|---|---|
| `UNSUPPORTED_VERSION` | `v != 1` | 200 + ok:false（协议层错误，不是 HTTP 错误） |
| `UNKNOWN_ACTION` | 不在 6 个白名单里（阶段 0 只有 2 个） | 200 |
| `FORBIDDEN` | forbidden 词命中 / 敏感界面 / 密码框 / 自动化关闭 | 200 |
| `NEEDS_CONFIRM` | `risk=caution` 且 `confirm=false` | 200 |
| `APP_NOT_FOUND` | `getLaunchIntentForPackage` 返回 null | 200 |
| `TARGET_NOT_FOUND` | `findNodes` 空 / index 越界 | 200 |
| `STOPPED_AT_STEP` | `MacroPlayer` 返回 `aborted=true`，`step` 取 `completed+1` | 200 |
| `TIMEOUT` | `withTimeout` 触发 | 200 |
| `BUSY` | `CopilotEngine.isBusy` / `MacroPlayer.isPlaying` / 上一 action 未结束 | 200 |
| `PERMISSION_DENIED` | 无障碍未绑定，或动作需要 Shizuku 而 Shizuku 不可用 | 200 |
| —— | token 不对 | **401**（不算业务错误码，不返回 ok:false 结构） |

> 说明：业务错误统一 HTTP 200 + `ok:false`，只让鉴权失败走 401。这样 MPL 那边的解析只有一条主路径，不会因为 4xx 分支漏处理而把"被拒绝"当成"网络失败"去重试。

---

## 十二、附录：本次不做的（并说明为什么）

| 不做 | 原因 |
|---|---|
| 复用 8080 | 见 §4.1，安全语义冲突 |
| 无障碍互相驱动（MPL 模拟点宏月） | 草案 §3.3 已排除，且必然和宏月自己的 `dispatchGesture` 打架 |
| 让 MPL 叫醒宏月 | Android 10+ 跨 App 唤醒基本被封死；`signature` 权限要求同签名，两个作者做不到。宏月靠自己的前台服务常驻（`specialUse\|microphone`），MPL 探活失败就按草案等 30 分钟 |
| 桥接层记账 | 见 §6.1 |
| 两个 App 都弹确认 | 见 §6.2 |
| `read_screen` 返回坐标 | 读屏只回文字。坐标给了 MPL，下一步必然是"按坐标点"，那就推翻了整份协议的地基 |
