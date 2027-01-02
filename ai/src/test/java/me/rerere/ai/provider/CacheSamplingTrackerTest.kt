package me.rerere.ai.provider

import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class CacheSamplingTrackerTest {
    private var millis = 1000L
    private val records = mutableListOf<CacheSample>()
    private val tracker = CacheSamplingTracker(clock = { millis }, nanos = { millis * 1_000_000 })
    private val request = Request.Builder().url("https://relay.example/v1/chat/completions").header("Authorization", "private-key").build()
    private val context = CacheSamplingContext("session", CacheSampleKind.CHAT, continuous = true)

    private fun body(vararg texts: String, model: String = "gpt-5.6") = buildJsonObject {
        put("model", model)
        put("messages", JsonArray(texts.map { text -> buildJsonObject { put("role", "user"); put("content", text) } }))
    }

    private fun call(
        body: JsonObject,
        read: Int? = 0,
        input: Int? = 2000,
        outcome: CacheRequestOutcome = CacheRequestOutcome.SUCCESS,
        scope: String = "provider:model",
        request: Request = this.request,
    ): CacheSample {
        val call = tracker.observer(scope, context, 1, records::add).begin(request, body, PromptCacheApi.CHAT_COMPLETIONS)!!
        call.usage(UsageNormalizer.normalize(totalInputTokens = input, cacheReadTokens = read))
        millis += 10
        call.finish(outcome)
        call.finish(outcome)
        millis += 100
        return records.last()
    }

    @Test
    fun repeatedZeroHitsQualifyWithoutAnySuccessfulCacheReference() {
        assertEquals(CacheSampleReason.BASELINE, call(body("one")).reason)
        val second = call(body("one", "two"))
        assertEquals(CacheSampleReason.ELIGIBLE, second.reason)
        assertEquals(CacheSampleConfidence.A, second.confidence)
        assertEquals(0L, second.cacheTokens)
        assertEquals(2000L, second.reusableInputTokens)
        assertEquals(100L, second.intervalMillis)
        assertEquals(CacheSampleReason.ELIGIBLE, call(body("one", "two", "three")).reason)
        assertEquals(3, records.size)
    }

    @Test
    fun missingReadIsUnknownAndDoesNotPreventTheNextZeroSample() {
        call(body("one"), read = null)
        val missing = call(body("one", "two"), read = null)
        assertEquals(CacheSampleReason.CACHE_MISSING, missing.reason)
        assertNull(missing.cacheTokens)
        assertEquals(CacheSampleReason.ELIGIBLE, call(body("one", "two", "three")).reason)
    }

    @Test
    fun customModelsAndShortPrefixesRetainMeasuredReuseWithoutAModelMinimum() {
        call(body("one", model = "custom-alias"))
        val measured = call(body("one", "two", model = "custom-alias"))
        assertEquals(CacheSampleConfidence.A, measured.confidence)
        assertEquals(2000L, measured.reusableInputTokens)
        assertEquals(CacheSampleReason.ELIGIBLE, measured.reason)
        call(body("short"), input = 500, scope = "short")
        val short = call(body("short", "next"), input = 600, scope = "short")
        assertEquals(CacheSampleReason.ELIGIBLE, short.reason)
        assertEquals(CacheSampleConfidence.A, short.confidence)
        assertEquals(0L, short.cacheTokens)
        assertEquals(500L, short.reusableInputTokens)
    }

    @Test
    fun allProtocolsSupportCustomModelNamesAndCacheOptions() {
        PromptCacheApi.entries.forEach { api ->
            fun prompt(vararg texts: String) = buildJsonObject {
                put("model", "custom-alias")
                putJsonObject("prompt_cache_options") { put("custom", true) }
                val timeline = when (api) {
                    PromptCacheApi.CHAT_COMPLETIONS, PromptCacheApi.CLAUDE -> "messages"
                    PromptCacheApi.RESPONSES -> "input"
                    PromptCacheApi.GEMINI -> "contents"
                }
                put(timeline, JsonArray(texts.map { text -> buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") { addJsonObject {
                        put("type", "text"); put("text", text)
                        if (api == PromptCacheApi.CLAUDE) putJsonObject("cache_control") { put("type", "ephemeral") }
                    } }
                } }))
            }
            fun complete(body: JsonObject) {
                tracker.observer(api.name, context, 1, records::add).begin(request, body, api)!!.apply {
                    usage(UsageNormalizer.normalize(totalInputTokens = 500, cacheReadTokens = 0))
                    finish(CacheRequestOutcome.SUCCESS)
                }
            }
            complete(prompt("one"))
            complete(prompt("one", "two"))
            assertEquals(api.name, CacheSampleReason.ELIGIBLE, records.last().reason)
            assertEquals(api.name, CacheSampleConfidence.A, records.last().confidence)
            assertEquals(api.name, 500L, records.last().reusableInputTokens)
        }
    }

    @Test
    fun editsCredentialsAndEndpointsDoNotPretendToBeAppendOnly() {
        call(body("one"))
        assertEquals(CacheSampleReason.PREFIX_CHANGED, call(body("edited", "two")).reason)
        val keyChanged = request.newBuilder().header("Authorization", "other-key").build()
        assertEquals(CacheSampleReason.CONFIGURATION_CHANGED, call(body("edited", "two", "three"), request = keyChanged).reason)
        val endpointChanged = keyChanged.newBuilder().url("https://other.example/v1/chat/completions").build()
        val changed = call(body("edited", "two", "three", "four"), request = endpointChanged)
        assertEquals(CacheSampleReason.CONFIGURATION_CHANGED, changed.reason)
        assertEquals(2, records.map { it.configurationId }.distinct().size)
    }

    @Test
    fun failuresDoNotReplaceCompletedReferenceOrBecomeZeroHits() {
        call(body("one"))
        assertEquals(CacheSampleReason.FAILED, call(body("unrelated"), outcome = CacheRequestOutcome.FAILED).reason)
        val recovered = call(body("one", "two"))
        assertEquals(CacheSampleReason.ELIGIBLE, recovered.reason)
        assertEquals(210L, recovered.intervalMillis)
        assertEquals(2000L, recovered.reusableInputTokens)
        assertEquals(CacheSampleReason.CANCELLED, call(body("one", "two", "three"), outcome = CacheRequestOutcome.CANCELLED).reason)
    }

    @Test
    fun nativeContinuationsAndToolRequestsHaveIndependentKinds() {
        val observer = tracker.observer("scope", context.copy(kind = CacheSampleKind.TOOL), 2, records::add)
        repeat(2) {
            observer.begin(request, body("one"), PromptCacheApi.CHAT_COMPLETIONS)!!.apply {
                usage(UsageNormalizer.normalize(totalInputTokens = 2000, cacheReadTokens = 0))
                finish(CacheRequestOutcome.SUCCESS)
            }
        }
        assertEquals(listOf(CacheSampleKind.TOOL, CacheSampleKind.INTERNAL), records.map { it.kind })
        assertTrue(records.all { it.attempt == 2 && it.candidate })
    }

    @Test
    fun invalidCountsAndServerManagedHistoryAreExcluded() {
        call(body("one"))
        assertEquals(CacheSampleReason.INVALID_USAGE, call(body("one", "two"), read = 3000).reason)
        val external = JsonObject(body("one", "two") + ("previous_response_id" to JsonPrimitive("server-history")))
        assertEquals(CacheSampleReason.PREFIX_UNKNOWN, call(external).reason)
    }

    @Test
    fun lateOlderCompletionCannotReplaceNewerReference() {
        val older = tracker.observer("scope", context, 1, records::add).begin(request, body("older"), PromptCacheApi.CHAT_COMPLETIONS)!!
        millis += 20
        val newer = tracker.observer("scope", context, 1, records::add).begin(request, body("newer"), PromptCacheApi.CHAT_COMPLETIONS)!!
        newer.usage(UsageNormalizer.normalize(totalInputTokens = 2000, cacheReadTokens = 0))
        newer.finish(CacheRequestOutcome.SUCCESS)
        millis += 20
        older.finish(CacheRequestOutcome.SUCCESS)
        val last = call(body("newer", "next"), scope = "scope")
        assertEquals(CacheSampleReason.ELIGIBLE, last.reason)
    }

    @Test
    fun processRestartAndEvictionCreateExplicitBaselines() {
        val limited = CacheSamplingTracker(maxEntries = 1)
        fun observe(scope: String) = limited.observer(scope, context, 1, records::add).begin(request, body("one"), PromptCacheApi.CHAT_COMPLETIONS)!!
        observe("first").finish(CacheRequestOutcome.SUCCESS)
        observe("second").finish(CacheRequestOutcome.SUCCESS)
        observe("first").finish(CacheRequestOutcome.SUCCESS)
        assertTrue(records.all { it.reason == CacheSampleReason.BASELINE })
        CacheSamplingTracker().observer("first", context, 1, records::add)
            .begin(request, body("one"), PromptCacheApi.CHAT_COMPLETIONS)!!.finish(CacheRequestOutcome.SUCCESS)
        assertEquals(CacheSampleReason.BASELINE, records.last().reason)
    }
    @Test
    fun unparseablePrefixesKeepTheirConfigurationForCoverage() {
        val first = call(body("one"))
        val external = JsonObject(body("one", "two") + ("previous_response_id" to JsonPrimitive("server-history")))
        val unknown = call(external)
        assertEquals(CacheSampleReason.PREFIX_UNKNOWN, unknown.reason)
        assertEquals(first.configurationId, unknown.configurationId)
        assertTrue(unknown.configurationId.isNotBlank())
    }

    @Test
    fun claudeMovingMarkersPreservePrefixesButChangingTtlCreatesAConfigurationSegment() {
        fun prompt(texts: List<String>, ttl: String?, marker: Boolean = true) = buildJsonObject {
            put("model", "claude-custom")
            put("messages", JsonArray(texts.mapIndexed { i, text -> buildJsonObject {
                put("role", "user")
                putJsonArray("content") { addJsonObject {
                    put("type", "text"); put("text", text)
                    if (i == texts.lastIndex && marker) putJsonObject("cache_control") {
                        put("type", "ephemeral"); if (ttl != null) put("ttl", ttl)
                    }
                } }
            } }))
        }
        fun observe(body: JsonObject): CacheSample {
            val call = tracker.observer("claude", context, 1, records::add).begin(request, body, PromptCacheApi.CLAUDE)!!
            call.usage(UsageNormalizer.normalize(totalInputTokens = 2000, cacheReadTokens = 0))
            call.finish(CacheRequestOutcome.SUCCESS)
            return records.last()
        }
        val initial = observe(prompt(listOf("one"), "5m"))
        val appended = observe(prompt(listOf("one", "two"), "5m"))
        assertEquals(initial.configurationId, appended.configurationId)
        assertEquals(CacheSampleReason.ELIGIBLE, appended.reason)
        val changed = observe(prompt(listOf("one", "two", "three"), "1h"))
        assertEquals(CacheSampleReason.CONFIGURATION_CHANGED, changed.reason)
        assertNotEquals(appended.configurationId, changed.configurationId)
        assertEquals(CacheSampleReason.CACHING_DISABLED, observe(prompt(listOf("one", "two", "three"), null, false)).reason)
    }
    @Test
    fun aShortInputWithUnknownPreviousLengthRemainsAnInferredMeasuredSample() {
        call(body("one"), input = null)
        val short = call(body("one", "two"), input = 500)
        assertEquals(CacheSampleReason.ELIGIBLE, short.reason)
        assertEquals(CacheSampleConfidence.B, short.confidence)
    }

    @Test
    fun aReferenceCompletedAfterThisRequestStartedCannotBeConfirmed() {
        var tick = 0L
        val sampling = CacheSamplingTracker(nanos = { tick++ * 1_000_000_000 })
        val first = sampling.observer("s", context, 1, records::add)
            .begin(request, body("one"), PromptCacheApi.CHAT_COMPLETIONS)!!
        first.usage(UsageNormalizer.normalize(totalInputTokens = 2000, cacheReadTokens = 0))
        val content = body("one", "two")
        var complete = true
        val racing = JsonObject(object : Map<String, JsonElement> by content {
            override fun get(key: String): JsonElement? {
                if (key == "model" && complete) {
                    complete = false
                    first.finish(CacheRequestOutcome.SUCCESS)
                }
                return content[key]
            }
        })
        val second = sampling.observer("s", context, 1, records::add)
            .begin(request, racing, PromptCacheApi.CHAT_COMPLETIONS)!!
        second.usage(UsageNormalizer.normalize(totalInputTokens = 2000, cacheReadTokens = 0))
        second.finish(CacheRequestOutcome.SUCCESS)
        assertEquals(CacheSampleReason.PREFIX_UNKNOWN, records.last().reason)
        assertEquals(CacheSampleConfidence.C, records.last().confidence)
        assertNull(records.last().intervalMillis)
        assertNull(records.last().reusableInputTokens)
    }

    @Test
    fun reusableInputUsesTheConfirmedPreviousRequestInsteadOfTheGrowingCurrentInput() {
        val baseline = call(body("one"), input = 10000)
        assertNull(baseline.reusableInputTokens)
        val appended = call(body("one", "two"), input = 15000, read = 9000)
        assertEquals(10000L, appended.reusableInputTokens)
        assertEquals(15000L, appended.inputTokens)
        val changed = call(body("edited", "two"), input = 16000, read = 0)
        assertNull(changed.reusableInputTokens)
    }

    @Test
    fun reusableInputRequiresAKnownPositiveReferenceWithoutAModelMinimum() {
        call(body("one"), input = 1023)
        assertEquals(1023L, call(body("one", "two"), input = 1024).reusableInputTokens)
        assertEquals(1024L, call(body("one", "two", "three"), input = 2000).reusableInputTokens)
        call(body("one"), input = null, scope = "unknown")
        assertNull(call(body("one", "two"), input = 15000, scope = "unknown").reusableInputTokens)
    }
}
