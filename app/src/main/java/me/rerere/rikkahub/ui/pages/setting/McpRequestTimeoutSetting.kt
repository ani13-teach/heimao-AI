package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.components.ui.CardGroup

@Composable
internal fun McpRequestTimeoutSetting(
    seconds: Int,
    onSave: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    CardGroup(modifier = modifier) {
        item(
            onClick = { editing = true },
            headlineContent = { Text("MCP 请求超时时间") },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("$seconds 秒", color = MaterialTheme.colorScheme.primary)
                    Text("MCP 工具调用超过此时间后停止等待，保存后从下一次调用生效。")
                }
            },
        )
    }
    if (editing) {
        McpRequestTimeoutDialog(
            seconds = seconds,
            onDismiss = { editing = false },
            onSave = { onSave(it); editing = false },
        )
    }
}

@Composable
private fun McpRequestTimeoutDialog(seconds: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var input by rememberSaveable { mutableStateOf(seconds.toString()) }
    val parsed = remember(input) { input.toIntOrNull()?.takeIf { it > 0 } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("MCP 请求超时时间") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("适用于所有 MCP 服务的工具调用。多密钥重试共用一次调用的总时限；通过 Code Mode 调用时，也受脚本自身时限限制。")
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("时间（秒）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = parsed == null,
                    supportingText = { if (parsed == null) Text("请输入大于 0 的整数秒数") },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { parsed?.let(onSave) }, enabled = parsed != null) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
