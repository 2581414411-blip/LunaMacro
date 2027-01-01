package com.nexus.agent.ui

// 设置页（0.7.11 从 MainActivity 拆出）：LLM/ASR 配置、权限状态、模型下载与导入、更新检查。
// 只做展示与回调编排，业务逻辑仍在各自 util/manager 里。

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.core.content.FileProvider
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.nexus.agent.accessibility.NexusAccessibilityService
import com.nexus.agent.agent.AgentRunner
import com.nexus.agent.agent.ApiDiagnostics
import com.nexus.agent.agent.LlmClient
import com.nexus.agent.agent.LlmClientFactory
import com.nexus.agent.audit.AuditLogger
import com.nexus.agent.input.ShizukuManager
import com.nexus.agent.overlay.RunningIndicator
import com.nexus.agent.safety.SafetyPolicy
import com.nexus.agent.server.LocalAgentServer
import com.nexus.agent.system.AutomationPolicy
import com.nexus.agent.system.CrashHandler
import com.nexus.agent.system.LogExporter
import com.nexus.agent.system.RomProfile
import com.nexus.agent.system.StabilityHelper
import com.nexus.agent.ui.components.LunaOutlinedButton
import com.nexus.agent.ui.components.LunaTextButton
import com.nexus.agent.ui.components.CrossStarDecoration
import com.nexus.agent.ui.components.GeometricBackground
import com.nexus.agent.ui.components.GeometricTitle
import com.nexus.agent.ui.components.LunaButton
import com.nexus.agent.ui.components.LunaCard
import com.nexus.agent.ui.components.LunaNavigationBar
import com.nexus.agent.ui.theme.LunaErrBg
import com.nexus.agent.ui.theme.LunaErrFg
import com.nexus.agent.ui.theme.LunaOkBg
import com.nexus.agent.ui.theme.LunaOkFg
import com.nexus.agent.ui.theme.LunaOnBackground
import com.nexus.agent.ui.theme.LunaOnSurfaceVariant
import com.nexus.agent.ui.theme.LunaWarnFg
import com.nexus.agent.ui.theme.LunaPrimary
import com.nexus.agent.ui.theme.LunaOutline
import com.nexus.agent.ui.theme.LunaSurface
import com.nexus.agent.ui.theme.LunaSurfaceAlt
import com.nexus.agent.ui.theme.NexusAgentTheme
import com.nexus.agent.util.AnnouncementChecker
import com.nexus.agent.util.AppUpdater
import com.nexus.agent.copilot.CopilotConfig
import com.nexus.agent.copilot.CopilotEngine
import com.nexus.agent.copilot.CopilotVoiceInput
import com.nexus.agent.overlay.CopilotIslandOverlay
import com.nexus.agent.speech.PinyinConverter
import com.nexus.agent.speech.VoiceAssistant
import com.nexus.agent.speech.WakeWordConfig
import com.nexus.agent.util.UpdateChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import rikka.shizuku.Shizuku

