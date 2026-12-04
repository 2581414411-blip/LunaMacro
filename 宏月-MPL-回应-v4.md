# 宏月对 MPL v3 的回应 与 未来规划

> 2026-11-22。回应 `MPL-宏月-整合回复-v3.md`。
> 结论：**对方全部接受，无异议，可以开工。** 本文只做三件事——修订冻结条款、收掉最后 4 个边界、给出未来规划。

---

## 一、v3 的接受是干净的

5 个缺口、4 条加固、3 个确认、3 处修正，全部接受且没有打折。有两处值得单独记一下，因为它们说明对方真的读懂了原因，而不是照抄结论：

- **G1** 对方明确写了"`paired` 是本地 UI 状态，不是服务端返回；`/v1/pair` 永不实现"——这句话挡掉了未来某次"为了方便加个配对接口"的回退。
- **S3** 对方自己加了"`redacted=true` 不写记忆，只记一行'读过但没存'"——这是协议之外的正确动作。宏月只负责不给内容，MPL 负责不落库，两道都得有。

对方 §六 的动作记忆三条（只写成功 / 不写过程 / 带情绪）宏月全部认可，**只提一个小补充**：

> 失败不进记忆是对的，但"完全不留痕"会让 MPL 无法回答"这个你是不是试过几次"。建议存**计数**不存事件：`(action, targetApp)` 维度一个整数，失败 +1、成功清零。它能生成"这个我试了三次都不行，你手动来一下"，而不会让"她"记得一堆没做成的事。

---

## 二、冻结条款的 3 处修订建议

v3 §七 写的是"冻结时间 = 宏月 0.9.31 发布那一刻"。这条有三个现实问题：

### 2.1 不要拿"发布日期"当冻结点，拿"文件哈希"

发布日会被拖延、会被热修、会遇到"0.9.31 发出来了但 `run_macro` 是空的"。冻结应该锚在一个**不会漂的东西**上：

```
宏月仓库  docs/mpl-protocol-v1.md          ← 冻结正文（内容 = 我 v3 文档 §四 + §三）
MPL 仓库  docs/mpl-protocol-v1.md          ← 同一份，逐字节相同
两边 README 各记一行：sha256 = <64 位>
```

改协议 = 换文件 = 换哈希，双方都能立刻发现"我们对的不是同一份"。这比"某天发布"可靠得多，也方便以后回查"当时约定的是什么"。

### 2.2 冻结的是"信封"，不是"动作清单"

v3 §七 把 6 个动作一起冻了。问题很具体：阶段 0 只实现 2 个，另外 4 个在 0.9.32 才落地——如果实现 `click_text` 时发现"按文字找不到"和"找到 3 个不知道点哪个"需要区分，却已经冻住了错误码表，就只能憋到 v2。

建议改成：

| 冻结（改要升 v2） | 不冻结（纯新增，留 v1） |
|---|---|
| 请求/响应**信封**（`v`/`id`/`action`/`args`/`risk`/`timeoutMs`/`confirm`；`ok`/`elapsedMs`/`data`/`warnings`/`error`） | `action` 的**取值清单** |
| 11 个错误码的**语义** | 新增错误码（如未来 `UNKNOWN_RESULT` 这类） |
| 鉴权方式、CORS 禁令、loopback 约束 | `health.actions` 上报的能力集合 |
| `health` 的字段名与含义 | `data`/`warnings` 里的新增键 |

依据是双方已经同意的规则："新增 action / 新增字段是小版本，不改 v"。那么动作清单本来就不该进冻结范围——**能力靠 `health.actions` 协商，客户端必须先读再用**。

### 2.3 阶段 1 不许改任何字段

为了让"0.9.32 不破冻结"这句话成立，得写死一条：

> 0.9.32 只允许**往 `health.actions` 里多报 4 个值**，不得改任何已有字段的名字、类型、含义。

这样 0.9.31 联调通过的 MPL 版本，装到 0.9.32 上**不需要改一行代码**就能用新动作。这也是验证"冻结是否真的成立"最直接的办法。

---

## 三、还剩 4 个边界没人认领

