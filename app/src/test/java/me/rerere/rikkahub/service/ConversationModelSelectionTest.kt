package me.rerere.rikkahub.service

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getChatModel
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationMessageSnapshot
import me.rerere.rikkahub.data.model.commitGenerationMessages
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationModelSelectionTest {
    private val original = Conversation(
        assistantId = Uuid.random(),
        chatModelId = Uuid.random(),
        messageNodes = listOf(UIMessage.user("question").toMessageNode()),
    )

    @Test fun modelSelectionPreservesStreamingAndOtherSessions() = runBlocking {
        val state = MutableStateFlow(original)
        val other = MutableStateFlow(original.copy(id = Uuid.random()))
        val selected = Uuid.random()
        val release = CompletableDeferred<Unit>()
        var request = GenerationMessageSnapshot.capture(original)
        val save = async(start = CoroutineStart.UNDISPATCHED) {
            selectConversationModel(state, selected, rememberDefault = { owner, model ->
                assertEquals(original.assistantId, owner)
                assertEquals(selected, model)
                assertEquals(42L, state.value.conversationNumber)
            }) { value ->
                assertEquals(selected, value.chatModelId)
                release.await()
                42L
            }
        }
        assertEquals(selected, state.value.chatModelId)
        assertEquals(original.chatModelId, other.value.chatModelId)
        val response = UIMessage.assistant("streaming response")
        request = commitGenerationMessages(state, request, request.input + response)
        release.complete(Unit)
        save.await()
        assertEquals(response, state.value.currentMessages.last())
        assertEquals(selected, state.value.chatModelId)
        assertEquals(42L, state.value.conversationNumber)
        assertTrue(request.matches(state.value))
    }

    @Test fun failedSaveRestoresSelectionWithoutDroppingNewMessages() = runBlocking {
        val state = MutableStateFlow(original)
        val response = UIMessage.assistant("partial")
        val result = runCatching {
            selectConversationModel(state, Uuid.random(), rememberDefault = { _, _ ->
                fail("A failed conversation save must not change the default model")
            }) {
                commitGenerationMessages(state, GenerationMessageSnapshot.capture(original), original.currentMessages + response)
                throw IOException("save failed")
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(original.chatModelId, state.value.chatModelId)
        assertEquals(response, state.value.currentMessages.last())
    }

    @Test fun newConversationsFollowLastSelectionWhileExistingSelectionsStayIndependent() = runBlocking {
        val first = Model(modelId = "first")
        val second = Model(modelId = "second")
        val owner = Assistant(id = original.assistantId, chatModelId = first.id)
        val other = Assistant(chatModelId = first.id)
        var settings = Settings(
            assistantId = other.id,
            assistants = listOf(owner, other),
            chatModelId = first.id,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(first, second))),
        )
        val earlier = original.copy(chatModelId = first.id)
        val state = MutableStateFlow(original.copy(id = Uuid.random(), chatModelId = null))
        selectConversationModel(state, second.id, rememberDefault = { assistantId, modelId ->
            assertEquals(owner.id, assistantId)
            settings = settings.copy(assistants = settings.assistants.map {
                if (it.id == assistantId) it.copy(chatModelId = modelId) else it
            })
        }) { 42L }

        val restored = Json.decodeFromString<Settings>(Json.encodeToString(settings))
        val newConversation = Conversation.ofId(Uuid.random(), assistantId = owner.id)
        assertEquals(second, restored.getChatModel(newConversation))
        assertEquals(first, restored.getChatModel(earlier))
        assertEquals(second, restored.getChatModel(state.value))
        assertEquals(other, restored.getAssistantById(other.id))
        assertEquals(other.id, restored.assistantId)
        assertEquals(first.id, restored.chatModelId)
    }

    @Test fun failedDefaultSaveKeepsThePersistedConversationSelection() = runBlocking {
        val state = MutableStateFlow(original)
        val selected = Uuid.random()
        val result = runCatching {
            selectConversationModel(state, selected, rememberDefault = { _, _ ->
                throw IOException("default save failed")
            }) { 42L }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(selected, state.value.chatModelId)
        assertEquals(42L, state.value.conversationNumber)
    }

    @Test fun forksInheritSelection() {
        assertEquals(original.chatModelId, createForkedConversation(original, original.messageNodes).chatModelId)
    }
}