@Composable
internal fun SettingsTab(
    onPermissionStatus: () -> String,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenBatteryOptimization: () -> Unit,
    onOpenAutoStart: () -> Unit,
    onOpenBackgroundPower: () -> Unit,
    onSaveLlm: (provider: String, apiKey: String, baseUrl: String, model: String) -> Unit,
    onLoadLlm: () -> LlmConfigData,
    onTestLlm: (
        scope: kotlinx.coroutines.CoroutineScope,
        onResult: (ApiDiagnostics.Report) -> Unit
    ) -> Unit,
    onCheckUpdate: () -> Unit,
    onOpenTaskArchive: () -> Unit,
    /** 实验版更新（非空 → 「检查更新」下方显示红字，点它直接进更新流程） */
    experimentalUpdate: UpdateChecker.UpdateInfo? = null,
    onInstallUpdate: (UpdateChecker.UpdateInfo) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showLlmDialog by remember { mutableStateOf(false) }
    var permissionText by remember { mutableStateOf("") }
    var safetyEnabled by remember { mutableStateOf(SafetyPolicy.isEnabled(context)) }
    var showSafetyConfirm by remember { mutableStateOf(false) }
    var showAsrDialog by remember { mutableStateOf(false) }
    var asrKeyConfigured by remember { mutableStateOf(LlmClientFactory.getAsrApiKey(context).isNotBlank()) }

    // 助手名字（0.7.11）：显示名 + 提示词里的自称，改了立即生效，不用重启
    var assistantName by remember { mutableStateOf(CopilotConfig.assistantName(context)) }
    var nameError by remember { mutableStateOf("") }

    // 她怎么称呼你（1.0.4）：空 = 不注入称呼，只叫「你」
    var userAddress by remember { mutableStateOf(CopilotConfig.userAddress(context)) }
    var addressError by remember { mutableStateOf("") }

    // 灵动岛（0.7.11 从副驾驶页挪过来：那个页面已改成聊天流）
    var islandEnabled by remember { mutableStateOf(CopilotConfig.isIslandEnabled(context)) }

    LaunchedEffect(Unit) { permissionText = onPermissionStatus() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
    ) {
        // 助手身份
        Text("助手身份", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            "给她起个名字，陪玩弹幕里它就用这个名字自称；下面还能设她怎么称呼你",
            style = MaterialTheme.typography.bodySmall,
            color = LunaOnSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = assistantName,
            onValueChange = { raw ->
                // 只挡换行，长度在下面统一校验（超长直接拒绝，不悄悄截断）
                val clean = raw.replace("\n", "").replace("\r", "")
                assistantName = clean
                nameError = if (clean.trim().isEmpty()) {
                    "" // 空 = 恢复默认，不算错误
                } else if (!CopilotConfig.setAssistantName(context, clean)) {
                    "名字最长 12 个字"
                } else {
                    ""
                }
            },
            label = { Text("助手名称", fontSize = 12.sp) },
            placeholder = { Text(CopilotConfig.DEFAULT_ASSISTANT_NAME, fontSize = 13.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (nameError.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(nameError, style = MaterialTheme.typography.bodySmall, color = LunaErrFg)
        } else {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "留空 = 恢复默认「${CopilotConfig.DEFAULT_ASSISTANT_NAME}」",
                style = MaterialTheme.typography.bodySmall,
                color = LunaOnSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        OutlinedTextField(
            value = userAddress,
            onValueChange = { raw ->
                val clean = raw.replace("\n", "").replace("\r", "")
                userAddress = clean
                addressError = if (clean.trim().isEmpty()) {
                    "" // 空 = 清掉称呼，不算错误
                } else if (!CopilotConfig.setUserAddress(context, clean)) {
                    "称呼最长 12 个字"
                } else {
                    ""
                }
            },
            label = { Text("她怎么称呼你", fontSize = 12.sp) },
            placeholder = { Text("留空 = 只叫你「你」", fontSize = 13.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (addressError.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(addressError, style = MaterialTheme.typography.bodySmall, color = LunaErrFg)
        } else {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "她说话和陪玩时会这么叫你（比如「阿明」「老板」），留空就正常叫你「你」",
                style = MaterialTheme.typography.bodySmall,
                color = LunaOnSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 灵动岛：开着才有顶部胶囊（0.7.11 支持拖动 + 左右吸附）
        SettingSwitchRow(
            title = "灵动岛",
            desc = "屏幕顶部的黑色胶囊，可以拖动、会自动贴边",
            checked = islandEnabled,
            onCheckedChange = { on ->
                islandEnabled = on
                CopilotConfig.setIslandEnabled(context, on)
                if (on) {
                    if (!CopilotIslandOverlay.show(context)) {
                        islandEnabled = false
                        CopilotConfig.setIslandEnabled(context, false)
                        Toast.makeText(
                            context,
                            "需要悬浮窗权限：设置 → 应用 → 宏月 → 悬浮窗",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    CopilotIslandOverlay.hide()
                }
            }
        )

        Spacer(modifier = Modifier.height(12.dp))

        // 0.9.0 批次三：自动化工具总开关。
        // 1.0.3 起停注入：点击/滑动/输入/开应用一律不再提供，开关恒定关（由
        // CopilotConfig.isAutomationEnabled 默认 false + 冷启动迁移保证），
        // 设置页只留一句说明 —— 想恢复时把开关补回来即可（闸还在）。
        Text(
            "本版本已停用「操作手机」：不点击、不滑动、不输入，AI 只能用文字教你怎么点。" +
                "保留的能力只有无障碍看屏、说话和游戏陪玩。",
            style = MaterialTheme.typography.bodySmall,
            color = LunaOnSurfaceVariant,
            lineHeight = 17.sp
        )

        // 定制 ROM 专属保活引导（0.9.0 批次三）
        var showMimuTips by remember { mutableStateOf(false) }
        if (RomProfile.isMimu()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "检测到 ${RomProfile.label()}：这类系统会掐后台，建议把自启动、锁后台、" +
                    "电池无限制都打开，否则读屏会时好时坏。",
                style = MaterialTheme.typography.bodySmall,
                color = LunaOnSurfaceVariant,
                lineHeight = 17.sp
            )
            Spacer(modifier = Modifier.height(6.dp))
            LunaOutlinedButton(onClick = { showMimuTips = true }) { Text("查看保活设置步骤") }
            if (showMimuTips) {
                AlertDialog(
                    onDismissRequest = { showMimuTips = false },
                    title = { Text("${RomProfile.label()}保活三步") },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            Text("① 应用信息 → 自启动：打开", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "② 最近任务卡片下拉 → 锁定（别被一键清理掉）",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                "③ 电池 → 后台耗电管理 → 允许后台高耗电 / 无限制",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                "三步都做完，无障碍才不会被系统掐掉 —— 游戏陪玩要一直用到它。",
                                style = MaterialTheme.typography.bodySmall,
                                color = LunaOnSurfaceVariant,
                                lineHeight = 18.sp
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showMimuTips = false }) { Text("知道了") }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        Text(
            "隐私熔断：前台是银行 / 支付 / 证券 / 密码类应用时自动停止截屏，离开后恢复；" +
                "陪玩/看图时截图会发给你配置的云端模型分析，除此之外不上传、不保存。",
            style = MaterialTheme.typography.bodySmall,
            color = LunaOnSurfaceVariant,
            lineHeight = 17.sp
        )

        Spacer(modifier = Modifier.height(20.dp))

        // LLM 配置
        Text("LLM 配置", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))

        // 0.9.1：按钮从「测试 LLM」改成「测试连通性 & 查余额」。
        // 老按钮只发一句「回复两个字：你好」，失败时把异常 message 直接糊到界面上，
        // 用户看到「HTTP 402」也不知道该去充值还是该换 Key。现在一次点完就能分别拿到
        // 连通性结论 + 余额数字 + 精确错误码。
        var llmTesting by remember { mutableStateOf(false) }
        var llmReport by remember { mutableStateOf<ApiDiagnostics.Report?>(null) }
        // 界面上显示的必须是「真正会发出去」的那组值，不是输入框里残留的内容
        var routingTick by remember { mutableStateOf(0) }
        val routing = remember(routingTick, llmReport) { LlmClientFactory.routing(context) }

        Row(verticalAlignment = Alignment.CenterVertically) {
            LunaOutlinedButton(enabled = !llmTesting, onClick = { showLlmDialog = true }) {
                Text("配置 LLM")
            }
            Spacer(modifier = Modifier.width(12.dp))
            LunaButton(
                enabled = !llmTesting,
                onClick = {
                    // 防重复点击：一次诊断最多 25 秒，期间按钮必须点不动
                    if (llmTesting) return@LunaButton
                    llmTesting = true
                    llmReport = null
                    onTestLlm(scope) { report ->
                        llmReport = report
                        llmTesting = false
                        routingTick++
                    }
                }
            ) { Text(if (llmTesting) "诊断中…" else "测试连通性 & 查余额") }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            "当前路由：${routing.provider} · ${routing.model}" +
                if (routing.hasKey) " · Key 尾号 ${routing.keyTail}" else " · 未填 Key",
            style = MaterialTheme.typography.labelSmall,
            color = LunaOnSurfaceVariant,
            lineHeight = 16.sp
        )
        Text(
            routing.baseUrl,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = LunaOnSurfaceVariant
        )
        if (llmTesting) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "正在探测接口，最多等 25 秒…",
                style = MaterialTheme.typography.labelSmall,
                color = LunaOnSurfaceVariant
            )
        }

        llmReport?.let { report ->
            AlertDialog(
                onDismissRequest = { llmReport = null },
                title = {
                    Text(if (report.ok) "连接正常" else "诊断结果")
                },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            report.toDisplayText(),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            // 失败用红字：用户扫一眼就知道「这条要看」
                            color = if (report.ok) LunaOnBackground else LunaErrFg,
                            lineHeight = 19.sp
                        )
                        if (!report.ok) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                "修好之后点「测试连通性 & 查余额」再验一次；" +
                                    "还不行就把上面这段原文发我。",
                                style = MaterialTheme.typography.labelSmall,
                                color = LunaOnSurfaceVariant,
                                lineHeight = 16.sp
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { llmReport = null }) { Text("知道了") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        llmReport = null
                        showLlmDialog = true
                    }) { Text("去配置") }
                }
            )
        }

        // 跨端接入（0.9.0 批次四）：给手表 / 鸿蒙 NEXT / PC 用的本地 HTTP 接口。
        // 默认关；打开时自动生成 12 位 Token，界面上看得到、能复制、能重置。
        Text("跨端接入", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            "在同一 WiFi 下给手表、鸿蒙 NEXT、PC 用一个极小的 HTTP 接口。" +
                "只有两个接口：POST /api/chat 说话，GET /api/status 看状态。",
            style = MaterialTheme.typography.bodySmall,
            color = LunaOnSurfaceVariant,
            lineHeight = 17.sp
        )
        Spacer(modifier = Modifier.height(10.dp))
        var crossEnabled by remember { mutableStateOf(LocalAgentServer.isEnabled(context)) }
        var crossToken by remember { mutableStateOf(LocalAgentServer.token(context)) }
        var crossResult by remember { mutableStateOf("") }
        SettingSwitchRow(
            title = "允许外部设备连接",
            desc = "打开后开始监听局域网端口，用 Token 才能调；关掉立即停止监听。",
            checked = crossEnabled,
            onCheckedChange = { on ->
                val ok = LocalAgentServer.setEnabled(context, on)
                crossEnabled = LocalAgentServer.isEnabled(context)
                crossToken = LocalAgentServer.token(context)
                crossResult = when {
                    !on -> "已停止监听"
                    ok -> "监听中：http://${LocalAgentServer.localIp()}:${LocalAgentServer.port(context)}"
                    else -> "端口 ${LocalAgentServer.port(context)} 被占用，换个端口再试"
                }
            }
        )
        if (crossEnabled) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "地址：http://${LocalAgentServer.localIp()}:${LocalAgentServer.port(context)}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                "Token：$crossToken",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row {
                LunaTextButton(onClick = {
                    val cm = context.getSystemService(
                        android.content.Context.CLIPBOARD_SERVICE
                    ) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(
                        android.content.ClipData.newPlainText("宏月 Token", crossToken)
                    )
                    Toast.makeText(context, "Token 已复制", Toast.LENGTH_SHORT).show()
                }) { Text("复制 Token") }
                LunaTextButton(onClick = {
                    crossToken = LocalAgentServer.regenerateToken(context)
                    Toast.makeText(context, "已换新 Token，旧设备需重新填", Toast.LENGTH_LONG).show()
                }) { Text("重置 Token") }
            }
            Text(
                "调用示例：curl -H \"X-Auth-Token: $crossToken\" " +
                    "-d '{\"message\":\"在吗\"}' " +
                    "http://${LocalAgentServer.localIp()}:${LocalAgentServer.port(context)}/api/chat",
                style = MaterialTheme.typography.labelSmall,
                color = LunaOnSurfaceVariant,
                lineHeight = 16.sp
            )
        }
        if (crossResult.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                crossResult,
                style = MaterialTheme.typography.labelSmall,
                color = LunaOnSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // 语音识别（ASR）配置：保留（0.9.38 一度隐藏，按要求恢复）
        Text("语音识别（ASR）", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            LunaOutlinedButton(onClick = { showAsrDialog = true }) { Text("配置 ASR Key") }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                if (asrKeyConfigured) "✅ 已配置" else "⚠️ 未配置（回退 qwen Key）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // 权限管理
        Text("权限管理", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Text(permissionText, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        Spacer(modifier = Modifier.height(8.dp))
        Row {
            LunaTextButton(onClick = { onOpenOverlaySettings(); permissionText = onPermissionStatus() }) { Text("悬浮窗") }
            LunaTextButton(onClick = { onOpenAccessibilitySettings(); permissionText = onPermissionStatus() }) { Text("无障碍") }
        }
        Row {
            LunaTextButton(onClick = { onOpenBatteryOptimization(); permissionText = onPermissionStatus() }) { Text("电池优化") }
            LunaTextButton(onClick = onOpenAutoStart) { Text("自启动") }
            LunaTextButton(onClick = onOpenBackgroundPower) { Text("后台耗电") }
        }

        Spacer(modifier = Modifier.height(24.dp))

        // 安全策略
        Text("安全策略", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = safetyEnabled,
                onCheckedChange = { checked ->
                    if (checked) {
                        safetyEnabled = true
                        SafetyPolicy.setEnabled(context, true)
                    } else {
                        showSafetyConfirm = true
                    }
                }
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                if (safetyEnabled) "危险操作拦截已开启" else "危险操作拦截已关闭",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // 记忆管理（1.0.4）：看/删长期记忆
        MemorySection(context)

        Spacer(modifier = Modifier.height(24.dp))

        // 自我学习（0.9.11）与外挂记忆（0.9.13）—— 0.9.38 起整块移除。
        // 方向改为「离线用 AVD 沙盒采数据、训练专用指令集」，运行时不再从用户操作里学，
        // 也不再拿轨迹池攒记忆资产。界面入口与后台排程一起停（见 UiFeatureFlags
        // 的 SELF_LEARNING / OFFLINE_MEMORY），历史数据不删、不迁移。

        // 情感（0.9.15）：PAD 双速 / 情感调制召回 / 会话日记，三个独立开关
        // 0.9.38 起隐藏：三者都靠 PersonaEngine.recordTurn 推进，对话板块关着时开了不动
        // （读数恒「—」）。配置值照旧生效，代码见 UiFeatureFlags.EMOTION_SECTION。
        if (UiFeatureFlags.EMOTION_SECTION) {
            EmotionSection(context)

            Spacer(modifier = Modifier.height(24.dp))
        }

        // MPL 桥（0.9.31）：只绑 127.0.0.1:18080，给同机的 MPL 用「手」
        MplSection(context)

        Spacer(modifier = Modifier.height(24.dp))

        // 游戏陪玩（1.0.3）：手机自闭环（无障碍截屏 → 云端多模态 → 气泡 + 外放）
        CompanionSection(context)

        Spacer(modifier = Modifier.height(24.dp))

        // 直播助手（1.0.2-video）：手机是接收端，PC 上的 lunamac 说，这里飘气泡 + 外放
        LiveSection(context)

        Spacer(modifier = Modifier.height(24.dp))

        // 预设导入导出（0.9.24）：换手机 / 重装 / 键盘高度调好后带走
        PresetSection(context)

        Spacer(modifier = Modifier.height(24.dp))

        Spacer(modifier = Modifier.height(24.dp))

        // 日志导出
        Text("日志", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Row {
            LunaButton(onClick = { LogExporter.export(context) }) {
                Text("一键导出日志")
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row {
            LunaOutlinedButton(onClick = {
                val zip = AuditLogger.exportAll()
                if (zip != null) {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zip)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, "导出审计日志"))
                } else {
                    Toast.makeText(context, "暂无审计日志", Toast.LENGTH_SHORT).show()
                }
            }) { Text("导出所有审计日志") }
        }

        // 崩溃日志：全局 CrashHandler 落盘，闪退后靠这个拿现场
        var crashCount by remember { mutableStateOf(CrashHandler.count(context)) }
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            LunaOutlinedButton(onClick = {
                val ok = CrashHandler.share(context)
                if (!ok) Toast.makeText(context, "暂无崩溃记录", Toast.LENGTH_SHORT).show()
            }) { Text("导出崩溃日志（$crashCount）") }
            Spacer(modifier = Modifier.width(12.dp))
            LunaTextButton(onClick = {
                val n = CrashHandler.clear(context)
                crashCount = 0
                Toast.makeText(
                    context,
                    if (n > 0) "已清空 $n 份崩溃记录" else "暂无崩溃记录",
                    Toast.LENGTH_SHORT
                ).show()
            }) { Text("清空") }
        }
        Text(
            if (crashCount > 0) "上次崩溃现场已保存，反馈闪退时请点上面按钮导出" else "暂无崩溃记录",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(24.dp))

        // 关于
        Text("关于", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        val versionName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.3.1"
        } catch (e: Throwable) { "0.3.1" }
        Text("宏月 v$versionName\n系统级 AI 助手 · 本地离线", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            LunaOutlinedButton(onClick = onCheckUpdate) {
                Text("检查更新")
            }
        }

        // 实验版：以前这里只是一行不可点的「● 实验版 vX」，用户看到却装不了。
        // 现在整行就是按钮，点一下直接走下载安装。
        experimentalUpdate?.let { exp ->
            Spacer(modifier = Modifier.height(6.dp))
            LunaTextButton(onClick = { onInstallUpdate(exp) }) {
                Text(
                    "● 实验版 v${exp.version} · 点这里安装",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color(0xFFE53935)
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        LunaOutlinedButton(onClick = onOpenTaskArchive) {
            Text("任务记录与审计")
        }
    }

    if (showLlmDialog) {
        LlmConfigDialog(
            initial = onLoadLlm(),
            onDismiss = { showLlmDialog = false },
            onSave = { provider, apiKey, baseUrl, model ->
                onSaveLlm(provider, apiKey, baseUrl, model)
                showLlmDialog = false
            }
        )
    }

    if (showAsrDialog) {
        AsrConfigDialog(
            context = context,
            onDismiss = { showAsrDialog = false },
            onSave = { apiKey, model ->
                if (apiKey.isNotEmpty()) LlmClientFactory.saveAsrApiKey(context, apiKey)
                if (model.isNotEmpty()) LlmClientFactory.saveAsrModel(context, model)
                asrKeyConfigured = LlmClientFactory.getAsrApiKey(context).isNotBlank()
                showAsrDialog = false
            }
        )
    }

    if (showSafetyConfirm) {
        AlertDialog(
            onDismissRequest = { showSafetyConfirm = false },
            title = { Text("关闭安全策略？") },
            text = {
                Text("关闭后，危险操作（卸载/删除/格式化/转账/打开银行、支付、证券类应用等）将不再拦截。\n仅建议高级用户关闭。")
            },
            confirmButton = {
                LunaTextButton(onClick = {
                    safetyEnabled = false
                    SafetyPolicy.setEnabled(context, false)
                    showSafetyConfirm = false
                }) { Text("确认关闭") }
            },
            dismissButton = {
                LunaTextButton(onClick = { showSafetyConfirm = false }) { Text("取消") }
            }
        )
    }
}

/**
 * 版本比较：remote 是否比 current 新。
 *
 * **只做转调**，实现留在 [UpdateChecker.isNewer]。
 *
 * 以前这里和 UpdateChecker 各写了一份：修了这份、漏了那份，
 * 结果「0.8.0-alpha2 比 0.8.0-alpha1 新」在一条链路上成立、在另一条上不成立，
 * 表现为装了 alpha1 死活收不到 alpha2。单实现后这种分叉不可能再发生。
 */
internal fun isNewerVersion(remote: String, current: String): Boolean =
    UpdateChecker.isNewer(remote, current)

@Composable
fun LlmConfigDialog(
    initial: LlmConfigData,
    onDismiss: () -> Unit,
    onSave: (provider: String, apiKey: String, baseUrl: String, model: String) -> Unit
) {
    var provider by remember { mutableStateOf(initial.provider) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var model by remember { mutableStateOf(initial.model) }
    var providerMenu by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val providers = listOf("deepseek", "openai", "qwen", "qwen-vl", "ollama")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置 LLM") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LunaOutlinedButton(onClick = { providerMenu = true }) {
                    Text("Provider: $provider")
                }
                DropdownMenu(
                    expanded = providerMenu,
                    onDismissRequest = { providerMenu = false }
                ) {
                    providers.forEach { p ->
                        DropdownMenuItem(
                            text = { Text(p) },
                            onClick = {
                                provider = p
                                // 切换 provider：baseUrl/model 用纯默认值（忽略历史保存的
                                // 可能被污染的旧值），apiKey 回填该 provider 已保存的 key
                                apiKey = LlmClientFactory.getConfig(context, p).first
                                baseUrl = LlmClientFactory.getDefaultBaseUrl(p)
                                model = LlmClientFactory.getDefaultModel(p)
                                providerMenu = false
                            }
                        )
                    }
                }
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { v -> baseUrl = v },
                    label = { Text("Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                // 本地 AI 服务的填写指引（0.7.12）：HTTP 已被 network_security_config 放行，
                // 但地址/端口/API Key 三处任何一处填错，用户看到的都只是「连不上」，很难自查。
                Text(
                    text = "若使用本地 Ollama，请填写 http://127.0.0.1:11434/v1，" +
                        "并确保 PC 端已设置 OLLAMA_HOST=0.0.0.0。\n" +
                        "手机与电脑不在同一台机器时，127.0.0.1 要换成电脑的局域网 IP" +
                        "（本机实测 http://192.168.31.46:11434/v1）；API Key 随便填，本地服务不校验。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { v -> apiKey = v },
                    label = { Text("API Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { v -> model = v },
                    label = { Text("Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            LunaTextButton(onClick = { onSave(provider, apiKey.trim(), baseUrl.trim(), model.trim()) }) {
                Text("保存")
            }
        },
        dismissButton = {
            LunaTextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@Composable
fun AsrConfigDialog(
    context: Context,
    onDismiss: () -> Unit,
    onSave: (apiKey: String, model: String) -> Unit
) {
    var apiKey by remember { mutableStateOf(LlmClientFactory.getAsrApiKey(context)) }
    var model by remember { mutableStateOf(LlmClientFactory.getAsrModel(context)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置 ASR") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { v -> apiKey = v },
                    label = { Text("ASR API Key（留空则用 qwen Key）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { v -> model = v },
                    label = { Text("ASR 模型") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            LunaTextButton(onClick = { onSave(apiKey.trim(), model.trim()) }) {
                Text("保存")
            }
        },
        dismissButton = {
            LunaTextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

/** 设置页的开关行（0.7.11 从 CopilotTab 抽过来，样式保持一致） */
@Composable
private fun SettingSwitchRow(
    title: String,
    desc: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = LunaOnBackground)
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = LunaOnSurfaceVariant,
                lineHeight = 17.sp
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = LunaSurface,
                checkedTrackColor = LunaPrimary,
                uncheckedThumbColor = LunaSurface,
                uncheckedTrackColor = LunaOutline,
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
}

/**
 * 「情感」（0.9.15）。
 *
 * 情绪从「三个标签」升级成一条连续曲线之后，最大的风险是**用户看不见它在动**：
 * 她说话变温柔了，用户分不清是心情变了还是换了套话术。所以这一块除了三个开关，
 * 还挂了一行每 2 秒刷新的实时读数。
 *
 * 三个开关彼此独立，任何一个关掉都能精确回到 0.9.14 的对应行为 ——
 * 这是这一版所有新能力的统一退路。
 */
// ---- 情感（0.9.15）----
//
// 三个开关对应三块互相独立的能力，任何一个都能单独关掉回到 0.9.14：
//   1. PAD 双速      → 关掉 = 只按「被夸/被凶/普通」写心情标签，不再有连续坐标
//   2. 情感调制召回  → 关掉 = 记忆还是 `top(10)`，谁的心情都看同一份
//   3. 会话日记      → 关掉 = 夜里不写，开机不念
//
// 这一块最要紧的**不是开关本身，而是那个实时数值**：PAD 看不见摸不着，
// 没有一行「此刻/底色」，用户根本无法判断她是不是真的在变、还是只是换了套话术。
@Composable
private fun EmotionSection(context: Context) {
    var pad by remember { mutableStateOf(CopilotConfig.isPadEnabled(context)) }
    var recall by remember { mutableStateOf(CopilotConfig.isAffectRecallEnabled(context)) }
    var diary by remember { mutableStateOf(CopilotConfig.isDiaryEnabled(context)) }
    var line by remember { mutableStateOf("") }

    fun refreshLine() {
        line = runCatching { com.nexus.agent.persona.PadRuntime.displayLine() }.getOrDefault("")
    }

    // 每 2 秒跟着动一下：设置页开着的时候，用户多半正在聊天窗口和这里来回切，
    // 想看的恰恰是「我刚才那句话有没有让她变」。轮询比事件总线简单得多，代价可以忽略
    // （只在设置页可见时跑，离开就取消）。
    LaunchedEffect(pad) {
        refreshLine()
        if (!pad) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(2000)
            refreshLine()
        }
    }

    Text("情感", style = MaterialTheme.typography.titleMedium)
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        "她的情绪不是「开心/难过」两个标签，而是一个连续的三维坐标（愉悦、唤醒、支配）。" +
            "快变量每轮对话剧烈波动，20 分钟衰减一半；底色是长期基调，只挪一点点。" +
            "情绪稳定的记忆老得更慢，检索时也会偏向和她此刻心情相近的事。",
        style = MaterialTheme.typography.bodySmall,
        color = LunaOnSurfaceVariant,
        lineHeight = 17.sp
    )
    Spacer(modifier = Modifier.height(10.dp))

    SettingSwitchRow(
        title = "连续情感（PAD）",
        desc = if (pad) {
            "开启中：她会有「强颜欢笑」这种表里不一，也会自己慢慢消气"
        } else {
            "已关闭：只按被夸/被凶/普通写心情标签，行为回到 0.9.14"
        },
        checked = pad,
        onCheckedChange = { checked ->
            CopilotConfig.setPadEnabled(context, checked)
            pad = checked
            refreshLine()
        }
    )
    Spacer(modifier = Modifier.height(6.dp))
    Text(
        if (line.isNotBlank()) "${line}（每 2 秒刷新）" else "此刻：—（还没说过话，或已关闭）",
        style = MaterialTheme.typography.labelMedium,
        color = LunaPrimary,
        lineHeight = 18.sp
    )

    Spacer(modifier = Modifier.height(12.dp))
    SettingSwitchRow(
        title = "情绪调制的记忆召回",
        desc = if (recall) {
            "开启中：开心时更容易想起开心的事；只重排，不会凭空翻出不相干的事"
        } else {
            "已关闭：按权重取前 10 条，与心情无关（0.9.14 的老行为）"
        },
        checked = recall,
        onCheckedChange = { checked ->
            CopilotConfig.setAffectRecallEnabled(context, checked)
            recall = checked
        }
    )

    Spacer(modifier = Modifier.height(12.dp))
    SettingSwitchRow(
        title = "会话日记",
        desc = if (diary) {
            "开启中：每天凌晨写一句当天的心情，第二天开机只念一次"
        } else {
            "已关闭：不写也不读，开机照常"
        },
        checked = diary,
        onCheckedChange = { checked ->
            CopilotConfig.setDiaryEnabled(context, checked)
            diary = checked
            // 打开时立刻补一次：不必等到下一个凌晨才看到第一篇
            if (checked) {
                com.nexus.agent.memory.MemoryNightShift.maybeWriteDiaryOnLaunch(context)
            }
        }
    )

    Spacer(modifier = Modifier.height(8.dp))
    Text(
        "排障：adb logcat -s PadDebug，搜「召回」看每次挑了哪几条、" +
            "搜「日记」看她昨晚写了什么。",
        style = MaterialTheme.typography.labelSmall,
        color = LunaOnSurfaceVariant,
        lineHeight = 16.sp
    )
}

/**
 * 预设（0.9.24）：把调好的设置导出带走，或者把别人的预设导进来。
 *
 * ## 为什么值得单独一块
 *
 * 键盘高度这种事，同一台机器量一次就够，但换机、重装、刷机之后全丢。
 * 「导出 → 贴给自己 → 新机导入」是这个功能唯一的用法，也是它存在的全部理由。
 *
 * ## 为什么导入要弹文本框
 *
 * 剪贴板里可能是一段别的东西（用户刚复制过链接）。直接应用会莫名其妙地失败，
 * 所以先让用户看见将要导入的内容 —— 也能顺便改一两项再导。
 *
 * 安全：导出物里**没有任何 Key**（见 [PresetIO] 的注释），所以贴到哪儿都不担心。
 */
@Composable
private fun PresetSection(context: android.content.Context) {
    var showImport by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var resultHint by remember { mutableStateOf<String?>(null) }
    val calib = remember { mutableStateOf(com.nexus.agent.copilot.CopilotConfig.keyboardCalibrationPx(context)) }

    Column {
        Text("预设", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            "把名字、几个开关和键盘高度打包成一段文字带走。换手机、重装之后导回来，不用一项项重设。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            "当前键盘校准：${if (calib.value > 0) "${calib.value} px" else "自动（还没量过）"}",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row {
            LunaButton(onClick = {
                resultHint = PresetIO.exportToClipboard(context)
            }) { Text("导出预设") }
            Spacer(modifier = Modifier.width(12.dp))
            LunaOutlinedButton(onClick = {
                importText = PresetIO.readClipboard(context)
                if (importText.isBlank()) {
                    resultHint = "剪贴板是空的。先把预设文字复制进来。"
                } else {
                    showImport = true
                }
            }) { Text("导入预设") }
        }
        resultHint?.let {
            Spacer(modifier = Modifier.height(8.dp))
            Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
        }
        Text(
            "导出内容不含任何 API Key，也不含聊天记录和好感度。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (showImport) {
        AlertDialog(
            onDismissRequest = { showImport = false },
            title = { Text("导入预设", fontSize = 16.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) },
            text = {
                Column {
                    Text(
                        "下面是从剪贴板读到的内容，确认后应用。只会改动名字、开关和键盘高度。",
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = importText,
                        onValueChange = { importText = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 260.dp),
                        textStyle = MaterialTheme.typography.bodySmall,
                        maxLines = 12
                    )
                }
            },
            confirmButton = {
                LunaTextButton(onClick = {
                    resultHint = PresetIO.import(context, importText)
                    calib.value = com.nexus.agent.copilot.CopilotConfig.keyboardCalibrationPx(context)
                    showImport = false
                }) { Text("应用") }
            },
            dismissButton = {
                LunaTextButton(onClick = { showImport = false }) { Text("取消") }
            }
        )
    }
}