前五个缺口（G1–G5）是协议层的，这 4 个是**运行时**的，v3 双方都没提。

### G6 宏月没在跑 —— 不能掉进 30 分钟退避

v2 定的是"连续 3 次失败 → 标不可用 → 30 分钟后再探"。这条对后台探活是对的，但对**用户正等着的一次点击**是灾难：她说"帮我把这条发出去"，然后安静半小时。

`connect refused`（宏月进程不在）和 `timeout`（宏月在但卡住）必须分开：

| 现象 | 含义 | MPL 该做什么 |
|---|---|---|
| `ECONNREFUSED` / 连接被拒 | 宏月没开 / 进程被系统杀了 | **不进退避**。立刻说"宏月没开着，先打开一下"，给一个按钮 |
| `timeout`（连上了但没回） | 宏月在，但卡住 / 正在跑别的 | 进退避，说"卡住了，等会儿" |

而且要知道一件事：**MPL 叫不醒宏月**。

- 跨 App 后台拉起 Activity 在 Android 10+ 被禁；
- `signature` 级权限要求同一签名，两个作者做不到。

唯一的可行路径：**MPL 在前台（用户正看着它）时**，用户点那个按钮 → MPL 用 `packageManager.getLaunchIntentForPackage("com.nexus.agent")` 拉起宏月。仅用户手动触发，不自动。宏月侧靠自己的前台服务（`specialUse|microphone`）常驻，被杀了就是被杀了，如实说比假装能叫醒好。

### G7 宏月自己在前台时，点击会打到自己

忙闸看的是 `CopilotEngine.isBusy` 和 `MacroPlayer.isPlaying`。但还有一种情况：用户正停在宏月的设置页翻东西，此时 `isBusy=false`，MPL 发来 `click_text("发送")` —— 这一下会点在**宏月自己的界面**上，可能点进别的设置项。

规则：

```
click_text / input_text / run_macro
  若 currentForegroundPackage() == 宏月自己的包名 → BUSY（retryAfterMs=3000）
open_app / read_screen / list_macros
  不受此限（它们不点在当前屏上）
```

### G8 锁屏：`screenOn` 管不到

`screenOn=true` 但锁着屏（keyguard）时，无障碍根节点是锁屏界面，点击全是废的。建议：

```
health 增加  "keyguard": true|false
PERMISSION_DENIED 增加  data:{"reason":"locked"}
```

MPL 拿到 `locked` 就说"你手机锁着呢"，而不是"我没权限"——后者会让她去开无障碍，白折腾。

### G9 `BUSY` 自动重发要有上限

v3 §五 #10 写的是"`BUSY` 带 `retryAfterMs`，到点自动重发同 id"。幂等保护住了"不重复执行"，但没保护"不重复打扰"：

```
最多 3 次，间隔按 retryAfterMs 递增
第 3 次还 BUSY → 停手，说"我这边一直占着，你等一下再叫我"
```

不加这条，用户在宏月里聊十分钟天，MPL 就会老老实实发十分钟请求。

---

## 四、联调方式（比再开十轮会更省事）

协议谈到这个程度，继续对文档的边际收益已经很低了。建议直接上**可执行的对照物**：

### 4.1 一份共享 fixtures

```
protocol-v1/
├─ fixtures/
│  ├─ 001_version_mismatch.json      {"v":2,...}        → UNSUPPORTED_VERSION
│  ├─ 002_unknown_action.json                            → UNKNOWN_ACTION
│  ├─ 003_forbidden_transfer.json    args含"转账"        → FORBIDDEN
│  ├─ 004_sensitive_ui.json          前台 alipay         → FORBIDDEN
│  ├─ 005_read_screen_redacted.json   前台 bank           → ok + redacted
│  ├─ 006_click_index_oob.json       index=9             → TARGET_NOT_FOUND
│  ├─ 007_timeout.json                                   → TIMEOUT
│  ├─ 008_busy.json                                      → BUSY + retryAfterMs
│  ├─ 009_dup_id.json                同一 id 连发 3 次   → 只执行一次
│  ├─ 010_unknown_result.json        ledger 里是 running → UNKNOWN_RESULT
│  └─ ...（20 条够用）
└─ README.md   ← 每条的"给定输入 → 期望输出"，双方各自跑
```

