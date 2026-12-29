package me.rerere.rikkahub.ui.pages.extensions.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WorkspaceChatTest {
    private val workspaceId = Uuid.random()
    private val assistant = Assistant(workspaceId = workspaceId)

    @Test
    fun existingConversationIsReusedWithoutCreatingAnother() = runBlocking {
        val conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        val result = resolveWorkspaceChat(
            workspaceId.toString(), conversation.id.toString(), null,
            assistants = { listOf(assistant) },
            findConversation = { id ->
                assertEquals(conversation.id, id)
                conversation
            },
            insertConversation = { error("Existing conversation must be reused") },
        )
        assertEquals(conversation.id, result)
    }

    @Test
    fun missingConversationCreatesAndReturnsPersistedReplacement() = runBlocking {
        val missingId = Uuid.random()
        val persistedId = Uuid.random()
        var insertCount = 0
        val result = resolveWorkspaceChat(
            workspaceId.toString(), missingId.toString(), assistant.id,
            assistants = { listOf(assistant) },
            findConversation = { id ->
                assertEquals(missingId, id)
                null
            },
            insertConversation = { conversation ->
                insertCount++
                assertEquals(assistant.id, conversation.assistantId)
                assertNotEquals(missingId, conversation.id)
                assertTrue(conversation.messageNodes.isEmpty())
                conversation.copy(id = persistedId, conversationNumber = 42)
            },
        )
        assertEquals(persistedId, result)
        assertEquals(1, insertCount)
    }

    @Test
    fun openingWithoutConversationCreatesChatForSelectedAssistant() = runBlocking {
        val anotherAssistant = Assistant(workspaceId = workspaceId)
        val persistedId = Uuid.random()
        val result = resolveWorkspaceChat(
            workspaceId.toString(), null, anotherAssistant.id,
            assistants = { listOf(assistant, anotherAssistant) },
            findConversation = { error("No conversation to look up") },
            insertConversation = { conversation ->
                assertEquals(anotherAssistant.id, conversation.assistantId)
                conversation.copy(id = persistedId)
            },
        )
        assertEquals(persistedId, result)
    }

    @Test
    fun existingConversationWithChangedWorkspaceIsRejected() {
        val conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                resolveWorkspaceChat(
                    workspaceId.toString(), conversation.id.toString(), assistant.id,
                    assistants = { listOf(assistant.copy(workspaceId = Uuid.random())) },
                    findConversation = { conversation },
                    insertConversation = { error("Must not bypass conversation ownership check") },
                )
            }
        }
    }

    @Test
    fun fallbackRechecksAssistantBindingAfterConversationLookup() {
        var currentAssistants = listOf(assistant)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                resolveWorkspaceChat(
                    workspaceId.toString(), Uuid.random().toString(), assistant.id,
                    assistants = { currentAssistants },
                    findConversation = {
                        currentAssistants = listOf(assistant.copy(workspaceId = Uuid.random()))
                        null
                    },
                    insertConversation = { error("Must not create chat for an unbound assistant") },
                )
            }
        }
    }

    @Test
    fun missingAssistantDoesNotCreateConversation() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                resolveWorkspaceChat(
                    workspaceId.toString(), Uuid.random().toString(), null,
                    assistants = { emptyList() },
                    findConversation = { null },
                    insertConversation = { error("Must not create chat without an assistant") },
                )
            }
        }
    }

    @Test
    fun lookupFailureDoesNotCreateReplacement() {
        val failure = IllegalStateException("Database unavailable")
        val actual = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                resolveWorkspaceChat(
                    workspaceId.toString(), Uuid.random().toString(), assistant.id,
                    assistants = { listOf(assistant) },
                    findConversation = { throw failure },
                    insertConversation = { error("Lookup failures must not create extra chats") },
                )
            }
        }
        assertSame(failure, actual)
    }

    @Test
    fun cancellationDoesNotCreateReplacement() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                resolveWorkspaceChat(
                    workspaceId.toString(), Uuid.random().toString(), assistant.id,
                    assistants = { listOf(assistant) },
                    findConversation = { throw CancellationException() },
                    insertConversation = { error("Cancelled action must not create a chat") },
                )
            }
        }
    }
}
