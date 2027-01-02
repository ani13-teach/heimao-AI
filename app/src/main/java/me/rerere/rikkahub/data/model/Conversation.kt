package me.rerere.rikkahub.data.model

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.InstantSerializer
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import java.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class Conversation(
    val id: Uuid = Uuid.random(),
    val assistantId: Uuid,
    val title: String = "",
    val messageNodes: List<MessageNode>,
    val chatSuggestions: List<String> = emptyList(),
    val isPinned: Boolean = false,
    @Serializable(with = InstantSerializer::class)
    val createAt: Instant = Instant.now(),
    @Serializable(with = InstantSerializer::class)
    val updateAt: Instant = Instant.now(),
    val customSystemPrompt: String? = null,
    val chatModelId: Uuid? = null,
    val modeInjectionIds: Set<Uuid> = emptySet(),
    // Conversation-specific path inside the assistant's current workspace.
    val workspaceCwd: String? = null,
    // 所属文件夹（助手内分组），null 表示未归入任何文件夹
    val folderId: Uuid? = null,
    // 永久会话编号，用于历史选择；0 仅表示尚未持久化的新会话
    val conversationNumber: Long = 0,
    @Transient
    val summarySourceAssistantId: Uuid? = null,
    @Transient
    val summarySourceConversationIds: List<Uuid> = emptyList(),
    @Transient
    val summaryContext: String = "",
    @Transient
    val newConversation: Boolean = false,
    @Transient
    internal val historyStart: Int = 0,
) {
    val files: List<Uri>
        get() = messageNodes
            .asSequence()
            .flatMap { it.messages }
            .flatMap { it.parts.localFileUrls() }
            .distinct()
            .map { it.toUri() }
            .toList()

    /**
     *  当前选中的 message
     */
    val currentMessages
        get(): List<UIMessage> {
            return messageNodes.map { node -> node.messages[node.selectIndex] }
        }

    fun getMessageNodeByMessage(message: UIMessage): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.contains(message) }
    }

    fun getMessageNodeByMessageId(messageId: Uuid): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.any { it.id == messageId } }
    }

    fun selectMessage(nodeId: Uuid, messageId: Uuid): Conversation {
        val target = messageNodes.firstOrNull { it.id == nodeId }
            ?: error("Message node not found")
        val index = target.messages.indexOfFirst { it.id == messageId }
        require(index >= 0) { "Message not found in node" }
        return copy(messageNodes = messageNodes.map { node ->
            if (node.id == nodeId) node.copy(selectIndex = index) else node
        })
    }

    internal fun regenerationRange(messageId: Uuid): IntRange {
        val index = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
        require(index >= 0) { "Message not found" }
        val message = messageNodes[index].currentMessage
        check(message.id == messageId) { "Message is no longer selected" }
        return if (message.role == MessageRole.USER) 0..index else 0..<index
    }

    fun updateCurrentMessages(messages: List<UIMessage>): Conversation {
        val newNodes = messageNodes.toMutableList()
        messages.forEach { message ->
            val index = newNodes.indexOfFirst { node -> node.messages.any { it.id == message.id } }
            if (index < 0) {
                newNodes.add(message.toMessageNode())
            } else {
                val node = newNodes[index]
                newNodes[index] = node.copy(messages = node.messages.map {
                    if (it.id == message.id) message else it
                })
            }
        }
        return copy(messageNodes = newNodes)
    }

    companion object {
        fun ofId(
            id: Uuid,
            assistantId: Uuid = DEFAULT_ASSISTANT_ID,
            messages: List<MessageNode> = emptyList(),
            newConversation: Boolean = false,
        ) = Conversation(
            id = id,
            assistantId = assistantId,
            messageNodes = messages,
            newConversation = newConversation,
        )
    }
}

@Serializable
data class MessageNode(
    val id: Uuid = Uuid.random(),
    val messages: List<UIMessage>,
    val selectIndex: Int = 0,
    @Transient
    val isFavorite: Boolean = false,
) {
    val currentMessage get() = if (messages.isEmpty() || selectIndex !in messages.indices) {
        throw IllegalStateException("MessageNode has no valid current message: messages.size=${messages.size}, selectIndex=$selectIndex")
    } else {
        messages[selectIndex]
    }

    val role get() = messages.firstOrNull()?.role ?: MessageRole.USER

    companion object {
        fun of(message: UIMessage) = MessageNode(
            messages = listOf(message),
            selectIndex = 0
        )
    }
}

fun UIMessage.toMessageNode(): MessageNode {
    return MessageNode(
        messages = listOf(this),
        selectIndex = 0
    )
}

/** 本地附件引用，包含工具结果中的嵌套附件。 */
internal fun List<UIMessagePart>.localFileUrls(): Set<String> = buildSet {
    this@localFileUrls.forEach { part ->
        val url = when (part) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Document -> part.url
            is UIMessagePart.Video -> part.url
            is UIMessagePart.Audio -> part.url
            is UIMessagePart.Tool -> {
                addAll(part.output.localFileUrls())
                null
            }

            else -> null
        }
        if (url?.startsWith("file://") == true) add(url)
    }
}
