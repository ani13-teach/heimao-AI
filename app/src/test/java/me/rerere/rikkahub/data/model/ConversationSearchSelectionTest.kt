package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.Screen
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationSearchSelectionTest {
    private val hit = UIMessage.assistant("matching old answer")
    private val current = UIMessage.assistant("current answer")
    private val node = MessageNode(messages = listOf(hit, current), selectIndex = 1)
    private val original = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(UIMessage.user("question").toMessageNode(), node),
    )

    @Test fun selectsTheExactHitWithoutChangingMessagesOrOtherNodes() {
        val selected = original.selectMessage(node.id, hit.id)
        assertEquals(hit, selected.currentMessages.last())
        assertEquals(original.messageNodes.first(), selected.messageNodes.first())
        assertEquals(node.messages, selected.messageNodes.last().messages)
        assertEquals(1, original.messageNodes.last().selectIndex)
        assertEquals(selected, selected.selectMessage(node.id, hit.id))
    }

    @Test fun rejectsMissingNodesAndMessagesWithoutChangingSelection() {
        assertTrue(runCatching { original.selectMessage(Uuid.random(), hit.id) }.isFailure)
        assertTrue(runCatching { original.selectMessage(node.id, Uuid.random()) }.isFailure)
        assertEquals(current, original.currentMessages.last())
    }

    @Test fun navigationPreservesTheHitAndAcceptsRoutesWithoutMessageIds() {
        val route = Screen.Chat(id = original.id.toString(), nodeId = node.id.toString(), messageId = hit.id.toString())
        assertEquals(route, Json.decodeFromString<Screen.Chat>(Json.encodeToString(route)))
        val legacy = Json.decodeFromString<Screen.Chat>("""{"id":"${original.id}","nodeId":"${node.id}"}""")
        assertEquals(node.id.toString(), legacy.nodeId)
        assertNull(legacy.messageId)
    }
}
