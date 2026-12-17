package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.base64Encode
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun WorkspaceAskAiDialog(workspaceId: String, conversationId: String?, path: String, onDismiss: () -> Unit) {
    val store = koinInject<SettingsStore>()
    val repository = koinInject<ConversationRepository>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val assistants = settings.assistants.filter { it.workspaceId?.toString() == workspaceId }
    val scope = rememberCoroutineScope()
    val nav = LocalNavController.current
    var selected by remember { mutableStateOf<Uuid?>(null) }
    var task by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(assistants) { if (selected !in assistants.map { it.id }) selected = assistants.firstOrNull()?.id }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("让 AI 处理文件") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("/workspace/$path", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(task, { task = it }, label = { Text("希望 AI 做什么？") }, minLines = 2, maxLines = 4, enabled = !busy)
            if (conversationId == null) {
                Text("选择已绑定此工作区的助手", style = MaterialTheme.typography.labelMedium)
                assistants.forEach { assistant ->
                    RowChoice(assistant.name, selected == assistant.id, !busy) { selected = assistant.id }
                }
                if (assistants.isEmpty() && !settings.init) Text("请先在助手设置中绑定此工作区。", color = MaterialTheme.colorScheme.error)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(enabled = !busy && task.isNotBlank() && (conversationId != null || selected != null), onClick = {
            busy = true
            scope.launch {
                try {
                    val chatId = if (conversationId != null) {
                        val chat = repository.getConversationById(Uuid.parse(conversationId)) ?: error("对话已不存在")
                        check(store.settingsFlow.value.assistants.any { it.id == chat.assistantId && it.workspaceId?.toString() == workspaceId }) { "对话助手的工作区已变化，请返回聊天重新选择" }
                        chat.id
                    } else {
                        val assistantId = selected ?: error("请选择助手")
                        check(store.settingsFlow.value.assistants.any { it.id == assistantId && it.workspaceId?.toString() == workspaceId }) { "助手的工作区已变化，请重新选择" }
                        repository.insertConversation(Conversation(assistantId = assistantId, messageNodes = emptyList())).id
                    }
                    val prompt = "请处理工作区中的${if (path.isBlank()) "目录" else "文件或目录"} /workspace/$path\n${task.trim()}"
                    nav.clearAndNavigate(Screen.Chat(chatId.toString(), text = prompt.base64Encode()))
                } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
                catch (failure: Exception) { error = failure.message ?: "打开聊天失败"; busy = false }
            }
        }) { Text(if (busy) "打开中…" else "带到聊天") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } })
}

@Composable
private fun RowChoice(name: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick)) {
        RadioButton(selected, { onClick() }, enabled = enabled)
        Text(name, Modifier.padding(top = 12.dp))
    }
}
