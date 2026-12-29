package me.rerere.rikkahub.service

import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.generateTextWithModelTransport
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.toRetryPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationMessageSnapshot
import me.rerere.rikkahub.data.model.commitGenerationMessages
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationMetadataUpdateTest {
    private fun conversation() = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(UIMessage.user("question").toMessageNode()),
    )

    @Test
    fun `metadata waiting for a save uses the latest draft and preserves the next chunk`() = runBlocking {
        val persisted = conversation()
        val state = MutableStateFlow(persisted)
        val mutex = Mutex(locked = true)
        var saved = persisted
        var request = GenerationMessageSnapshot.capture(persisted)
        val response = UIMessage.assistant("partial")
        val metadata = async(start = CoroutineStart.UNDISPATCHED) {
            mutateConversationState(mutex, state, persisted.assistantId,
                transform = { it.copy(title = "generated title", chatSuggestions = listOf("suggestion")) },
                persist = { saved = it; state.value = it },
            )
        }
        assertFalse(metadata.isCompleted)
        // Complete the generation commit which currently owns the save lock.
        request = commitGenerationMessages(state, request, request.input + response)
        mutex.unlock()
        metadata.await()

        assertEquals(response, saved.currentMessages.last())
        assertTrue(request.matches(state.value))
        val complete = response.copy(parts = listOf(UIMessagePart.Text("partial and complete")))
        commitGenerationMessages(state, request, request.input + complete)
        assertEquals(complete, state.value.currentMessages.last())
        assertEquals("generated title", state.value.title)
        assertEquals(listOf("suggestion"), state.value.chatSuggestions)
    }

    @Test
    fun `owner changed while metadata waits cannot be overwritten`() = runBlocking {
        val original = conversation()
        val state = MutableStateFlow(original)
        val mutex = Mutex(locked = true)
        var saves = 0
        val metadata = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                mutateConversationState(mutex, state, original.assistantId,
                    transform = { it.copy(title = "obsolete title") }, persist = { saves++ },
                )
            }
        }
        val moved = original.copy(assistantId = Uuid.random())
        state.value = moved
        mutex.unlock()
        assertTrue(metadata.await().exceptionOrNull() is IllegalStateException)
        assertEquals(0, saves)
        assertEquals(moved, state.value)
    }

    @Test
    fun `background title during streaming preserves the draft across disconnect and resume`() = runBlocking {
        val original = conversation()
        val state = MutableStateFlow(original)
        val mutex = Mutex()
        var request = GenerationMessageSnapshot.capture(original)
        var calls = 0
        val provider = object : Provider<ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> = emptyList()

            override suspend fun generateText(
                providerSetting: ProviderSetting.OpenAI,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = error("Expected streaming request")

            override suspend fun streamText(
                providerSetting: ProviderSetting.OpenAI,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                calls++
                if (calls == 1) {
                    emit(StreamChunk.TextDelta("text", "partial"))
                    assertEquals("partial", state.value.currentMessages.last().toText())
                    mutateConversationState(mutex, state, original.assistantId,
                        transform = { it.copy(title = "background title") },
                        persist = { state.value = it },
                    )
                    emit(StreamChunk.TextDelta("text", " draft"))
                    throw IOException("connection reset")
                }
                assertEquals(2, calls)
                assertTrue(messages.any { it.toText().contains("partial draft") })
                assertEquals("partial draft", state.value.currentMessages.last().toText())
                emit(StreamChunk.TextStart("resumed"))
                emit(StreamChunk.TextDelta("resumed", " complete"))
                emit(StreamChunk.Finish())
            }
        }
        val settings = Settings(
            autoRetryEnabled = true,
            autoRetryResumeEnabled = true,
            autoRetryIntervalSeconds = 1,
            autoRetryMaxAttempts = 2,
        )
        val result = provider.generateTextWithModelTransport(
            providerSetting = ProviderSetting.OpenAI(),
            messages = request.input,
            params = TextGenerationParams(Model(modelId = "test", streamOutput = true)),
            retryPolicy = settings.toRetryPolicy(),
            resumeOnRetry = settings.autoRetryResumeEnabled,
            onUpdateMessages = { updated ->
                mutex.withLock { request = commitGenerationMessages(state, request, updated) }
            },
        )

        assertEquals(2, calls)
        assertEquals("partial draft complete", result.last().toText())
        assertEquals(result, state.value.currentMessages)
        assertEquals("background title", state.value.title)
    }
}
