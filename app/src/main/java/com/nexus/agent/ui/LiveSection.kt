package com.nexus.agent.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nexus.agent.copilot.live.LiveBridge
import com.nexus.agent.copilot.live.LiveConfig
import com.nexus.agent.ui.components.LunaButton
import com.nexus.agent.ui.components.LunaOutlinedButton
import kotlinx.coroutines.delay

/**
 * 设置页「直播助手（PC 端）」区块（1.0.2-video）。
 *
 * 手机在这条链路里只是**接收端**：PC 上的 lunamac 看完画面写好一句话，
 * 通过局域网推过来，这里负责飘气泡 + 外放。
 *
 * 和 [MplSection] 方向正好相反 —— MPL 是"外面来使唤宏月动手"，
 * 这里是"宏月听着外面说"；两者共用局域网这一套，但端口、开关、日志都分开。
 */
@Composable
internal fun LiveSection(context: Context) {
    var enabled by remember { mutableStateOf(LiveConfig.isEnabled(context)) }
    var hostText by remember { mutableStateOf(LiveConfig.host(context)) }
    var portText by remember { mutableStateOf(LiveConfig.port(context).toString()) }
    var bubbleOn by remember { mutableStateOf(LiveConfig.isBubbleEnabled(context)) }
    var ttsOn by remember { mutableStateOf(LiveConfig.isTtsEnabled(context)) }
    var state by remember { mutableStateOf(LiveBridge.stateText()) }
    var lines by remember { mutableStateOf(LiveBridge.recentLines()) }
    var hint by remember { mutableStateOf("") }

    // 状态回调：连接/断开/重连都能立刻反映到界面上，不用等轮询
    DisposableEffect(Unit) {
        LiveBridge.onState = { s -> state = s }
        onDispose { LiveBridge.onState = null }
    }

    LaunchedEffect(Unit) {
        while (true) {
            state = LiveBridge.stateText()
            lines = LiveBridge.recentLines()
            delay(2000)
        }
    }

    Text("直播助手（PC 端）", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(
        "电脑上跑 lunamac（直播助手），她看直播伴侣里的游戏画面和弹幕，" +
            "想好一句就推到这台手机上：灵动岛飘一条气泡，同时用喇叭念出来。\n" +
            "气泡是她自己看的「内心 OS」，和发到直播间的弹幕不是一回事，两条通道可以各关一个。\n" +
            "手机和电脑要在同一个 WiFi 里，地址填电脑的局域网 IP（比如 192.168.1.10）。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        lineHeight = 17.sp
    )
    Spacer(Modifier.height(10.dp))

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("接收直播助手的话", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(3.dp))
            Text(
                state,
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    LiveBridge.isConnected() -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.error
                }
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = { on ->
                LiveConfig.setEnabled(context, on)
                enabled = on
                if (on) {
                    if (LiveConfig.host(context).isBlank()) {
                        hint = "还没填地址，先在下面填电脑的 IP"
                    } else {
                        LiveBridge.start(context)
                        hint = ""
                    }
                } else {
                    LiveBridge.stop()
                    hint = ""
                }
            }
        )
    }

    Spacer(Modifier.height(14.dp))

    Text("电脑地址", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(6.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = hostText,
            onValueChange = { hostText = it.trim().take(64) },
            label = { Text("IP 或主机名") },
            placeholder = { Text("192.168.1.10") },
            singleLine = true,
            modifier = Modifier.weight(1.6f)
        )
        Spacer(Modifier.width(8.dp))
        OutlinedTextField(
            value = portText,
            onValueChange = { s -> portText = s.filter { it.isDigit() }.take(5) },
            label = { Text("端口") },
            singleLine = true,
            modifier = Modifier.weight(1f)
        )
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        LunaButton(
            onClick = {
                val p = portText.toIntOrNull()
                hint = when {
                    hostText.isBlank() -> "先填电脑的局域网地址"
                    p == null || p !in 1024..65535 -> "端口要在 1024–65535 之间"
                    else -> {
                        LiveConfig.setHost(context, hostText)
                        LiveConfig.setPort(context, p)
                        LiveConfig.setEnabled(context, true)
                        enabled = true
                        LiveBridge.start(context)
                        "正在连接 ${LiveConfig.endpoint(context)}"
                    }
                }
            }
        ) { Text("保存并连接", fontSize = 14.sp) }
        Spacer(Modifier.width(10.dp))
        LunaOutlinedButton(
            onClick = {
                LiveBridge.stop()
                hint = "已断开"
            }
        ) { Text("断开", fontSize = 14.sp) }
        Spacer(Modifier.width(10.dp))
        LunaOutlinedButton(
            onClick = { LiveBridge.testSay("直播助手试音：能听见我说话吗") }
        ) { Text("试一句", fontSize = 14.sp) }
    }
    if (hint.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Spacer(Modifier.height(14.dp))

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("灵动岛气泡", style = MaterialTheme.typography.titleSmall)
            Text(
                "只在手机屏幕上飘一条，直播画面里也会被看到",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = bubbleOn,
            onCheckedChange = {
                bubbleOn = it
                LiveConfig.setBubbleEnabled(context, it)
            }
        )
    }
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("喇叭念出来", style = MaterialTheme.typography.titleSmall)
            Text(
                "用手机 TTS 外放；队内语音能不能听到取决于游戏是否开回声消除",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = ttsOn,
            onCheckedChange = {
                ttsOn = it
                LiveConfig.setTtsEnabled(context, it)
            }
        )
    }

    Spacer(Modifier.height(14.dp))

    Text("最近消息", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(4.dp))
    if (lines.isEmpty()) {
        Text(
            "还没有消息。电脑端连上之后，她说的话会一条条出现在这里。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        lines.take(8).forEach { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(vertical = 1.dp)
            )
        }
    }
}
