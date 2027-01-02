package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test

class GenerationIdleTimeoutTest {
    private val prompt = listOf(UIMessage.user("task"))
    private val params = TextGenerationParams(Model(modelId = "test", streamOutput = true))

    @Test fun `continuous text reasoning whitespace and tool arguments outlive several timeout periods`() = runBlocking {
        val events = listOf(
            StreamChunk.TextDelta("text", "a"),
            StreamChunk.TextDelta("text", " "),
            StreamChunk.ReasoningDelta("reason", "thinking"),
            StreamChunk.ToolCallDelta("tool", inputDelta = "x"),
        )
        for (event in events) {
            var completed = false
            val provider = fakeStream {
                emit(StreamChunk.ToolCallStart("tool", "read"))
                repeat(16) { delay(50); emit(event) }
                emit(StreamChunk.Finish())
                completed = true
            }
            withTimeout(5_000) { provider.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, params, idleTimeoutMillis = 250,
            ) }
            assertTrue(event.toString(), completed)
        }
    }

    @Test fun `first output wait times out and cancels upstream without a same model retry`() = runBlocking {
        var calls = 0
        var closed = false
        val provider = fakeStream {
            calls++
            try { awaitCancellation() } finally { closed = true }
        }
        val error = runCatching { withTimeout(3_000) { provider.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, params,
            retryPolicy = RetryPolicy(1, 5_000, 10), idleTimeoutMillis = 120,
        ) } }.exceptionOrNull()
        assertTrue(error.toString(), error is GenerationIdleTimeoutException)
        assertEquals(1, calls)
        assertTrue(closed)
    }

    @Test fun `usage empty deltas and framing do not hide a stalled response`() = runBlocking {
        val events = listOf(
            StreamChunk.Usage(TokenUsage(promptTokens = 1)),
            StreamChunk.TextDelta("text", ""),
            StreamChunk.TextStart("text"),
            StreamChunk.ReasoningEnd("reason"),
        )
        for (event in events) {
            val provider = fakeStream { while (true) { emit(event); delay(25) } }
            val error = runCatching { withTimeout(2_000) { provider.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, params, idleTimeoutMillis = 140,
            ) } }.exceptionOrNull()
            assertTrue("$event: $error", error is GenerationIdleTimeoutException)
        }
    }

    @Test fun `timeout starts again from the latest output and retains the draft`() = runBlocking {
        val lastOutput = CompletableDeferred<Long>()
        var received = prompt
        val provider = fakeStream {
            repeat(4) { delay(75); emit(StreamChunk.TextDelta("text", "a")) }
            lastOutput.complete(System.nanoTime())
            awaitCancellation()
        }
        val error = runCatching { withTimeout(3_000) { provider.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, params, idleTimeoutMillis = 220,
            resumeOnRetry = true, onUpdateMessages = { received = it },
        ) } }.exceptionOrNull()
        assertTrue(error.toString(), error is GenerationIdleTimeoutException)
        val elapsed = (System.nanoTime() - lastOutput.await()) / 1_000_000
        assertTrue("idle elapsed=$elapsed", elapsed >= 200)
        assertEquals("aaaa", received.last().toText())
    }

    @Test fun `manual cancellation propagates and never changes to a timeout or a retry`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var calls = 0
        var caught: Throwable? = null
        var closed = false
        val provider = fakeStream {
            calls++
            started.complete(Unit)
            try { awaitCancellation() } finally { closed = true }
        }
        val job = launch {
            try {
                provider.generateTextWithModelTransport(
                    ProviderSetting.OpenAI(), prompt, params,
                    idleTimeoutMillis = 500, retryPolicy = RetryPolicy(1, 5_000, 10),
                )
            } catch (error: Throwable) { caught = error; throw error }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(caught is CancellationException)
        assertEquals(1, calls)
        assertTrue(closed)
    }

    @Test fun `watchdog is removed after success failure and cancellation`() = runBlocking {
        for (fails in listOf(false, true)) {
            val provider = fakeStream {
                if (fails) throw IOException("offline")
                emit(StreamChunk.TextDelta("text", "ok"))
                emit(StreamChunk.Finish())
            }
            runCatching { provider.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, params, idleTimeoutMillis = 80,
            ) }
            delay(160)
        }
    }

    @Test fun `no idle timeout keeps ordinary requests unchanged`() = runBlocking {
        val provider = fakeStream {
            delay(250)
            emit(StreamChunk.TextDelta("text", "late but valid"))
            emit(StreamChunk.Finish())
        }
        val result = provider.generateTextWithModelTransport(ProviderSetting.OpenAI(), prompt, params)
        assertEquals("late but valid", result.last().toText())
    }

    @Test fun `timeout also covers a non streaming wait`() = runBlocking {
        val provider = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = awaitCancellation()
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = error("non stream")
        }
        val error = runCatching { withTimeout(2_000) { provider.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, params.copy(model = params.model.copy(streamOutput = false)),
            idleTimeoutMillis = 100,
        ) } }.exceptionOrNull()
        assertTrue(error.toString(), error is GenerationIdleTimeoutException)
    }

    @Test fun `a completed answer waiting for trailing usage is never switched by the watchdog`() = runBlocking {
        val provider = fakeStream {
            emit(StreamChunk.TextDelta("text", "done"))
            emit(StreamChunk.Finish())
            delay(350)
            emit(StreamChunk.Usage(TokenUsage(completionTokens = 5)))
        }
        val result = provider.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, params, idleTimeoutMillis = 100,
        )
        assertEquals("done", result.last().toText())
        assertEquals(5, result.last().usage?.completionTokens)
    }

    @Test fun `idle watchdog preserves the enclosing flow context`() = runBlocking {
        val provider = fakeStream {
            emit(StreamChunk.TextDelta("text", "ok"))
            emit(StreamChunk.Finish())
        }
        var updates = 0
        flow {
            provider.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, params, idleTimeoutMillis = 500,
                onUpdateMessages = { emit(it) },
            )
        }.collect { updates++ }
        assertTrue(updates >= 2)
    }

    private fun fakeStream(block: suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.() -> Unit) = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow(block)
    }
}
