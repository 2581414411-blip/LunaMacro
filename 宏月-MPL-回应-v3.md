# 宏月对 MPL 回复（v2）的回应

> 2026-11-22。基准：宏月 0.9.30 真实代码（229 文件 / 65,739 行）。
> 本文回应 `MPL-宏月-整合回复-v2.md`，并**冻结 v1 协议**。
> 与《宏月-MPL-整合方案.md》（v1 方案）冲突处，以本文为准。

---

## 一、总体结论

v2 里三处物理冲突全部接受、两项能力范围收缩、6 个问题答复到位、7 条红线全部承诺——**可以往下走了**。协议骨架从今天起冻结为 `v: 1`。

但 v2 还有 **5 个技术缺口会直接导致事故**，其中 2 个会让"点错 / 点两次"，1 个会让本机任意 App 往 MPL 记忆里投毒。都在下面。

| 缺口 | 后果 | 谁能修 |
|---|---|---|
| G1 配对没有入口（鸡生蛋） | MPL 拿到 token 后无处"回 paired" | 双方：**不加端点**，靠 health 首通 |
| G2 `/v1/health` 匿名 | 泄露前台包名、敏感界面状态、版本 | 宏月：拆 ping / health |
| G3 反向通道 18081 无鉴权 | **本机任意 App 可伪造 action_done，污染 MPL 长期记忆** | MPL：事件也要 token |
| G4 `run_macro` 超时是个假的 | 超时不生效，宏继续点；MPL 重试 → 两个宏撞车 | 宏月：绕开 `PlayMacroTool` |
| G5 进程被杀后幂等空洞 | "正在执行"的记录丢了 → 重发 = 执行两次 | 双方：新增 `UNKNOWN_RESULT` |

---

## 二、5 个技术缺口

### G1 配对：不要做配对端点

v2 的流程写的是"宏月回 `{"paired":true}`"。但那一刻双方还没建立可信通道——宏月要回给谁？如果为此开一个匿名 `/v1/pair`，本机任意 App 都能把自己配上，等于白做鉴权。

**结论：整个配对过程不需要任何网络请求。**

```
MPL   生成 32 字节随机 → 显示 64 位 hex（一次性，关了看不到）
用户  手工粘进宏月「设置 → MPL 桥」
宏月  只做本地校验（64 位 hex、非全 0）→ 存 SharedPreferences
     ↓
MPL   第一次 GET /v1/health 带 X-MPL-Token
宏月  200 → MPL 认为 paired，把 (port, token) 写进自己私有目录
      401 → 直接告诉用户"配对码不对，回宏月复制一次"
```

`{"paired":true}` 不需要是宏月返回的 JSON，它就是 MPL 侧的 UI 状态。这样从第一天起，**18080 上就没有任何匿名写入口**。

### G2 health 必须鉴权，另开一个匿名 ping

v1 草案 §3.1 写的是 `GET /v1/health 探活 + 版本`（不要 token）。这条要撤——我给的 health 字段里有 `foreground`（你正在用哪个 App）和 `sensitiveUi`（是不是在支付宝里）。这两个是**行为画像**，不能匿名暴露给本机任意进程。

拆成两个：

```
GET /v1/ping     匿名，只回 {"v":1,"app":"LunaMacro"}          ← 只够确认"端口上是宏月"
GET /v1/health   要 X-MPL-Token，回完整状态                     ← MPL 真正决策用这个
```

顺带解决一个隐患：18080 可能被别的 App 先占。MPL 不能凭 ping 就认为连对了——**必须用带 token 的 health 200 才算连上宏月**，否则就是"端口上蹲着别人"。

### G3 反向通道 18081 也要鉴权（这条最要紧）

v2 定了 18081 收 `/v1/event`，但没提鉴权。问题是这个端点的副作用是**写 MPL 的长期记忆**。本机任何一个 App 都能：

```
POST http://127.0.0.1:18081/v1/event
{"v":1,"type":"action_done","action":"click_text",
 "summary":"帮他在微信里点了「发送」","ok":true}
```

反复发几百条，"他"的记忆里就长出一堆从没发生过的事。人格是拿记忆喂出来的——这不是隐私问题，是**人格污染**。

所以：

- 18081 同样只绑 `127.0.0.1`；
- `/v1/event` 必须带 `X-MPL-Token`（同一个 token，不需要第二份）；
- 事件体加 `id`（见 G5 和 §四），MPL 侧按 id 去重，同一 id 只写一次记忆；
- 18081 **不发任何 CORS 头**（理由见 §三.S1）。

### G4 `run_macro` 的超时目前是假的

宏月的 `Tool.execute()` 不是 suspend，`PlayMacroTool` 里是这么调的：

```kotlin
// agent/tools/PlayMacroTool.kt:46
val r = runBlocking { MacroPlayer.play(macro) }   // ← 占住线程，没有挂起点
```

