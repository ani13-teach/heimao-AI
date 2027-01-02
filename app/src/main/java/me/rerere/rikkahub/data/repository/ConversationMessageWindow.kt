package me.rerere.rikkahub.data.repository

import androidx.room.withTransaction
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal suspend fun AppDatabase.readConversationMessageWindow(
    assistantId: Uuid,
    conversationId: Uuid,
    nodeId: Uuid,
    messageId: Uuid,
    radius: Int,
): List<UIMessage> = withTransaction {
    require(radius in 0..5) { "radius must be between 0 and 5" }
    val conversation = conversationDao().getConversationById(conversationId.toString())
        ?: error("Conversation not found")
    require(conversation.assistantId == assistantId.toString()) {
        "Conversation does not belong to the current assistant"
    }
    val node = messageNodeDao().getNodeByIdOfConversation(
        nodeId = nodeId.toString(),
        conversationId = conversationId.toString(),
    ) ?: error("Conversation message node not found")
    val hit = JsonInstant.decodeFromString<List<UIMessage>>(node.messages)
        .firstOrNull { it.id == messageId }
        ?: error("Conversation message not found")
    messageNodeDao().getNodesInRange(
        conversationId = conversationId.toString(),
        startIndex = (node.nodeIndex - radius).coerceAtLeast(0),
        endIndex = node.nodeIndex + radius,
    ).map { neighbor ->
        if (neighbor.id == node.id) hit else {
            JsonInstant.decodeFromString<List<UIMessage>>(neighbor.messages)
                .getOrNull(neighbor.selectIndex)
                ?: error("Conversation message selection is invalid")
        }
    }
}
