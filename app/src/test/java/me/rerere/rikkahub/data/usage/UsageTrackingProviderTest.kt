package me.rerere.rikkahub.data.usage

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class UsageTrackingProviderTest {
    private val provider = ProviderSetting.OpenAI(name = "channel")
    private val model = Model(modelId = "same-model")
    private val params = TextGenerationParams(model = model)

    private class FakeProvider(
        val chunks: () -> Flow<StreamChunk> = { flowOf() },
        val result: () -> TextGenerationResult = { error("unused") },
    ) : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = result()
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = chunks()
    }

    @Test
    fun `stream records cumulative usage once and clocks first content rather than metadata`() = runBlocking {
        var nanos = 0L
        val records = mutableListOf<TokenUsageRecord>()
        val chunks = listOf(
            StreamChunk.TextStart("a"), StreamChunk.TextDelta("a", ""),
            StreamChunk.Usage(TokenUsage(promptTokens = 100, cacheReadTokens = 60, cacheReadReported = true)),
            StreamChunk.ReasoningDelta("r", "thinking"), StreamChunk.TextDelta("a", "answer"),
            StreamChunk.Usage(TokenUsage(promptTokens = 100, completionTokens = 20, totalTokens = 140)),
            StreamChunk.Finish(),
        )
        val delegate = FakeProvider(chunks = { flow { chunks.forEach { nanos += 10_000_000; emit(it) } } })
        val tracking = UsageTrackingProvider(delegate, { records += it }, { 42L }, { nanos })
        val stream = tracking.streamText(provider, emptyList(), params)
        assertTrue(records.isEmpty())
        assertEquals(chunks, stream.toList())
        val record = records.single()
        assertEquals(42L, record.startedAt)
        assertEquals(100L, record.inputTokens)
        assertEquals(20L, record.outputTokens)
        assertEquals(60L, record.cacheTokens)
        assertEquals(140L, record.totalTokens)
        assertEquals(40L, record.firstTokenMs)
        assertTrue(record.cacheReadReported)
    }

    @Test
    fun `cancellation preserves reported usage and original cancellation`() = runBlocking {
        val records = mutableListOf<TokenUsageRecord>()
        val cancelled = CancellationException("cancelled")
        val delegate = FakeProvider(chunks = { flow {
            emit(StreamChunk.Usage(TokenUsage(promptTokens = 30)))
            throw cancelled
        } })
        try {
            UsageTrackingProvider(delegate, { records += it }).streamText(provider, emptyList(), params).toList()
            fail("expected cancellation")
        } catch (error: CancellationException) { assertSame(cancelled, error) }
        assertEquals(30L, records.single().inputTokens)
        assertNull(records.single().firstTokenMs)
    }

    @Test
    fun `failed attempt and subsequent retry remain separate and unknown usage is not zero cache`() = runBlocking {
        val records = mutableListOf<TokenUsageRecord>()
        var attempt = 0
        val delegate = FakeProvider(chunks = { flow {
            if (++attempt == 1) throw IOException("network")
            emit(StreamChunk.ToolCallStart("t", "search"))
            emit(StreamChunk.Usage(TokenUsage(promptTokens = 12, cacheReadReported = false)))
        } })
        val tracking = UsageTrackingProvider(delegate, { records += it })
        try { tracking.streamText(provider, emptyList(), params).toList(); fail() } catch (_: IOException) { }
        tracking.streamText(provider, emptyList(), params).toList()
        assertEquals(2, records.size)
        assertFalse(records.first().usageReported)
        assertFalse(records.last().cacheReadReported)
        assertNotNull(records.last().firstTokenMs)
    }

    @Test
    fun `non streaming usage counts once without pretending full response time is first token time`() = runBlocking {
        val records = mutableListOf<TokenUsageRecord>()
        val usage = TokenUsage(promptTokens = 100, completionTokens = 10, cachedTokens = 0, cacheReadReported = true)
        val result = TextGenerationResult("id", "same-model", UIMessage.assistant("ok"), usage = usage)
        val tracking = UsageTrackingProvider(FakeProvider(result = { result }), { records += it })
        assertSame(result, tracking.generateText(provider, emptyList(), params))
        assertEquals(110L, records.single().totalTokens)
        assertTrue(records.single().cacheReadReported)
        assertNull(records.single().firstTokenMs)
    }

    @Test
    fun `real coroutine cancellation finishes persisting reported tokens`() = runBlocking {
        val records = mutableListOf<TokenUsageRecord>()
        val dao = object : TokenUsageDao {
            override suspend fun insert(record: TokenUsageRecord) { delay(10); records += record }
            override fun observeGroups(startInclusive: Long, endExclusive: Long) = flowOf(emptyList<UsageGroup>())
        }
        val store = TokenUsageStore(dao)
        val delegate = FakeProvider(chunks = { flow {
            emit(StreamChunk.Usage(TokenUsage(promptTokens = 45)))
            awaitCancellation()
        } })
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            UsageTrackingProvider(delegate, store::record).streamText(provider, emptyList(), params).toList()
        }
        job.cancelAndJoin()
        assertEquals(45L, records.single().inputTokens)
        assertFalse(store.recordingFailed.value)
    }

    @Test
    fun `large totals do not overflow and cache writes are not added twice`() {
        val record = tokenUsageRecord(provider, model, 0, TokenUsage(
            promptTokens = Int.MAX_VALUE, completionTokens = Int.MAX_VALUE,
            cacheReadTokens = 60, cacheWriteTokens = 90,
        ), null)
        assertEquals(2L * Int.MAX_VALUE, record.totalTokens)
        assertEquals(60L, record.cacheTokens)
    }
}