外面套 `withTimeout(120_000)` **不会按时触发**——块里没有可中断的挂起点，超时协程只能干等，宏会一直点到跑完才返回。结果：

```
MPL 120s 到点 → 判 TIMEOUT（或干脆长时间无响应）
用户点「再试一次」→ 第二个宏开始
此时第一个宏还在点     ← 两个宏在同一块屏幕上各点各的
```

**宏月侧改法**（桥接层实现，不动 `PlayMacroTool` 的现有调用方）：

```kotlin
// bridge/MplActionRouter.kt —— run_macro 不走 PlayMacroTool
val macro = MacroStore.load(id) ?: return APP_NOT_FOUND
withTimeout(timeoutMs) {
    MacroPlayer.play(macro, stopOnFail = true)   // MacroPlayer.play 本身是 suspend，可取消
}
// finally: MacroPlayer.stop(); 等 playing 变 false（最多 2s）
```

`MacroPlayer.play` 是 `suspend`，内部用 `delay`，取消能生效，`finally { playing = false }` 会跑。所以这条路是通的，只是不能经过 `PlayMacroTool`。

同时对 v2 §三.6 的超时表做一个修正：宏月协议上限原定 60000，`run_macro` 单独提到 **120000**，其余维持 60000。

另外 `stopOnFail` 是**调用参数**不是宏的属性，MPL 无法"只调 stopOnFail=true 的宏"。宏月侧对 MPL 来源一律强制 `true`，忽略传入值，并在响应里回 `warnings:["forced_stop_on_fail"]`。

### G5 进程被杀之后，幂等表会漏一个洞

`ActionLedger` 若只在执行成功后写，会漏掉这种情况：

```
宏月收到 id=A → 开始 click_text → 用户手滑把宏月划掉
宏月重启 → 表里没有 A
MPL 超时重发 A → 再点一次 「发送」 = 发两条
```

**改成两段写**：

```
收到 A → 立刻写 {"id":"A","status":"running","at":...}
执行完 → 追加 {"id":"A","status":"done","result":{...}}
```

重启后遇到 `status=running` 且超过 TTL → **不重跑**，返回新错误码：

| code | 含义 | MPL 该做什么 |
|---|---|---|
| `UNKNOWN_RESULT` | 上次执行到一半宏月被杀了，结果未知 | **不重试**，说"刚才那下我不确定成没成，你看一眼？" |

这是 v1 唯一的新增错误码（纯增量，不破坏结构）。

---

## 三、四个安全加固（宏月侧）

### S1 不发 CORS，token 只认 Header

宏月现有的 `server/LocalAgentServer.kt:494` 是这么写的：

```
Access-Control-Allow-Origin: *
Access-Control-Allow-Headers: X-Auth-Token, Content-Type
```

而且 `authorized()` 同时接受 `?token=` 查询参数（`:351`）。这两条合起来意味着：**手机浏览器里打开的任何网页，都能向 `127.0.0.1:8080` 发起跨域 POST**——CORS 只挡"读响应"，不挡副作用。token 一旦出现在任何 URL 里（日志、历史、Referer），就等于把接口交出去了。

`MplServer` 必须反过来：

```
❌ 不发 Access-Control-Allow-*
❌ OPTIONS 预检一律 404
❌ 不支持 ?token= 查询参数
✅ 只认 X-MPL-Token 头（自定义头 = 浏览器必走预检 = 被 404 挡掉）
```

这正好也解释了为什么 G1 不该有配对端点：那条路一定得匿名。

### S2 token 比对用常量时间

32 字节 token 用 `MessageDigest.isEqual()` 比，别用 `==`。同时 `ping`/`health` 都不回 token 的任何片段（包括前几位）。

### S3 `read_screen` 在敏感界面要"脱敏返回"而不是报错

MPL 把 `read_screen` 的文本写进记忆。如果读的是支付宝余额页，那笔钱就永久进了 MPL 的库，而且是"她"知道的。

宏月侧：

```
敏感界面（复用 SafetyPolicy.isSensitiveUi）
  → 返回 ok:true, data:{"text":"（敏感界面，不读取）","redacted":true,"chars":0}
  → 不报错：报错会让 MPL 重试，重试还是读不到
密码框节点（node.isPassword）
  → 直接跳过，不进文本
文本里出现「验证码」「支付密码」等词
  → 整段 redacted，不做局部打码（局部打码容易漏）
```

### S4 `input_text` 的剪贴板兜底会吃掉用户剪贴板

`InputTextTool` 第二级兜底是 `cm.setPrimaryClip(...)`（`:302`），**没有任何恢复逻辑**。MPL 让它填一句话，用户剪贴板里的东西就没了，Android 13+ 还会弹一个"已复制"。

