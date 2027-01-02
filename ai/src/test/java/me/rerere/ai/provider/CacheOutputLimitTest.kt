package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.UsageNormalizer
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class CacheOutputLimitTest {
    private val tracker = CacheSamplingTracker()
    private val context = CacheSamplingContext("session", CacheSampleKind.CHAT, continuous = true)
    private val request = Request.Builder().url("https://relay.example/generate").build()

    private fun sample(api: PromptCacheApi, body: String, input: Int = 2000): CacheSample {
        lateinit var sample: CacheSample
        val observer = tracker.observer("provider:model", context, 1) { sample = it }
        val call = observer.begin(request, Json.parseToJsonElement(body).jsonObject, api)!!
        call.usage(UsageNormalizer.normalize(totalInputTokens = input, cacheReadTokens = 1500))
        call.finish(CacheRequestOutcome.SUCCESS)
        return sample
    }

    private fun assertReuse(api: PromptCacheApi, before: String, after: String) {
        assertEquals(CacheSampleReason.BASELINE, sample(api, before).reason)
        val next = sample(api, after, input = 2500)
        assertTrue(next.candidate)
        assertEquals(CacheSampleReason.ELIGIBLE, next.reason)
        assertEquals(CacheSampleConfidence.A, next.confidence)
        assertEquals(2000L, next.reusableInputTokens)
        assertEquals(1500L, next.cacheTokens)
    }

    @Test
    fun chatAllowsSwitchingOutputLimitFields() = assertReuse(
        PromptCacheApi.CHAT_COMPLETIONS,
        """{"messages":["one"],"max_tokens":4096}""",
        """{"messages":["one","two"],"max_completion_tokens":2048}""",
    )

    @Test
    fun responsesAllowsReducingTheLimitOnSuccessiveRequests() {
        val api = PromptCacheApi.RESPONSES
        assertReuse(api,
            """{"input":["one"],"max_output_tokens":4096}""",
            """{"input":["one","two"],"max_output_tokens":2048}""",
        )
        val next = sample(api, """{"input":["one","two","three"],"max_output_tokens":1024}""", input = 3000)
        assertEquals(CacheSampleReason.ELIGIBLE, next.reason)
        assertEquals(2500L, next.reusableInputTokens)
    }

    @Test
    fun claudeAllowsIncreasingTheLimitWithCachingEnabled() = assertReuse(
        PromptCacheApi.CLAUDE,
        """{"messages":["one"],"cache_control":{"type":"ephemeral"},"max_tokens":1024}""",
        """{"messages":["one","two"],"cache_control":{"type":"ephemeral"},"max_tokens":4096}""",
    )

    @Test
    fun geminiIgnoresOnlyTheOutputLimitWithinGenerationConfig() {
        val api = PromptCacheApi.GEMINI
        assertReuse(api,
            """{"contents":["one"],"generationConfig":{"temperature":0.5,"maxOutputTokens":4096}}""",
            """{"contents":["one","two"],"generationConfig":{"temperature":0.5}}""",
        )
        val changed = sample(api, """{"contents":["one","two"],"generationConfig":{"temperature":0.7}}""")
        assertEquals(CacheSampleReason.CONFIGURATION_CHANGED, changed.reason)
        assertNull(changed.reusableInputTokens)
    }

    @Test
    fun geminiAllowsAddingALimitToAnOtherwiseAbsentConfig() = assertReuse(
        PromptCacheApi.GEMINI,
        """{"contents":["one"]}""",
        """{"contents":["one","two"],"generationConfig":{"maxOutputTokens":2048}}""",
    )

    @Test
    fun toolSchemaAndHistoryStillCompareFieldsNamedLikeOutputLimits() {
        val api = PromptCacheApi.CHAT_COMPLETIONS
        sample(api, """{"messages":["one"],"tools":[{"properties":{"max_tokens":{"type":"string"}}}]}""")
        val schema = sample(api, """{"messages":["one"],"tools":[{"properties":{"max_tokens":{"type":"integer"}}}]}""")
        assertEquals(CacheSampleReason.CONFIGURATION_CHANGED, schema.reason)
        val responses = PromptCacheApi.RESPONSES
        sample(responses, """{"input":[{"max_output_tokens":10}],"max_output_tokens":4096}""")
        val edited = sample(responses, """{"input":[{"max_output_tokens":20}],"max_output_tokens":2048}""")
        assertEquals(CacheSampleReason.PREFIX_CHANGED, edited.reason)
        assertNull(edited.reusableInputTokens)
    }
}
