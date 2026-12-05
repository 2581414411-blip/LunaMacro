package com.nexus.agent.bridge

import android.content.Context
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.nexus.agent.accessibility.NexusAccessibilityService
import com.nexus.agent.accessibility.UiTreeParser
import com.nexus.agent.agent.tools.InputTextTool
import com.nexus.agent.agent.tools.OpenAppTool
import com.nexus.agent.agent.tools.ToolSupport
import com.nexus.agent.copilot.CopilotEngine
import com.nexus.agent.macro.MacroPlayer
import com.nexus.agent.macro.MacroStep
import com.nexus.agent.macro.MacroStore
import com.nexus.agent.macro.StepType
import com.nexus.agent.memory.ScreenFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 动作执行器（协议 §5）。
 *
 * ## 开放的动作
 *
 * | 版本 | 动作 |
 * |---|---|
 * | 0.9.31 | `read_screen` / `open_app`（先把鉴权、幂等、风控、忙闸四条腿压出来） |
 * | 0.9.35 | `+ click_text`（带 settle 与 `changed` 三态）、`+ cancel` |
 * | 后面 | `input_text` / `run_macro` / `list_macros` |
 *
 * ## 为什么动作都走 Executor 的那套判定，而不是自己判一遍
 *
 * 桥接层是"第二个入口"。它和对话入口必须得出同一个结论，
 * 否则同一件事"跟她说话"不让做、"被 MPL 指挥"却能做 —— 那就等于开了个后门。
 * 所以凡是写动作，最终都要过 [com.nexus.agent.safety.SafetyPolicy.assess]。
 */
object MplActionRouter {

    private const val TAG = "MplAction"

    /** 动作正常结果：data + 可选 warnings */
    data class Outcome(val data: JSONObject, val warnings: List<String> = emptyList())

    suspend fun execute(ctx: Context, req: MplProtocol.Request): Outcome = when (req.action) {
        "read_screen" -> readScreen(ctx, req)
        "open_app" -> openApp(ctx, req)
        "click_text" -> clickText(ctx, req)
        "input_text" -> inputText(ctx, req)
        "list_macros" -> listMacros()
        "run_macro" -> runMacro(ctx, req)
        "cancel" -> cancel()
        else -> throw MplSafety.Denied(
            MplProtocol.Code.UNKNOWN_ACTION,
            "本版本不开放动作「${req.action}」"
        )
    }

    // ---------------------------------------------------------------- read_screen

    private fun readScreen(ctx: Context, req: MplProtocol.Request): Outcome {
        val fg = NexusAccessibilityService.currentForegroundPackage()

        // 敏感界面：ok:true + redacted，**不报错** —— 报错会诱发对面重试
        if (MplSafety.shouldRedact(ctx, fg)) {
            val r = ScreenTextReader.Result.redacted()
            return Outcome(
                JSONObject().apply {
                    put("text", r.text)
                    put("chars", 0)
                    put("truncated", false)
                    put("redacted", true)
                },
                listOf("redacted")
            )
        }

        val service = NexusAccessibilityService.getInstance()
            ?: throw MplSafety.permissionDenied("no_accessibility", "无障碍服务没开，我读不到屏幕")

        val root = service.getRootNode()
            ?: throw MplSafety.permissionDenied("locked", "当前界面拿不到内容（可能锁屏了）")

        val maxChars = (req.args["maxChars"] as? Number)?.toInt() ?: ScreenTextReader.DEFAULT_MAX_CHARS
        val r = ScreenTextReader.read(root, maxChars.coerceIn(200, 8000))

        return Outcome(
            JSONObject().apply {
                put("text", r.text)
                put("chars", r.chars)
                put("truncated", r.truncated)
                put("redacted", false)
            },
            if (r.truncated) listOf("text_truncated") else emptyList()
        )
    }

    // ---------------------------------------------------------------- open_app

