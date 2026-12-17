package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test

class GenerationAttemptBudgetTest {
    @Test fun `elapsed deadline blocks retries and does not reset for another provider`() = runBlocking {
        var now = 0L
        val budget = GenerationAttemptBudget(10, 100) { now }
        var calls = 0
        val provider = object : Provider<ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
            override suspend fun streamText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                calls++
                now += 100
                throw IOException("timeout")
            }
        }
        val error = runCatching {
            provider.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), listOf(UIMessage.user("hello")),
                TextGenerationParams(Model(modelId = "test", streamOutput = true)),
                retryPolicy = RetryPolicy(1, 1000, 10), attemptBudget = budget,
            )
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(2, calls)
        now = 201
        assertFalse(budget.canAttemptAfter())
        assertTrue(runCatching { budget.beginAttempt() }.isFailure)
    }

    @Test fun `long successful output before a first failure leaves the retry deadline available`() {
        var now = 0L
        val budget = GenerationAttemptBudget(3, 100) { now }
        budget.beginAttempt()
        now = 10_000
        budget.recordFailure()
        assertTrue(budget.canAttemptAfter(1))
        budget.beginAttempt()
        now += 50
        budget.recordFailure()
        assertTrue(budget.canAttemptAfter(50))
        assertFalse(budget.canAttemptAfter(51))
    }

    @Test fun `retry gate reserves a fallback attempt but keeps continuation retries on the same route`() = runBlocking {
        val budget = GenerationAttemptBudget(4, 10000)
        var calls = 0
        var outputStarted = false
        val provider = object : Provider<ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
            override suspend fun streamText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                calls++
                if (calls == 1) throw IOException("offline")
                emit(StreamChunk.TextDelta("text", if (calls == 2) "start" else " end"))
                if (calls == 2) throw IOException("interrupted")
                emit(StreamChunk.Finish())
            }
        }
        val input = listOf(UIMessage.user("hello"))
        val result = provider.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), input, TextGenerationParams(Model(modelId = "test", streamOutput = true)),
            retryPolicy = RetryPolicy(1, 10000, 4), attemptBudget = budget,
            retryAllowed = { outputStarted || budget.attempts < 2 }, resumeOnRetry = true,
            onUpdateMessages = { if (it.hasGeneratedContentSince(input)) outputStarted = true },
        )
        assertEquals(3, calls)
        assertEquals("start end", result.last().toText())
        assertEquals(1, budget.remainingAttempts)
    }

    @Test fun `batch and streaming calls cannot exceed their shared attempt limit`() = runBlocking {
        val budget = GenerationAttemptBudget(2, 10000)
        var calls = 0
        val provider = object : Provider<ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                calls++
                throw IOException("offline")
            }
            override suspend fun streamText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                calls++
                throw IOException("offline")
            }
        }
        val input = listOf(UIMessage.user("hello"))
        for (stream in listOf(false, true)) {
            runCatching { provider.generateTextWithModelTransport(ProviderSetting.OpenAI(), input,
                TextGenerationParams(Model(modelId = "test", streamOutput = stream)),
                attemptBudget = budget) }
        }
        assertEquals(2, calls)
        assertFalse(budget.canAttemptAfter())
        runCatching { provider.generateTextWithModelTransport(ProviderSetting.OpenAI(), input,
            TextGenerationParams(Model(modelId = "test", streamOutput = true)), attemptBudget = budget) }
        assertEquals(2, calls)
    }
}
