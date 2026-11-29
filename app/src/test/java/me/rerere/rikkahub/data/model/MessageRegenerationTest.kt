package me.rerere.rikkahub.data.model

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class MessageRegenerationTest {
    private fun conversation() = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(
            MessageNode(messages = listOf(UIMessage.user("original question"), UIMessage.user("edited question")), selectIndex = 1),
            MessageNode(messages = listOf(UIMessage.assistant("first answer"), UIMessage.assistant("second answer")), selectIndex = 1),
            UIMessage.user("follow-up").toMessageNode(),
            UIMessage.assistant("follow-up answer").toMessageNode(),
        ),
    )

    private fun requestAt(conversation: Conversation, message: UIMessage) =
        GenerationMessageSnapshot.capture(conversation, conversation.regenerationRange(message.id))

    @Test
    fun `user retry only sends history through selected question and retains all old messages`() {
        val base = conversation()
        val question = base.currentMessages.first()
        val request = requestAt(base, question)
        assertEquals(listOf(question), request.input)
        val response = UIMessage.assistant("retried answer")
        val updated = request.applyTo(base, request.input + response)
        assertEquals(base.messageNodes.map { it.id }, updated.messageNodes.map { it.id })
        assertEquals(base.messageNodes.first(), updated.messageNodes.first())
        assertEquals(base.messageNodes[1].messages + response, updated.messageNodes[1].messages)
        assertEquals(response, updated.messageNodes[1].currentMessage)
        assertEquals(base.messageNodes.drop(2), updated.messageNodes.drop(2))
    }

    @Test
    fun `repeated user retries append alternatives and each previous answer remains selectable`() {
        val base = conversation()
        val question = base.currentMessages.first()
        val responses = listOf(UIMessage.assistant("third answer"), UIMessage.assistant("fourth answer"))
        var current = base
        responses.forEach { response ->
            val request = requestAt(current, question)
            current = request.applyTo(current, request.input + response)
        }
        val node = current.messageNodes[1]
        assertEquals(base.messageNodes[1].messages + responses, node.messages)
        assertEquals(responses.last(), node.currentMessage)
        node.messages.forEachIndexed { index, message ->
            assertEquals(message, node.copy(selectIndex = index).currentMessage)
        }
        assertEquals(base.messageNodes.drop(2), current.messageNodes.drop(2))
    }

    @Test
    fun `assistant retry and user retry target the same response node`() {
        val base = conversation()
        val userRequest = requestAt(base, base.currentMessages[0])
        val assistantRequest = requestAt(base, base.currentMessages[1])
        assertEquals(userRequest.input, assistantRequest.input)
        assertEquals(userRequest.responseNodeIds, assistantRequest.responseNodeIds)
        val response = UIMessage.assistant("new answer")
        assertEquals(
            userRequest.applyTo(base, userRequest.input + response),
            assistantRequest.applyTo(base, assistantRequest.input + response),
        )
    }

    @Test
    fun `last question without an answer gets a new node`() {
        val base = conversation()
        val question = base.currentMessages[2]
        val unanswered = base.copy(messageNodes = base.messageNodes.dropLast(1))
        val request = requestAt(unanswered, question)
        assertEquals(unanswered.currentMessages, request.input)
        assertTrue(request.responseNodeIds.isEmpty())
        val response = UIMessage.assistant("new answer")
        val updated = request.applyTo(unanswered, request.input + response)
        assertEquals(unanswered.messageNodes, updated.messageNodes.dropLast(1))
        assertEquals(response, updated.currentMessages.last())
    }

    @Test
    fun `retry keeps an interrupted tool response as an alternative`() {
        val original = conversation()
        val pending = UIMessage.assistant("partial answer").copy(parts = listOf(
            UIMessagePart.Text("partial answer"),
            UIMessagePart.Tool("call", "test", "{}", approvalState = ToolApprovalState.Pending),
        ))
        val base = original.copy(messageNodes = original.messageNodes.mapIndexed { index, node ->
            if (index == 1) node.copy(messages = node.messages + pending, selectIndex = node.messages.size) else node
        })
        val request = requestAt(base, base.currentMessages.first())
        val response = UIMessage.assistant("retried answer")
        val updated = request.applyTo(base, request.input + response)
        assertEquals(base.messageNodes[1].messages + response, updated.messageNodes[1].messages)
        assertEquals(pending, updated.messageNodes[1].messages[2])
    }

    @Test
    fun `streaming and saved reload retain alternatives without duplicating the new response`() = runBlocking {
        val base = conversation()
        val state = MutableStateFlow(base)
        var request = requestAt(base, base.currentMessages.first())
        val response = UIMessage.assistant("partial")
        request = commitGenerationMessages(state, request, request.input + response)
        val completed = response.copy(parts = listOf(UIMessagePart.Text("complete answer")))
        var stored = base
        commitGenerationMessages(state, request, request.input + completed) {
            JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(it)).also { saved -> stored = saved }
        }
        assertEquals(state.value, stored)
        assertEquals(base.messageNodes[1].messages + completed, stored.messageNodes[1].messages)
        assertEquals(completed, stored.messageNodes[1].currentMessage)
        assertEquals(base.messageNodes.drop(2), stored.messageNodes.drop(2))
    }

    @Test
    fun `cancelled retry checkpoint restores original answers`() = runBlocking {
        val base = conversation()
        val state = MutableStateFlow(base)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var stored = base
        val job = launch {
            val request = requestAt(base, base.currentMessages.first())
            commitGenerationMessages(state, request, request.input + UIMessage.assistant("partial")) {
                stored = it
                if (!entered.isCompleted) {
                    entered.complete(Unit)
                    release.await()
                }
                it
            }
            fail("Cancelled retry continued")
        }
        entered.await()
        job.cancel()
        release.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(base, state.value)
        assertEquals(base, stored)
    }

    @Test
    fun `missing or unselected message cannot start a retry`() {
        val base = conversation()
        assertThrows(IllegalArgumentException::class.java) { base.regenerationRange(Uuid.random()) }
        assertThrows(IllegalStateException::class.java) {
            base.regenerationRange(base.messageNodes.first().messages.first().id)
        }
    }
}