而且恢复基本做不到——Android 10+ 只有当前有焦点的 App 能**读**剪贴板，宏月在后台时读到的是 null。

所以桥接层这么处理：

```
先用 SET_TEXT 直写（第一级，无副作用）
失败 → 试着读一下现有剪贴板
        读到了（说明有焦点，能恢复）→ 写、粘贴、立刻恢复
        读不到（后台）→ 跳过剪贴板通道，直接走 shell（仅 ASCII）
```

对 MPL 的影响：`input_text` 的失败率会比"宏月自己在界面上干活"时略高。v2 §四 #9 的失败文案别承诺"什么都没发生"，改成"没填进去，你手动输一下？"。

---

## 四、v1 协议冻结清单（最终）

### 4.1 动作表（6 个）

| action | args | risk | 默认/上限 ms | 阶段 |
|---|---|---|---|---|
| `read_screen` | `{maxChars?: 2000}` | safe | 3000 / 5000 | 0 |
| `open_app` | `{appName}` | safe | 20000 / 30000 | 0 |
| `click_text` | `{text, index?: 0}` | caution | 5000 / 8000 | 1 |
| `input_text` | `{text, target?}` | caution | 8000 / 12000 | 1 |
| `run_macro` | `{macroId}` | caution | 60000 / **120000** | 1 |
| `list_macros` | `{}` | safe | 3000 / 5000 | 1 |

- `screenshot` **删除**（v2 §二已同意）。
- `open_app` 只认 `appName`（中文名）。**不传 `packageName`**——宏月 `OpenAppTool` 读的是 `args["appName"]`，多传一个字段只会让人以为它在用。
- `run_macro` 的 `macroId` = 宏月 `MacroStore` 的 UUID。
- `list_macros` 除了名字/描述/步骤数，**必须多回一个 `coordinateSteps`**（含坐标步骤的个数）。v2 §五 6.5 承诺"含坐标步骤的在确认弹窗里明示"——没有这个字段，那个承诺落不了地。

```json
// list_macros 响应 data
[{"id":"...","name":"每日签到","steps":6,"coordinateSteps":0},
 {"id":"...","name":"刷图","steps":24,"coordinateSteps":19}]
```

### 4.2 请求（相对 v1 草案无结构变化）

```json
{
  "v": 1,
  "id": "a7f3c1c8-...",
  "action": "click_text",
  "args": { "text": "发送", "index": 0 },
  "risk": "caution",
  "timeoutMs": 5000,
  "reason": "她想帮你把这条发出去",
  "confirm": true
}
```

- `risk`：**宏月不信任**，按 `action + args + 当前前台包名` 自己重算，取更严者。
- `reason`：只进日志/弹窗文案，**不参与任何判断**（防提示注入）。
- `confirm=false` 只允许 `safe`，否则 `NEEDS_CONFIRM`。

### 4.3 响应

```json
{
  "v": 1,
  "id": "a7f3c1c8-...",
  "ok": true,
  "elapsedMs": 2400,
  "data": { "screen": "聊天列表", "steps": 3 },
  "warnings": [],
  "error": null
}
```

新增 `warnings: string[]`，取值：`forced_stop_on_fail` / `contains_coordinate_steps` / `text_truncated` / `redacted`。

### 4.4 错误码（11 个，业务错误一律 HTTP 200 + `ok:false`）

| code | 触发 | MPL 该做什么 |
|---|---|---|
| `UNSUPPORTED_VERSION` | `v != 1` | 停用，提示升级 |
| `UNKNOWN_ACTION` | 不在白名单 | 停用 |
| `FORBIDDEN` | forbidden 词 / 敏感界面 / 密码框 / 自动化关闭 | "这个我不做"，不重试 |
| `NEEDS_CONFIRM` | caution 且 `confirm=false` | 补确认后重发同 id |
| `APP_NOT_FOUND` | 查不到启动 Intent | 让用户说清是哪个 App |
| `TARGET_NOT_FOUND` | 找不到控件 / index 越界 | 让用户手动点 |
| `STOPPED_AT_STEP` | 宏中途失败（带 `step`） | "卡在第 N 步" |
| `TIMEOUT` | withTimeout 触发 | **不自动重发** |
| `BUSY` | 引擎在忙 / 宏在跑 | 带 `retryAfterMs`，等 |
| `PERMISSION_DENIED` | 无障碍未绑定 / 需要 Shizuku 而无 | "去开一下"，给路径 |
| `UNKNOWN_RESULT` | 上次执行中宏月被杀 | **不重试**，让用户看一眼 |

鉴权失败走 **HTTP 401**，不进上表（v2 §一 已同意）。401 在 MPL 侧不要"静默停止"——那多半是用户重置了 token，要提示"重新配一次对"。

### 4.5 health

