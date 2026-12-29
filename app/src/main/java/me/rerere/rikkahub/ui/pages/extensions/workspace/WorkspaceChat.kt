package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal suspend fun resolveWorkspaceChat(
    workspaceId: String,
    conversationId: String?,
    selectedAssistantId: Uuid?,
    assistants: () -> List<Assistant>,
    findConversation: suspend (Uuid) -> Conversation?,
    insertConversation: suspend (Conversation) -> Conversation,
): Uuid {
    val conversation = conversationId?.let { findConversation(Uuid.parse(it)) }
    if (conversation != null) {
        check(assistants().any {
            it.id == conversation.assistantId && it.workspaceId?.toString() == workspaceId
        }) { "对话助手的工作区已变化，请返回聊天重新选择" }
        return conversation.id
    }

    val assistantId = selectedAssistantId ?: error("请选择助手")
    check(assistants().any {
        it.id == assistantId && it.workspaceId?.toString() == workspaceId
    }) { "助手的工作区已变化，请重新选择" }
    return insertConversation(Conversation(assistantId = assistantId, messageNodes = emptyList())).id
}