    private suspend fun openApp(ctx: Context, req: MplProtocol.Request): Outcome {
        val appName = req.args["appName"]?.toString()?.trim().orEmpty()
        if (appName.isEmpty()) {
            throw MplSafety.Denied(MplProtocol.Code.APP_NOT_FOUND, "缺少 appName")
        }

        val text = withContext(Dispatchers.IO) {
            OpenAppTool.execute(mapOf("appName" to appName))
        }

        return when {
            text.startsWith("成功启动") -> Outcome(
                JSONObject().apply {
                    put("appName", appName)
                    put("result", text)
                }
            )
            // 多个候选：协议里没有「要用户选」这个码，归到 APP_NOT_FOUND 并让他说清
            text.startsWith("找到") -> throw MplSafety.Denied(
                MplProtocol.Code.APP_NOT_FOUND,
                "有好几个应用都叫这个，让他说全名：$text"
            )
            text.startsWith("未找到") -> throw MplSafety.Denied(
                MplProtocol.Code.APP_NOT_FOUND,
                "手机里没有叫「$appName」的应用"
            )
            else -> throw MplSafety.Denied(
                MplProtocol.Code.APP_NOT_FOUND,
                "打开失败：$text"
            )
        }
    }

    // ---------------------------------------------------------------- click_text

    /**
     * 按文本点一下（0.9.35）。
     *
     * ## `changed` 三态是这一版的全部重点
     *
     * 客户端拿到 `false` 会按协议进重试阶梯（换个参数、换个方式再点一次），
     * 拿到 `null` 只能再观察。把"算不出来"报成 `false`，就是给「发送」按钮
     * 安排第二次点击 —— 重复发消息。所以宁可报 null。
     */
    private suspend fun clickText(ctx: Context, req: MplProtocol.Request): Outcome {
        val target = req.args["text"]?.toString()?.trim().orEmpty()
        if (target.isEmpty()) {
            throw MplSafety.Denied(MplProtocol.Code.TARGET_NOT_FOUND, "缺少 text 参数")
        }
        val index = (req.args["index"] as? Number)?.toInt() ?: 0

        if (NexusAccessibilityService.getInstance() == null) {
            throw MplSafety.permissionDenied("no_accessibility", "无障碍服务没开，我点不了")
        }

        val fgBefore = NexusAccessibilityService.currentForegroundPackage()

        // 系统页面（授权 / 安装 / 设置 / 锁屏）不替你点：这一步轮不到我。
        // 用 NEED_HUMAN 而不是 FORBIDDEN —— 前者是「等你自己来」，后者是「这事不许做」，
        // 客户端对两者的文案和后续完全不同。
        MplSafety.requiresHuman(ctx, fgBefore)?.let { why ->
            throw MplSafety.Denied(
                MplProtocol.Code.NEED_HUMAN,
                why,
                reason = "system_ui",
                stuckAt = why
            )
        }

        val fpBefore = fingerprint()

        val matches = withContext(Dispatchers.IO) {
            ToolSupport.findNodes { node ->
                val t = node.text?.toString().orEmpty()
                val d = node.contentDescription?.toString().orEmpty()
                t.contains(target, ignoreCase = true) || d.contains(target, ignoreCase = true)
            }
        }
        if (matches.isEmpty()) {
            throw MplSafety.Denied(
                MplProtocol.Code.TARGET_NOT_FOUND,
                "当前界面上没找到包含「$target」的控件"
            )
        }
        if (index < 0 || index >= matches.size) {
            throw MplSafety.Denied(
                MplProtocol.Code.TARGET_NOT_FOUND,
                "找到 ${matches.size} 个匹配，index=$index 越界（有效 0..${matches.size - 1}）"
            )
        }

        val found = matches[index]
        // 序号必须在**点击之前**取：点完再取，中间那几百毫秒里的事件会被当成"新事件"，
        // 于是 settle 立刻判定已经静默 —— 等于没等。
        val seq0 = NexusAccessibilityService.eventSeq()
        val ok = withContext(Dispatchers.IO) { ToolSupport.injectTap(found.centerX, found.centerY) }
        if (!ok) {
            // 一下都没点出去：可以安全重试，所以不是 UNKNOWN_RESULT
            throw MplSafety.permissionDenied(
                "inject_failed",
                "点击没能注入（Shizuku 与无障碍都不回话），屏幕上什么都没发生"
            )
        }

        val waited = MplSettle.waitForSettle(seq0)
        val fgAfter = NexusAccessibilityService.currentForegroundPackage()
        val fpAfter = fingerprint()
        val changed = MplSettle.judge(fgBefore, fgAfter, fpBefore, fpAfter)

        Log.i(
            TAG,
            "click_text「$target」#$index → (${found.centerX.toInt()},${found.centerY.toInt()}) " +
                "changed=${changed ?: "null"} waited=${waited}ms，命中 ${matches.size} 个"
        )

        return Outcome(
            JSONObject().apply {
                put("text", found.text.ifBlank { target })
                put("index", index)
                put("matched", matches.size)
                // 三态：JSONObject.put(key, null) 会把这个键**删掉**，必须显式写 NULL
                if (changed == null) put("changed", JSONObject.NULL) else put("changed", changed)
                put("waitedMs", waited)
            }
        )
    }

