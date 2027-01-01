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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nexus.agent.copilot.live.CompanionConfig
import com.nexus.agent.copilot.live.GameCompanion
import com.nexus.agent.ui.components.LunaButton
import com.nexus.agent.ui.components.LunaOutlinedButton
import kotlinx.coroutines.delay

/**
 * 设置页「游戏陪玩」区块（1.0.3）。
 *
 * 手机自闭环：无障碍截屏 → 云端 deepseek-flash 看图 → 灵动岛气泡 + 系统 TTS。
 * 不依赖 PC、不依赖注入（这个版本注入已停）。
 */
@Composable
internal fun CompanionSection(context: Context) {
    var enabled by remember { mutableStateOf(CompanionConfig.isEnabled(context)) }
    var chatter by remember { mutableStateOf(CompanionConfig.chatter(context)) }
    var bubbleOn by remember { mutableStateOf(CompanionConfig.isBubbleEnabled(context)) }
    var ttsOn by remember { mutableStateOf(CompanionConfig.isTtsEnabled(context)) }
    var status by remember { mutableStateOf(GameCompanion.status()) }
    var lines by remember { mutableStateOf(GameCompanion.recentLines()) }
    var hint by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        while (true) {
            status = GameCompanion.status()
            lines = GameCompanion.recentLines()
            delay(1500)
        }
    }

    Text("游戏陪玩（眼 + 嘴）", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(
        "打游戏时她在旁边看着屏幕，主动搭话：灵动岛飘一条气泡（只给你看），" +
            "同时用系统 TTS 念出来（开免提时会被游戏麦拾到，队友能听到）。\n" +
            "她只看画面、不碰操作，也不指挥你怎么打。截图会发到云端模型（deepseek-flash）分析，" +
            "不截自己的界面、系统界面、支付/聊天 App 和密码框。\n" +
            "需要：无障碍服务（看屏）+ 悬浮窗（飘气泡）。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        lineHeight = 17.sp
    )
    Spacer(Modifier.height(10.dp))

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("开始陪玩", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(3.dp))
            Text(
                if (enabled) status.phase else "已关闭",
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    status.running -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.error
                }
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = { on ->
                CompanionConfig.setEnabled(context, on)
                enabled = on
                if (on) {
                    GameCompanion.start(context)
                    hint = ""
                } else {
                    GameCompanion.stop()
                    hint = ""
                }
            }
        )
    }

    Spacer(Modifier.height(12.dp))

    Text("话痨程度", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        listOf(
            CompanionConfig.CHATTER_QUIET,
            CompanionConfig.CHATTER_NORMAL,
            CompanionConfig.CHATTER_TALKATIVE
        ).forEach { level ->
            if (level == chatter) {
                LunaButton(onClick = { chatter = level; CompanionConfig.setChatter(context, level) }) {
                    Text(CompanionConfig.chatterLabel(level), fontSize = 14.sp)
                }
            } else {
                LunaOutlinedButton(onClick = { chatter = level; CompanionConfig.setChatter(context, level) }) {
                    Text(CompanionConfig.chatterLabel(level), fontSize = 14.sp)
                }
            }
            Spacer(Modifier.width(10.dp))
        }
    }
    Spacer(Modifier.height(4.dp))
    Text(
        "安静：两句至少隔 20 秒；正常：12 秒；话多：7 秒。画面不动时会憋着，但憋久了也会说一句。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Spacer(Modifier.height(12.dp))

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("灵动岛气泡", style = MaterialTheme.typography.titleSmall)
            Text(
                "只在手机屏幕上飘一条，只给你看",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = bubbleOn,
            onCheckedChange = {
                bubbleOn = it
                CompanionConfig.setBubbleEnabled(context, it)
            }
        )
    }
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("喇叭念出来", style = MaterialTheme.typography.titleSmall)
            Text(
                "系统 TTS 外放；开免提时会被游戏麦拾到，队友能听到",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = ttsOn,
            onCheckedChange = {
                ttsOn = it
                CompanionConfig.setTtsEnabled(context, it)
            }
        )
    }

    Spacer(Modifier.height(12.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        LunaOutlinedButton(onClick = { GameCompanion.sayNow("游戏陪玩试音：听得到我说话吗") }) {
            Text("试一句", fontSize = 14.sp)
        }
        Spacer(Modifier.width(10.dp))
        Text(
            "不计入陪玩循环，只验证气泡和喇叭",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    if (hint.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Spacer(Modifier.height(12.dp))
    Text(
        "已说 ${status.spoken} 句" +
            if (status.errors > 0) "，出错 ${status.errors} 次" + if (status.lastError.isNotBlank()) "（${status.lastError}）" else "" else "",
        style = MaterialTheme.typography.bodySmall,
        color = if (status.errors > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (status.running) {
        Spacer(Modifier.height(2.dp))
        Text(
            GameCompanion.debugState(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Spacer(Modifier.height(10.dp))
    Text("最近说过", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(4.dp))
    if (lines.isEmpty()) {
        Text(
            "还没有。打开开关、进游戏，她说过的话会一条条出现在这里。",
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
