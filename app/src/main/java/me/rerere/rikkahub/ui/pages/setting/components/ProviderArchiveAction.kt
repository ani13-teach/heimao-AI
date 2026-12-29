package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import me.rerere.ai.provider.ProviderSetting

@Composable
internal fun ProviderArchiveAction(
    provider: ProviderSetting,
    references: List<String>,
    onSetArchived: (Boolean) -> Unit,
) {
    var confirming by remember(provider.id) { mutableStateOf(false) }
    OutlinedButton(
        onClick = {
            if (provider.archived) onSetArchived(false) else confirming = true
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(if (provider.archived) "取消归档" else "归档供应商")
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("归档“${provider.name}”？") },
            text = {
                Text(buildString {
                    append("归档后将从当前列表和模型选择中隐藏，后续请求不再使用此供应商。密钥、模型和原有启用状态都会保留，可随时恢复。")
                    if (references.isNotEmpty()) {
                        append("\n\n当前用于：${references.joinToString("、")}。")
                    }
                    append("\n\n已选择它的会话保留原模型；继续使用时需要恢复或更换模型，已有备用策略会跳过已归档供应商。")
                })
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    onSetArchived(true)
                }) { Text("归档") }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text("取消") }
            },
        )
    }
}