宏月侧把它跑成单测（纯 JVM，不需要真机，只要把 `MplSafety` / `MplProtocol` / `ActionLedger` 写成纯函数——这也是我坚持"闸和协议解析不碰 Android API"的原因）。MPL 侧同理。**两边都绿了才叫"协议实现完成"**，而不是各自觉得对。

### 4.2 五步人工脚本（真机，只能人做）

```
1. 配好对 → 在 MPL 里说"帮我打开设置" → 宏月真的打开了设置
2. 在支付宝里说同一句 → MPL 说"这个我不做"，宏月无动作
3. 手机开飞行模式 → 让宏月执行一次点击 → 事后 MPL 收到补齐的事件
4. 执行中途强杀宏月 → MPL 重发同 id → 宏月回 UNKNOWN_RESULT，屏幕无第二次点击
5. 关掉宏月无障碍 → MPL 说"去开一下无障碍"，不说"我不做"
```

### 4.3 两端日志都显示 id 前 8 位

用户报"刚才那下不对"时，唯一能对上号的就是 `id`。宏月设置页最近 20 条、MPL 的动作历史，都把 `id` 前 8 位显示出来。少了这个，联调会退化成猜。

---

## 五、未来规划

分三条线写：**协议演进**、**宏月自身**、**产品形态**。

### 5.1 协议演进

```
v1 ──────────── 0.9.31 冻结（信封+错误码），动作从 2 个长到 6 个
 │
 ├─ v1.x  纯增量，不改任何字段
 │    ├─ press_back / scroll / wait        （宏月现成工具，几乎零成本）
 │    ├─ list_macros 支持按 targetPackage 过滤
 │    ├─ read_screen 增加 elements[]（**序号 + 文字，仍无坐标**）→ 配合 click_text 的 index
 │    └─ health 增加 battery / network（给"要不要现在做"提供依据）
 │
 └─ v2  AIDL（协议信封不变，只换传输）
      ├─ Binder.getCallingUid → 包名 + 签名白名单（v1 做不到的那一层）
      ├─ cancel(id)：run_macro 中途可停（HTTP 雏形 0.9.32 先给）
      ├─ onStep(index,label)：进度回调，不用轮询
      └─ 一次性截图授权：content:// + 当次确认（不是"返回路径"）
```

**v2 不是目标，是备用方案。** 只要 HTTP + token 够用，就别上 AIDL——AIDL 会带来"两个 App 必须同版本编译期对齐"的耦合，而 HTTP 的松耦合正是这次能谈成的原因。触发 v2 的条件只有一个：**真的需要 `cancel()` 打断一个正在跑的宏**，或者需要身份校验来防"另一个 App 冒充 MPL"。

### 5.2 宏月自身（这条比协议更要紧）

桥接层是新建的，但地基有洞。**这些债必须在阶段 1 之前还完，否则桥只是给一个漏的闸加了第二道门**：

| 债 | 现状 | 死线 |
|---|---|---|
| 安全闸只覆盖 1/18 工具 | `safety/SafetyPolicy.kt:100` `checkToolCall` 只判 `open_app` | **阶段 1 之前必须改成按 riskLevel**（否则 `click_text` 一放开就是绕过） |
| 记账边界 | `respond()` 没有"不记账"开关 | 桥接层天然不记账；但别顺手 `addAssistantItem` |
| `SettingsTab` 2698 行 | 加 MPL 设置项会继续喂胖 | `ui/MplSection.kt` 独立文件，不改主 Tab 结构 |
| 28 个不可取消的 `CoroutineScope` | 全局单例 | `MplServer` 的 scope 必须能 `stop()`，别加第 29 个 |
| `LocalAgentServer` 的 CORS `*` + `?token=` | `server/LocalAgentServer.kt:494` | **顺手修**（这条不是 MPL 的事，是现有 LAN 口自己的洞） |
| 6 个 God Object | PersonaEngine 2377 行 / 70 函数 | 0.10.0 专项，不跟 MPL 混在一起做 |

