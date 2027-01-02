package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test

class AggregateTimeoutTest {
    private val a = Model(modelId = "first", streamOutput = true)
    private val b = Model(modelId = "second", streamOutput = true)
    private val c = Model(modelId = "third", streamOutput = true)
    private val prompt = listOf(UIMessage.user("write code"))

    @Test fun `continuous output exceeds three idle periods without switching models`() = runBlocking {
        val attempts = mutableListOf<Model>()
        val result = runWithAggregateModels(
            listOf(a, b), outputStarted = { true }, label = { it.modelId }, resumeAfterTimeout = true,
        ) { candidate ->
            attempts += candidate
            provider {
                repeat(16) { delay(50); emit(StreamChunk.TextDelta("text", "x")) }
                emit(StreamChunk.Finish())
            }.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, TextGenerationParams(candidate), idleTimeoutMillis = 250,
            )
        }
        assertEquals(listOf(a), attempts)
        assertEquals("x".repeat(16), result.last().toText())
    }

    @Test fun `stalled first output switches once even when ordinary retry is enabled`() = runBlocking {
        val attempts = mutableListOf<Model>()
        runWithAggregateModels(
            listOf(a, b), outputStarted = { false }, label = { it.modelId }, resumeAfterTimeout = true,
        ) { candidate ->
            attempts += candidate
            provider {
                if (candidate == a) awaitCancellation()
                emit(StreamChunk.TextDelta("text", "ok"))
                emit(StreamChunk.Finish())
            }.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, TextGenerationParams(candidate),
                retryPolicy = RetryPolicy(1, 5_000, 10), idleTimeoutMillis = 100,
            )
        }
        assertEquals(listOf(a, b), attempts)
    }

    @Test fun `several stalled models preserve accumulated code and only request the remaining output`() = runBlocking {
        var received = prompt
        val attempts = mutableListOf<Model>()
        val requests = mutableListOf<List<UIMessage>>()
        val logicalRequests = mutableListOf<List<UIMessage>>()
        val responseIds = mutableListOf<kotlin.uuid.Uuid>()
        withTimeout(5_000) {
            runWithAggregateModels(
                listOf(a, b, c), outputStarted = { received.hasGeneratedContentSince(prompt) },
                label = { it.modelId }, resumeAfterTimeout = true,
            ) { candidate ->
                attempts += candidate
                val partial = received.takeIf { it.hasGeneratedContentSince(prompt) }
                val impl = object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                        requests += messages
                        logicalRequests += params.logicalPrompt!!.toMessages()
                        emit(StreamChunk.TextDelta("text", when (candidate) {
                            a -> "```python\nprint("
                            b -> "'hello'"
                            else -> ")\n```"
                        }))
                        if (candidate != c) awaitCancellation()
                        emit(StreamChunk.Finish())
                    }
                }
                impl.generateTextWithModelTransport(
                    ProviderSetting.OpenAI(), prompt,
                    TextGenerationParams(candidate, logicalPrompt = LogicalPrompt(latestUser = prompt.single())),
                    idleTimeoutMillis = 100, partialResponseMessages = partial,
                    onUpdateMessages = { received = it; responseIds += it.last().id },
                )
            }
        }
        assertEquals(listOf(a, b, c), attempts)
        assertEquals(2, received.size)
        assertEquals("```python\nprint('hello')\n```", received.last().toText())
        assertEquals(1, responseIds.distinct().size)
        assertEquals("```python\nprint(", requests[1][1].toText())
        assertEquals("```python\nprint('hello'", requests[2][1].toText())
        assertTrue(requests.last().last().toText().contains("Return only the remaining output"))
        assertEquals(requests.map { it.map(UIMessage::toText) }, logicalRequests.map { it.map(UIMessage::toText) })
        assertFalse(received.any { it.isSynthetic })
    }

    @Test fun `switch to a non streaming model appends to the same partial response`() = runBlocking {
        val partial = prompt + UIMessage.assistant("half a ").copy(modelId = a.id)
        var request = emptyList<UIMessage>()
        val impl = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                request = messages
                return TextGenerationResult("response", "second", UIMessage.assistant("sentence"))
            }
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = error("non stream")
        }
        val result = impl.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, TextGenerationParams(b.copy(streamOutput = false)),
            idleTimeoutMillis = 500, partialResponseMessages = partial,
        )
        assertEquals(partial.last().id, result.last().id)
        assertEquals("half a sentence", result.last().toText())
        assertEquals("half a ", request[1].toText())
    }

    @Test fun `continuation keeps executed tools but discards incomplete calls and foreign signatures`() = runBlocking {
        val done = UIMessagePart.Tool("done", "read", "{}", listOf(UIMessagePart.Text("saved result")))
        val previous = UIMessage.assistant("").copy(modelId = a.id, parts = listOf(done))
        val baseline = prompt + previous
        val interrupted = previous.copy(parts = previous.parts + listOf(
            UIMessagePart.Reasoning("received reasoning", metadata = ClaudeReasoningMetadata("foreign-signature").toMetadata()),
            UIMessagePart.Text("partial", metadata = GoogleThoughtMetadata("foreign-signature").toMetadata()),
            UIMessagePart.Tool("unfinished", "write", "{\"path\":"),
        ))
        var request = emptyList<UIMessage>()
        val impl = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                request = messages
                emit(StreamChunk.TextDelta("text", " continued"))
                emit(StreamChunk.Finish())
            }
        }
        val result = impl.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), aggregateRequestMessages(baseline, b.id), TextGenerationParams(b),
            responseMessages = baseline, partialResponseMessages = prompt + interrupted,
        )
        assertEquals(previous.id, result.last().id)
        assertEquals(listOf(done), result.last().getTools())
        assertTrue(result.last().toText().contains("partial continued"))
        assertTrue(request.any { it.toText().contains("saved result") })
        assertTrue(request.last().toText().contains("received reasoning"))
        assertFalse(request.toString().contains("foreign-signature"))
        assertFalse(request.flatMap { it.parts }.any { it is UIMessagePart.Tool && it.toolCallId == "unfinished" })
        assertTrue(result.last().parts.filterIsInstance<UIMessagePart.Text>().all { it.metadata == null })
    }

    @Test fun `empty continuation is a failure and never a successful retained answer`() = runBlocking {
        val partial = prompt + UIMessage.assistant("partial")
        val error = runCatching { provider { emit(StreamChunk.Finish()) }.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, TextGenerationParams(b), partialResponseMessages = partial,
        ) }.exceptionOrNull()
        assertTrue(error is IOException)
    }

    @Test fun `all timeouts stop after finite candidates and keep the latest draft`() = runBlocking {
        var received = prompt
        val attempts = mutableListOf<Model>()
        val error = runCatching { withTimeout(3_000) { runWithAggregateModels(
            listOf(a, b, c), outputStarted = { true }, label = { it.modelId }, resumeAfterTimeout = true,
        ) { candidate ->
            attempts += candidate
            provider {
                emit(StreamChunk.TextDelta("text", candidate.modelId))
                awaitCancellation()
            }.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, TextGenerationParams(candidate),
                idleTimeoutMillis = 100,
                partialResponseMessages = received.takeIf { it.hasGeneratedContentSince(prompt) },
                onUpdateMessages = { received = it },
            )
        } } }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(listOf(a, b, c), attempts)
        assertEquals("firstsecondthird", received.last().toText())
        for (candidate in attempts) assertTrue(error!!.message!!.contains(candidate.modelId))
    }

    @Test fun `a preferred model that timed out is not tried again in the restarted order`() = runBlocking {
        val attempts = mutableListOf<Model>()
        runWithAggregateModels(
            listOf(b, a, b, c), outputStarted = { true }, label = { it.modelId }, resumeAfterTimeout = true,
        ) { candidate ->
            attempts += candidate
            if (candidate == b) throw GenerationIdleTimeoutException(300_000)
            if (candidate == a) throw IOException("offline")
            candidate
        }
        assertEquals(listOf(b, a, c), attempts)
    }

    @Test fun `ordinary post output failures still stop and user cancellation always stops`() = runBlocking {
        for (failure in listOf(IOException("broken"), CancellationException("stop"))) {
            var calls = 0
            val error = runCatching { runWithAggregateModels(
                listOf(a, b), outputStarted = { true }, label = { it.modelId }, resumeAfterTimeout = true,
            ) { calls++; throw failure } }.exceptionOrNull()
            assertSame(failure, error)
            assertEquals(1, calls)
        }
    }

    @Test fun `a locked tool model can time out to later configured models without repeating earlier ones`() {
        assertEquals(listOf(b, c), aggregateTimeoutCandidates(b, listOf(a, b, c)))
        assertEquals(listOf(c), aggregateTimeoutCandidates(c, listOf(a, b, c)))
    }

    @Test fun `context commit retains the partial response while preserving transformed original history`() {
        val original = prompt.single()
        val transformed = original.copy(parts = listOf(UIMessagePart.Text("transformed task")))
        val partial = UIMessage.assistant("partial")
        assertEquals(listOf(transformed, partial), retainAggregatePartialResponse(listOf(transformed), prompt + partial))
        val toolBaseline = partial.copy(parts = listOf(UIMessagePart.Tool("call", "read", "{}", listOf(UIMessagePart.Text("saved")))))
        val merged = toolBaseline.copy(parts = toolBaseline.parts + UIMessagePart.Text("partial"))
        assertEquals(listOf(original, merged), retainAggregatePartialResponse(prompt + toolBaseline, prompt + merged))
        assertSame(prompt, retainAggregatePartialResponse(prompt, null))
    }

    private fun provider(block: suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.() -> Unit) = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow(block)
    }
}