    /** 当前界面指纹。读不到返回空串 —— 表示"算不出来"，不是"没有界面" */
    private fun fingerprint(): String {
        val ui = runCatching {
            UiTreeParser.parse(NexusAccessibilityService.getInstance()?.getRootNode())
        }.getOrDefault("[]")
        return ScreenFingerprint.of(NexusAccessibilityService.currentForegroundPackage(), ui)
    }

    // ---------------------------------------------------------------- list_macros

    /**
     * 列出已保存的宏（0.9.36）。
     *
     * `coordinateSteps` 是给人看的风险提示：宏里有多少步是按坐标点的。
     * 这类步换分辨率、换主题就会点错，MPL 在确认弹窗里要提示用户。
     */
    private suspend fun listMacros(): Outcome {
        val macros = withContext(Dispatchers.IO) { MacroStore.listAll() }

        val arr = JSONArray()
        macros.forEach { m ->
            val coordinateSteps = m.steps.count {
                it.type == StepType.TAP ||
                    it.type == StepType.LONG_PRESS ||
                    it.type == StepType.SWIPE ||
                    it.type == StepType.MULTI_TOUCH
            }
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("name", m.name)
                    put("steps", m.steps.size)
                    put("coordinateSteps", coordinateSteps)
                }
            )
        }

        return Outcome(
            JSONObject().apply {
                // 协议 §5.6 的样例是裸数组，但信封 data 只能是对象，这里包一层。
                // 属「新增响应字段」，留 v1。
                put("macros", arr)
                put("count", arr.length())
            }
        )
    }

    // ---------------------------------------------------------------- input_text

    /**
     * 往输入框写字（0.9.36）。
     *
     * 语义与 [InputTextTool] 一致：**替换**而不是追加。
     *
     * ## 三道闸，缺一不可
     *
     * 1. 系统页面（授权/安装/设置/锁屏）→ `NEED_HUMAN`：这一步轮不到我；
     * 2. 敏感界面（银行/支付/密码管理器）→ `NEED_HUMAN`：读屏都打码了，更不能往里写；
     * 3. **节点级密码框** → `NEED_HUMAN`：普通 App 里的支付/登录密码框，包名和应用名都不敏感，
     *    只靠 `SafetyPolicy.isSensitiveUi` 会一路放行。这是"读"与"写"方向相反造成的漏洞。
     *
     * ## 为什么失败报 UNKNOWN_RESULT 而不是 TARGET_NOT_FOUND
     *
     * `InputTextTool` 三级兜底都失败时，分不清是"没找到框"还是"写进去了但校验不过"。
     * 后者报成可重试的错误，会被再写一遍 —— 和点两次「发送」同一类事故。
     */
    private suspend fun inputText(ctx: Context, req: MplProtocol.Request): Outcome {
        val text = req.args["text"]?.toString().orEmpty()
        if (text.isEmpty()) {
            throw MplSafety.Denied(MplProtocol.Code.TARGET_NOT_FOUND, "缺少 text 参数")
        }
        val target = req.args["target"]?.toString()?.trim().orEmpty()
        val index = (req.args["index"] as? Number)?.toInt() ?: 0

        if (NexusAccessibilityService.getInstance() == null) {
            throw MplSafety.permissionDenied("no_accessibility", "无障碍服务没开，我写不了字")
        }

        val fg = NexusAccessibilityService.currentForegroundPackage()

        MplSafety.requiresHuman(ctx, fg)?.let { why ->
            throw MplSafety.Denied(
                MplProtocol.Code.NEED_HUMAN,
                why,
                reason = "system_ui",
                stuckAt = why
            )
        }

        if (MplSafety.shouldRedact(ctx, fg)) {
            val why = "当前是敏感界面，输入得你自己来"
            throw MplSafety.Denied(
                MplProtocol.Code.NEED_HUMAN,
                why,
                reason = "sensitive_ui",
                stuckAt = why
            )
        }

        // 节点级兜底（见 KDoc 第 3 条）
        val editables = scanEditables(target)
        if (editables.isEmpty()) {
            throw MplSafety.Denied(
                MplProtocol.Code.TARGET_NOT_FOUND,
                if (target.isEmpty()) "当前界面没有可输入的框"
                else "没有找到「$target」对应的输入框"
            )
        }
        if (index < 0 || index >= editables.size) {
            throw MplSafety.Denied(
                MplProtocol.Code.TARGET_NOT_FOUND,
                "找到 ${editables.size} 个输入框，index=$index 越界（有效 0..${editables.size - 1}）"
            )
        }
        if (editables[index].isPassword) {
            val why = "这是密码输入框，我不代你输"
            throw MplSafety.Denied(
                MplProtocol.Code.NEED_HUMAN,
                why,
                reason = "password_field",
                stuckAt = why
            )
        }

        val fpBefore = fingerprint()

        val r = withContext(Dispatchers.IO) {
            InputTextTool.execute(
                mapOf("text" to text, "target" to target, "index" to index)
            )
        }

        if (!r.startsWith("已输入")) {
            Log.w(TAG, "input_text 未确认成功：$r")
            // r 里可能带明文，**不进响应**
            throw MplSafety.Denied(
                MplProtocol.Code.UNKNOWN_RESULT,
                "输入没能确认成功，结果不确定（不要用同一个 id 重试）"
            )
        }

        val fpAfter = fingerprint()
        val changed = MplSettle.judge(
            fg,
            NexusAccessibilityService.currentForegroundPackage(),
            fpBefore,
            fpAfter
        )

        Log.i(TAG, "input_text「${editables[index].label}」+#$index len=${text.length} ${methodOf(r)}")

        return Outcome(
            JSONObject().apply {
                put("target", editables[index].label)
                put("index", index)
                put("matched", editables.size)
                // 长度而不是内容：输入的东西不回给外部
                put("length", text.length)
                put("method", methodOf(r))
                if (changed == null) put("changed", JSONObject.NULL) else put("changed", changed)
            }
        )
    }

    /** 可编辑节点的最小信息（只留属性，不留节点引用，遍历完统一回收） */
    private data class EditableInfo(val isPassword: Boolean, val label: String)

    /**
     * 按 [target] 扫出当前界面的可编辑节点，顺序与 [InputTextTool] 内部一致：
     * 深度优先，遇到 `isEditable` 就收下且不再深入子树。
     */
    private fun scanEditables(target: String): List<EditableInfo> {
        val root = NexusAccessibilityService.getInstance()?.getRootNode() ?: return emptyList()
        val out = mutableListOf<EditableInfo>()

        fun walk(n: AccessibilityNodeInfo) {
            try {
                if (n.isEditable) {
                    if (target.isEmpty() || matchesEditable(n, target)) {
                        val hint = n.hintText?.toString().orEmpty()
                        val txt = n.text?.toString().orEmpty()
                        val id = n.viewIdResourceName.orEmpty()
                        out.add(EditableInfo(n.isPassword, hint.ifBlank { txt.ifBlank { id } }))
                    }
                    return
                }
                for (i in 0 until n.childCount) {
                    val c = try {
                        n.getChild(i)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    try {
                        walk(c)
                    } finally {
                        runCatching { c.recycle() }
                    }
                }
            } catch (_: Throwable) {
                // 单个节点异常不影响整棵树
            }
        }

        try {
            walk(root)
        } finally {
            runCatching { root.recycle() }
        }
        return out
    }

    /** 与 [InputTextTool] 的 `matches` 同口径：提示文字 / 文本 / 描述 / 资源 ID */
    private fun matchesEditable(n: AccessibilityNodeInfo, target: String): Boolean {
        val hint = n.hintText?.toString().orEmpty()
        val t = n.text?.toString().orEmpty()
        val d = n.contentDescription?.toString().orEmpty()
        val id = n.viewIdResourceName.orEmpty()
        return hint.contains(target, ignoreCase = true) ||
            t.contains(target, ignoreCase = true) ||
            d.contains(target, ignoreCase = true) ||
            id.contains(target, ignoreCase = true)
    }

    /** 从工具返回的中文结果里提取写入方式，供客户端做统计 */
    private fun methodOf(result: String): String = when {
        result.contains("无障碍直写") -> "accessibility_set_text"
        result.contains("剪贴板") -> "clipboard_paste"
        result.contains("键注入") -> "shell_input"
        else -> "unknown"
    }

    // ---------------------------------------------------------------- run_macro

    /**
     * 跑一个已保存的宏（0.9.37）。
     *
     * ## 强制 `stopOnFail = true`
     *
     * 协议 §5.5 写死的：MPL 来源的宏**一律遇错即停**，并在 `warnings` 回
     * `forced_stop_on_fail`。理由不是保守，而是责任 —— 游戏脚本「错一步继续打」
     * 的代价是一局游戏，日程/表单类宏「错一步继续点」的代价是点进别的按钮。
     *
     * ## 进度走 18081，不走响应
     *
     * 60 秒的宏不可能等 HTTP 回来才知道进展。每步发一条 `action_progress`，
     * 终态仍以 HTTP 响应为准 —— 事件是"过程"，响应是"结论"，两者不能互相替代。
     *
     * ## 失败时 `error.step`
     *
     * 用 [MacroPlayer.PlayResult.stoppedAtStep]，不用 `success + 1` 去猜：
     * 用户中途按停也满足 `success + 1`，但那一步并没有失败。
     */
    private suspend fun runMacro(ctx: Context, req: MplProtocol.Request): Outcome {
        val macroId = req.args["macroId"]?.toString()?.trim().orEmpty()
        if (macroId.isEmpty()) {
            throw MplSafety.Denied(MplProtocol.Code.TARGET_NOT_FOUND, "缺少 macroId（先用 list_macros 取）")
        }

        val macro = withContext(Dispatchers.IO) { MacroStore.load(macroId) }
            ?: throw MplSafety.Denied(
                MplProtocol.Code.TARGET_NOT_FOUND,
                "没有 id 为「$macroId」的宏（先用 list_macros 看当前有哪些）"
            )
        if (macro.steps.isEmpty()) {
            throw MplSafety.Denied(
                MplProtocol.Code.TARGET_NOT_FOUND,
                "宏「${macro.name}」里一步都没有"
            )
        }

        val fg = NexusAccessibilityService.currentForegroundPackage()
        MplSafety.requiresHuman(ctx, fg)?.let { why ->
            throw MplSafety.Denied(
                MplProtocol.Code.NEED_HUMAN, why, reason = "system_ui", stuckAt = why
            )
        }

        val total = macro.steps.size

        // 宏里有按坐标点的步：换分辨率/主题就点错，必须在响应里明确提示
        val coordinateSteps = macro.steps.count {
            it.type == StepType.TAP || it.type == StepType.LONG_PRESS ||
                it.type == StepType.SWIPE || it.type == StepType.MULTI_TOUCH
        }
        val warnings = buildList {
            add("forced_stop_on_fail")
            // 与协议 §6 的 warnings 取值表逐字一致：多一个字就是新取值，
            // 客户端按字符串比对会漏掉
            if (coordinateSteps > 0) add("contains_coordinate_steps")
        }

        MacroPlayer.onStep = { index, tot, step, ok ->
            // 事件队列上限 50 条，长宏的早期进度会被挤掉 —— 这是有意的：
            // 进度事件的价值在「最近走到哪」，不在「完整流水」
            MplEvents.emit(
                ctx = ctx,
                id = "${req.id}#$index",
                type = "action_progress",
                action = "run_macro",
                summary = stepSummary(index, tot, step, ok),
                ok = ok,
                code = if (ok) null else MplProtocol.Code.STOPPED_AT_STEP,
                step = index,
                total = tot
            )
        }

        val result = try {
            MacroPlayer.play(macro, stopOnFail = true)
        } finally {
            // 全局单值回调：不置空，下一次任何人的回放都会往这个已结束的请求里发进度
            MacroPlayer.onStep = null
        }

        Log.i(TAG, "run_macro「${macro.name}」${result.summary()}")

        // 用户按停 → CANCELLED；某步失败 → STOPPED_AT_STEP 带步号。
        // 两者都不能重试，但客户端给的文案不一样（一个说"停了"，一个说"这步不行"）
        if (result.aborted) {
            val cancelled = result.abortedReason?.contains("停止") == true
            throw MplSafety.Denied(
                code = if (cancelled) MplProtocol.Code.CANCELLED else MplProtocol.Code.STOPPED_AT_STEP,
                message = result.summary(),
                step = result.stoppedAtStep
            )
        }
        if (result.failed > 0) {
            // 理论上 stopOnFail=true 时不会走到这（失败就 abort），留着兜底：
            // 万一以后放过 stopOnFail=false，也不能报成功
            throw MplSafety.Denied(
                MplProtocol.Code.STOPPED_AT_STEP, result.summary(), step = result.stoppedAtStep
            )
        }

        return Outcome(
            JSONObject().apply {
                put("macroId", macro.id)
                put("name", macro.name)
                put("total", result.total)
                put("success", result.success)
                put("failed", result.failed)
                put("coordinateSteps", coordinateSteps)
                put("elapsedMs", result.elapsedMs)
            },
            warnings
        )
    }

    /** 进度事件里给人看的一句话。**不含坐标**（坐标对排查有用，对外没意义且泄露屏幕尺寸） */
    private fun stepSummary(index: Int, total: Int, step: MacroStep, ok: Boolean): String {
        val what = when (step.type) {
            StepType.TAP -> "点击"
            StepType.LONG_PRESS -> "长按"
            StepType.SWIPE -> "滑动"
            StepType.MULTI_TOUCH -> "多指操作"
            StepType.WAIT -> "等待"
            StepType.SCREENSHOT -> "截图"
            StepType.CONDITION -> "条件判断"
            StepType.CLICK_TEXT -> "点击「${step.params["text"] ?: "?"}」"
            StepType.OPEN_APP -> "打开「${step.params["pkg"] ?: "?"}」"
        }
        return "第 $index/$total 步：$what" + if (ok) "" else "，没成功"
    }

    // ---------------------------------------------------------------- cancel

    /**
     * 让正在跑的东西停下来。
     *
     * 幂等：本来就没在忙时回 `interrupted:false`，**不报错** ——
     * 对方可能因为超时补发一次 cancel，那时确实没东西可停，那不是故障。
     */
    private fun cancel(): Outcome {
        val engine = runCatching { CopilotEngine.interrupt() }.getOrDefault(false)
        val macro = runCatching {
            if (MacroPlayer.isPlaying) {
                MacroPlayer.stop()
                true
            } else {
                false
            }
        }.getOrDefault(false)
        Log.i(TAG, "cancel：engine=$engine macro=$macro")
        return Outcome(
            JSONObject().apply {
                put("engine", engine)
                put("macro", macro)
                put("interrupted", engine || macro)
            }
        )
    }
}
