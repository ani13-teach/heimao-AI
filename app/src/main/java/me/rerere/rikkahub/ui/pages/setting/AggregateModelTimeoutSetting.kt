package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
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
internal fun AggregateModelTimeoutSetting(
    seconds: Int,
    onSave: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    CardGroup(modifier = modifier) {
        item(
            onClick = { editing = true },
            headlineContent = { Text("聚合模型超时重试时间") },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("$seconds 秒", color = MaterialTheme.colorScheme.primary)
                    Text("连续没有新输出达到此时间后，切换下一个模型续写；持续输出不受总时长限制。")
                }
            },
        )
    }
    if (editing) {
        AggregateModelTimeoutDialog(
            seconds = seconds,
            onDismiss = { editing = false },
            onSave = { onSave(it); editing = false },
        )
    }
}

@Composable
private fun AggregateModelTimeoutDialog(seconds: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var input by rememberSaveable { mutableStateOf(seconds.toString()) }
    val parsed = remember(input) { input.toIntOrNull()?.takeIf { it > 0 } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("聚合模型超时重试时间") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("从请求开始或最后一次新输出起计时。正文、思考和工具参数更新都会重新计时，工具执行期间不计时。")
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