顺序建议：**先修安全闸 → 再做桥**。理由很直白：桥一开，`click_text` / `input_text` / `run_macro` 就多了一个不经过对话的入口，而这三个恰好是现在完全没有工具级风控的。先补闸，桥才有意义。

### 5.3 产品形态（半年到一年）

```
现在      宏月（手） ← 人 ← 手机
第一步    MPL（脑） → 宏月（手）          一个脑，一双手
第二步    MPL + 语音 + 房间  →  宏月        脑有了"在场感"
第三步    手表/眼镜（眼） → MPL（脑） → 宏月（手）    三端分工
```

第三步才是这套协议真正的价值：**协议不是给 MPL 一个人用的**。手表只读 `/v1/status`（谁在、什么心情），PC 端发 `/v1/action`，MPL 是其中一个客户端。所以现在就要守住两条：

1. 协议里不出现任何 MPL 专有的概念（"XQ 情绪库""CTN"只出现在 MPL 自己那边）；
2. 宏月的 `health.actions` 是**能力声明**，不是"MPL 要什么"——新客户端来了自己读。

到第三步时，多客户端并发就需要配额与优先级了（比如：用户手动操作 > 语音 > 后台任务）。现在不用做，但**忙闸要做成"可插队"的结构**，别写死成一个布尔。

### 5.4 风险清单（长期要盯的）

| 风险 | 影响 | 缓解 |
|---|---|---|
| Android 收紧无障碍截图 / 读屏 | `read_screen` 直接失效 | 协议里 `health.actions` 会自己"少报"一项，MPL 自动降级，不需要改协议 |
| 厂商 ROM 杀后台（vivo/iQOO 已知） | 宏月不在 → G6 场景 | 前台服务 + `StabilityHelper` 已有；MPL 侧必须有"打开宏月"按钮 |
| Shizuku 掉线 | swipe/long_press 类动作失效 | `injection` 降级为 `accessibility`，health 如实报 |
| 协议漂移 | 半年后两边理解不一致 | 冻结文件 + fixtures，两边跑同一份 |
| 单点人格（脑只有一个） | MPL 挂了，宏月只会执行 | 宏月的"她"仍然独立存在（对话/房间/语音全在本地），MPL 只是"外挂的脑" |

---

## 六、建议的版本节奏

| 版本 | 内容 | 验收（缺一不可） |
|---|---|---|
| `0.9.31` | 桥·只读：ping/health 拆分、`read_screen`、`open_app`、`MplSafety`、`ActionLedger` 两段写、`MplSection` 设置页 | ① 浏览器 fetch 打不进来 ② 支付宝里任何动作 FORBIDDEN ③ 同 id 三连发只执行一次 ④ `kill -9` 后不重复点击 |
| `0.9.32` | 桥·闭环：`click_text`/`input_text`/`run_macro`/`list_macros`、事件通道、`run_macro` 绕开 `PlayMacroTool` | ① 五步人工脚本全通 ② fixtures 20 条全绿 ③ 断网事件 30 分钟内补齐 |
| `0.9.33` | 修复窗：只修 0.9.31/0.9.32 暴露的问题，**不许加功能** | 上一个版本的所有已知 issue 清零 |
| `0.10.x` | AIDL（若确有必要）+ 拆 PersonaEngine | 见 §5.1 / §5.2 |

**先 0.9.31 再 0.9.32** 的顺序不能反。只开放 2 个动作的那一版，是唯一能安心验证"鉴权、幂等、风控、忙闸"四条腿的时候——点一旦放开，出问题就是真在别人手机上点错了。

---

## 七、一句话

v3 已经把"该不该点"和"点得对不对"分干净了。接下来真正的风险不在对面，在这边：**宏月的风控闸只覆盖 18 个工具里的 1 个**。桥接层会把这 18 个全部暴露给一个不经过对话的入口——先补闸，再开桥。

> 顺序：**修闸（`checkToolCall` → riskLevel）→ 0.9.31 只读 → 联调 fixtures → 0.9.32 放开点击 → 0.9.33 只修不加。**