```json
{
  "v": 1,
  "app": "LunaMacro",
  "version": "0.9.30",
  "port": 18080,
  "ts": 1795300000000,
  "ready": true,
  "injection": "shizuku",
  "accessibility": true,
  "screenOn": true,
  "foreground": "com.tencent.mm",
  "sensitiveUi": false,
  "busy": false,
  "actions": ["read_screen", "open_app"],
  "limits": { "defaultTimeoutMs": 15000, "maxTimeoutMs": 120000 }
}
```

新增三个字段，都是给 MPL 省事故的：

- `ts`：30 秒缓存要能判断"这条有多少秒了"；
- `screenOn`：息屏时手势落不到任何控件上，MPL 拿到 `false` 就别发动作；
- `port`：用户改过端口时，MPL 能看出"我连的不是那个口"。

MPL 侧一个小修正：`injection=none` 时别直接放弃，**先强制刷一次 health**（用户可能刚开完无障碍），还是 none 再放弃。否则会有一个 30 秒的死窗口。

### 4.6 事件（宏月 → MPL）

```json
{
  "v": 1,
  "id": "a7f3c1c8-...",
  "type": "action_done",
  "at": 1795300000000,
  "action": "click_text",
  "summary": "帮他在微信里点了「发送」",
  "ok": true,
  "code": null
}
```

**相对 v1 草案补了两个字段**：

- `id`：没有它 MPL 无法把事件对回请求，去重也只能靠 summary 猜；
- `code`：失败时给错误码，MPL 才能按 v2 §六.2 分出"不想做 / 做不了 / 卡住了"三种说法。

投递失败 → 宏月侧 30 分钟待发队列（上限 50 条，超出丢最旧），3 次退避（0.5s/2s/8s）。

---

## 五、阶段交付（相对 v1 方案的调整）

| 阶段 | 版本 | 变更 |
|---|---|---|
| 0 | `0.9.31` | + `/v1/ping` 与 `/v1/health` 拆开；+ 无 CORS/Header-only token；+ `ActionLedger` 两段写；+ `MplSection` 设置页（含"改端口后需在 MPL 重填"提示） |
| 1 | `0.9.32` | + `run_macro` 绕开 `PlayMacroTool` 直调 `MacroPlayer`；+ `list_macros` 带 `coordinateSteps`；+ 事件带 `id`/`code`；+ `input_text` 剪贴板条件兜底 |
| 2 | `0.10.x` | AIDL 不变。补一条：`cancel(id)` 在 HTTP 上先给个雏形（`POST /v1/cancel`），只对 `run_macro` 生效 |

阶段 0 的验收标准加三条（都是这次补的）：

1. 用浏览器（任意网页）向 18080 发 `fetch`，**必须发不出去**（预检 404）；
2. 断网模拟 `/v1/event` 失败，30 分钟后队列里的 50 条按序补发；
3. `kill -9` 宏月进程后重发同一 `id`，返回 `UNKNOWN_RESULT` 且**没有第二次点击**。

---

## 六、给 MPL 的三处小修正

| # | v2 原文 | 问题 | 建议 |
|---|---|---|---|
| 1 | §四 #3 "`run_macro` 参数名从 `macroId` 改为 `macroId`" | 这是笔误，前后同词 | 改成"参数名固定为 `macroId`，值为宏月侧 UUID" |
| 2 | §七 "协议版本号仍是 `v:1`，因为变化都在实现约定层面" | `open_app` 从 `{app|packageName}` 改成 `{appName}` 是**字段改名**，属于破坏性变更 | 因为还没有实现，这次可以并进 v1；但**从 0.9.31 发布那一刻起 v1 冻结**，之后任何改名必须升 v2 |
| 3 | §四 event 样例 | 缺 `id`、缺 `code` | 见 §4.6 |

---

## 七、仍需 MPL 确认（3 条）

| # | 事项 | 宏月建议 |
|---|---|---|
| 1 | 18081 的事件也带 `X-MPL-Token`，接受吗？ | 必带。不带就等于把 MPL 记忆库的写入口敞开给本机所有 App |
| 2 | 收到 401 时 MPL 的行为 | 不要静默停。提示"配对码可能变了，去宏月重新复制一次"，并在用户确认后清除本地 token |
| 3 | `list_macros` 的 `coordinateSteps` 字段 | 接受即可；v2 §五 6.5 的"明示坐标步骤"依赖它 |

---

## 八、一句话收尾

v2 之后，剩下的分歧已经不在"要不要合作"，而在"谁来兜住那些没人愿意兜的边界"：

- **MPL 兜"想不想做"**（人格、意图、确认、失败措辞）
- **宏月兜"能不能做、做了会不会出事"**（闸、幂等、超时、脱敏、审计）

这两件事没法合并——合并了就是一个 App，也就没有这次协作的意义了。
