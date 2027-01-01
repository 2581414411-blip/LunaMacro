package com.nexus.agent.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nexus.agent.copilot.PersonaEngine
import com.nexus.agent.data.db.AppDatabase
import com.nexus.agent.data.db.MemoryEntity
import com.nexus.agent.ui.components.LunaOutlinedButton
import com.nexus.agent.ui.components.LunaTextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页「记忆管理」区块（1.0.4）。
 *
 * 以前长期记忆只有抽没有删 —— 叫错一次名字就永远改不掉，也没有任何界面能看到
 * 她到底记了些什么。这里把 `long_term_memory` 表直接摆出来：能看、能单条删、能全清。
 * 删完立刻 `reloadMemories()`，下一句话就不再带着这条。
 */
@Composable
internal fun MemorySection(context: Context) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<MemoryEntity>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            val (rows, count) = withContext(Dispatchers.IO) {
                val dao = AppDatabase.get(context).memoryDao()
                dao.top(200) to dao.count()
            }
            items = rows
            total = count
            loaded = true
        }
    }

    LaunchedEffect(Unit) { reload() }

    Text("记忆管理", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(
        "她记住的关于你的长期事实（存在本机，不上传）。说错的话可以单条删掉，" +
            "删完下一句话就不再带着它。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        lineHeight = 17.sp
    )
    Spacer(Modifier.height(8.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        LunaOutlinedButton(enabled = loaded, onClick = { reload() }) {
            Text("刷新", fontSize = 14.sp)
        }
        Spacer(Modifier.width(10.dp))
        LunaTextButton(
            enabled = loaded && total > 0,
            onClick = { showClearConfirm = true }
        ) { Text("清空长期记忆", color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.width(10.dp))
        LunaTextButton(onClick = { showClearDialog = true }) { Text("清空最近对话") }
    }

    Spacer(Modifier.height(4.dp))
    Text(
        if (!loaded) "读取中…" else if (total == 0) "还没有记住任何东西" else "共 $total 条（按权重排，最多显示 200 条）",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    if (items.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        items.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.Top
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        row.fact,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${row.category} · 权重 ${"%.1f".format(row.weight)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                LunaTextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            AppDatabase.get(context).memoryDao().delete(row.id)
                        }
                        PersonaEngine.reloadMemories()
                        reload()
                    }
                }) { Text("删", color = MaterialTheme.colorScheme.error) }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空全部长期记忆？") },
            text = { Text("她记住的 $total 条事实会全部删掉，且不能恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            AppDatabase.get(context).memoryDao().clear()
                        }
                        PersonaEngine.reloadMemories()
                        reload()
                        Toast.makeText(context, "长期记忆已清空", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("确认清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("清空最近对话？") },
            text = { Text("只清最近 20 轮的对话滑窗和滚动摘要，长期事实不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearDialog = false
                    PersonaEngine.clearMemory()
                    Toast.makeText(context, "已清空最近对话记忆（滑窗+摘要）", Toast.LENGTH_SHORT).show()
                }) { Text("确认清空") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("取消") }
            }
        )
    }
}
