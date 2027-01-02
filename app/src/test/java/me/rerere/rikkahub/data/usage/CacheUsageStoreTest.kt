package me.rerere.rikkahub.data.usage

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import me.rerere.ai.provider.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class CacheUsageStoreTest {
    private class RecordingDao : CacheSampleDao() {
        val records = mutableListOf<CacheSampleRecord>()
        override suspend fun insert(records: List<CacheSampleRecord>) { delay(10); this.records += records }
        override fun observeReuseGroups(start: Long, end: Long) = flowOf(emptyList<CacheReuseGroup>())
        override fun observeChanges(start: Long, end: Long, providerId: String?, modelKey: String?) = flowOf(0L)
        override suspend fun groups(start: Long, end: Long, providerId: String?, modelKey: String?, kind: String?) = emptyList<CacheSampleGroup>()
        override suspend fun recent(providerId: String, modelId: String, apiModelId: String, api: String, configurationId: String,
            start: Long, end: Long, kind: String?) = emptyList<CacheSampleRecord>()
    }

    private val setting = ProviderSetting.OpenAI(name = "relay")
    private val params = TextGenerationParams(model = Model(modelId = "gpt-5.6"),
        cacheSamplingContext = CacheSamplingContext("conversation", CacheSampleKind.CHAT, true))
    private val request = Request.Builder().url("https://relay.example/v1/chat/completions").build()
    private val body = buildJsonObject {
        put("model", "gpt-5.6")
        putJsonArray("messages") { addJsonObject { put("role", "user"); put("content", "private text") } }
    }
    private val usage = UsageNormalizer.normalize(totalInputTokens = 2000, cacheReadTokens = 0)

    private fun delegate(waitForCancellation: Boolean) = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
            params.cacheSamplingObserver?.begin(request, body, PromptCacheApi.CHAT_COMPLETIONS)?.apply {
                usage(usage); finish(CacheRequestOutcome.SUCCESS)
            }
            return TextGenerationResult("id", "gpt-5.6", UIMessage.assistant("answer"), usage = usage)
        }
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow {
            val call = params.cacheSamplingObserver?.begin(request, body, PromptCacheApi.CHAT_COMPLETIONS)
            try {
                call?.usage(usage)
                emit(StreamChunk.Usage(usage))
                if (waitForCancellation) awaitCancellation()
                call?.finish(CacheRequestOutcome.SUCCESS)
            } finally { call?.finish(CacheRequestOutcome.CANCELLED) }
        }
    }

    @Test
    fun actualCancellationPersistsSamplesAndRetainsOriginalTokenAccounting() = runBlocking {
        val dao = RecordingDao()
        val store = CacheUsageStore(dao)
        val tokens = mutableListOf<TokenUsageRecord>()
        val provider = UsageTrackingProvider(delegate(true), { tokens += it }, cacheStore = store)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { provider.streamText(setting, emptyList(), params).toList() }
        job.cancelAndJoin()
        assertEquals(1, dao.records.size)
        assertEquals("CANCELLED", dao.records.single().reason)
        assertEquals(2000L, tokens.single().inputTokens)
        assertEquals(0L, dao.records.single().cacheTokens)
        assertFalse(store.recordingFailed.value)
    }

    @Test
    fun auxiliaryCallsRemainOutsideSamplingAndRepeatedZerosAreRetained() = runBlocking {
        val dao = RecordingDao()
        val store = CacheUsageStore(dao)
        val tokens = mutableListOf<TokenUsageRecord>()
        val provider = UsageTrackingProvider(delegate(false), { tokens += it }, cacheStore = store)
        provider.generateText(setting, emptyList(), params.copy(cacheSamplingContext = null))
        assertTrue(dao.records.isEmpty())
        repeat(3) { provider.generateText(setting, emptyList(), params) }
        assertEquals(4, tokens.size)
        assertEquals(listOf("BASELINE", "ELIGIBLE", "ELIGIBLE"), dao.records.map { it.reason })
        assertEquals(listOf("C", "A", "A"), dao.records.map { it.confidence })
        assertTrue(dao.records.all { it.cacheTokens == 0L })
        assertEquals(listOf(null, 2000L, 2000L), dao.records.map { it.reusableInputTokens })
        assertFalse(dao.records.toString().contains("private text"))
    }
}
