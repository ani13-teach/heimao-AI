package me.rerere.ai.provider

import kotlinx.serialization.json.*
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageNormalizer
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class CacheDiagnosticEvidenceTest {
    private val records = mutableListOf<CacheRequestRecord>()
    private val tracker = CacheWireTracker()
    private val diagnostics = CacheRequestDiagnostics(tracker, "session", records::add)
    private val provider = ProviderSetting.Claude(promptCaching = true)
    private val params = TextGenerationParams(Model(modelId = "requested-model"))
    private val control = buildJsonObject { put("type", "ephemeral") }
    private val cached = UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 60, cacheWriteTokens = 30)

    private fun text(text: String, cached: Boolean = false) = buildJsonObject {
        put("type", "text"); put("text", text)
        if (cached) put("cache_control", control)
    }

    private fun body(vararg content: JsonObject) = buildJsonObject {
        put("system", buildJsonArray { add(text("private system", true)) })
        put("messages", buildJsonArray { add(buildJsonObject {
            put("role", "user"); put("content", JsonArray(content.toList()))
        }) })
    }

    private fun begin(value: JsonObject = body(text("private prompt", true)), key: String = "private-key") = diagnostics.begin(
        Request.Builder().url("https://relay.example/v1/messages").header("x-api-key", key).build(),
        value, provider, PromptCacheApi.CLAUDE, params,
    )!!

    private fun finish(call: CacheRequestCall, outcome: CacheRequestOutcome = CacheRequestOutcome.SUCCESS, usage: TokenUsage? = cached) {
        call.usage(usage)
        call.finish(outcome)
    }

    @Test
    fun `moving only protocol markers does not change content or its first change path`() {
        finish(begin(body(text("one", true), text("two"))))
        finish(begin(body(text("one"), text("two", true))))
        val comparison = records.last().comparison
        assertEquals(true, comparison.promptChanged)
        assertEquals(false, comparison.promptContentChanged)
        assertEquals(true, comparison.cacheControlChanged)
        assertNull(comparison.firstChangedPath)
        assertTrue(comparison.previousCacheBoundaries.none { it.prefixChanged })
        assertEquals(comparison.previousPromptItems, comparison.commonPrefixItems)
    }

    @Test
    fun `appending and moving marker identifies new content instead of removed marker`() {
        finish(begin(body(text("one", true))))
        finish(begin(body(text("one"), text("two", true))))
        val comparison = records.last().comparison
        assertEquals(true, comparison.promptContentChanged)
        assertEquals(true, comparison.cacheControlChanged)
        val path = requireNotNull(comparison.firstChangedPath)
        assertTrue(path, path.startsWith("messages[0].content[1]"))
        assertTrue(comparison.previousCacheBoundaries.none { it.prefixChanged })
    }

    @Test
    fun `caller data named cache control is content and is never stripped recursively`() {
        fun tool(value: String) = buildJsonObject {
            put("type", "tool_use"); put("id", "tool-1"); put("name", "test")
            put("input", buildJsonObject { put("cache_control", value) })
            put("cache_control", control)
        }
        finish(begin(body(tool("private one"))))
        finish(begin(body(tool("private two"))))
        assertEquals(true, records.last().comparison.promptContentChanged)
        assertEquals(false, records.last().comparison.cacheControlChanged)
        assertTrue(records.last().comparison.previousCacheBoundaries.last().prefixChanged)
    }

    @Test
    fun `success reference skips failures cancellation and requests without positive cache evidence`() {
        finish(begin())
        val success = records.single()
        finish(begin(), CacheRequestOutcome.FAILED)
        val failure = records.last()
        finish(begin(), CacheRequestOutcome.CANCELLED)
        finish(begin(), usage = UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 0))
        finish(begin(), usage = null)
        finish(begin())
        val latest = records.last()
        val reference = latest.successfulCacheReference!!
        assertEquals(success.requestId, reference.comparison.previousRequestId)
        assertEquals(success.requestId, failure.successfulCacheReference!!.comparison.previousRequestId)
        assertNotEquals(success.requestId, latest.comparison.previousRequestId)
        assertEquals(success.startedAt + success.durationMillis, reference.completedAt)
        assertEquals((latest.startedAt - reference.completedAt).coerceAtLeast(0), reference.elapsedSinceCompletionMillis)
        assertEquals(false, reference.comparison.promptContentChanged)
        assertTrue(reference.comparison.previousCacheBoundaries.none { it.prefixChanged })
        assertEquals(60, reference.cacheReadTokens)
        assertEquals(30, reference.cacheWriteTokens)
        finish(begin())
        assertEquals(latest.requestId, records.last().successfulCacheReference!!.comparison.previousRequestId)
    }

    @Test
    fun `success references are credential scoped and write only reports qualify`() {
        finish(begin(key = "key-one"), usage = UsageNormalizer.normalize(totalInputTokens = 100, cacheWriteTokens = 100))
        val first = records.single()
        finish(begin(key = "key-two"))
        assertNull(records.last().successfulCacheReference)
        finish(begin(key = "key-one"))
        assertEquals(first.requestId, records.last().successfulCacheReference!!.comparison.previousRequestId)
        assertEquals(false, records.last().successfulCacheReference!!.comparison.credentialChanged)
        assertEquals(true, records.last().comparison.credentialChanged)
    }

    @Test
    fun `clear prevents an in flight request from restoring old references`() {
        val pending = begin()
        tracker.clear()
        finish(pending)
        finish(begin())
        assertTrue(records.last().comparison.baseline)
        assertNull(records.last().successfulCacheReference)
    }

    @Test
    fun `success reference state is bounded and slow older completions do not replace newer evidence`() {
        val bounded = CacheWireTracker(1)
        fun snapshot(id: String, time: Long) = CacheWireSnapshot(id, time, "body", "prompt", "config", "credential",
            "routing", emptyList(), emptyMap(), false, "content", null)
        val old = bounded.observe("one", snapshot("old", 1))
        val newer = bounded.observe("one", snapshot("newer", 2))
        bounded.complete("one", newer, CacheRequestOutcome.SUCCESS, cached, 3)
        bounded.complete("one", old, CacheRequestOutcome.SUCCESS, cached, 4)
        val next = bounded.observe("one", snapshot("next", 5))
        assertEquals("newer", next.successfulCacheReference!!.comparison.previousRequestId)
        val other = bounded.observe("two", snapshot("other", 6))
        bounded.complete("two", other, CacheRequestOutcome.SUCCESS, cached, 7)
        assertNull(bounded.observe("one", snapshot("last", 8)).successfulCacheReference)
    }

    @Test
    fun `raw start and delta counters remain distinct when final merged read becomes zero`() {
        val call = begin()
        call.wireEvent("""{"type":"message_start","message":{"model":"returned-model","content":[{"text":"private response"}],"usage":{"input_tokens":10,"output_tokens":0,"cache_read_input_tokens":60,"cache_creation_input_tokens":30}}}""", "message_start")
        call.usage(cached)
        call.wireEvent("""{"type":"message_delta","usage":{"output_tokens":20,"cache_read_input_tokens":0}}""", "message_delta")
        call.usage(UsageNormalizer.normalize(totalInputTokens = null, completionTokens = 20, cacheReadTokens = 0))
        call.finish(CacheRequestOutcome.SUCCESS)
        val record = records.single()
        assertEquals("returned-model", record.responseModel)
        assertEquals(0, record.usage!!.cacheReadTokens)
        assertEquals(listOf("MESSAGE_START", "MESSAGE_DELTA"), record.usageEvents.map { it.source })
        assertEquals(listOf(60, 0), record.usageEvents.map { it.cacheReadTokens })
        assertEquals(listOf(30, null), record.usageEvents.map { it.cacheWriteTokens })
        assertEquals(listOf(10, null), record.usageEvents.map { it.inputTokens })
        assertEquals(2, record.usageEventCount)
        assertFalse(record.usageEventsTruncated)
        assertTrue(record.usageEvents.zipWithNext().all { (a, b) -> a.elapsedMillis <= b.elapsedMillis })
        assertFalse(Json.encodeToString(CacheRequestRecord.serializer(), record).contains("private response"))
    }

    @Test
    fun `event evidence keeps first and last reports when capped and survives failure`() {
        val call = begin()
        val count = 100
        repeat(count) { index -> call.wireEvent("""{"usage":{"input_tokens":$index}}""") }
        call.finish(CacheRequestOutcome.FAILED)
        val record = records.single()
        assertEquals(count, record.usageEventCount)
        assertEquals(64, record.usageEvents.size)
        assertTrue(record.usageEventsTruncated)
        assertEquals((1..32).toList() + ((count - 31)..count).toList(), record.usageEvents.map { it.sequence })
        call.wireEvent("""{"usage":{"input_tokens":1000}}""")
        call.finish(CacheRequestOutcome.SUCCESS)
        assertEquals(1, records.size)
        assertEquals(CacheRequestOutcome.FAILED, record.outcome)
    }

    @Test
    fun `malformed events arbitrary strings and credentials are not exported or allowed to break logging`() {
        val call = begin()
        call.wireEvent("not json private body", "private-event")
        call.wireEvent("""{"model":"private-key","usage":{"input_tokens":12,"arbitrary":"private usage"},"content":"private response"}""", "private-event")
        call.wireEvent("""{"model":"too long ${"m".repeat(201)}","usage":{"cache_read_input_tokens":"not a number"}}""")
        call.finish(CacheRequestOutcome.SUCCESS)
        val record = records.single()
        assertNull(record.responseModel)
        assertEquals(1, record.usageEvents.size)
        assertEquals("USAGE_EVENT", record.usageEvents.single().source)
        val stored = Json.encodeToString(CacheRequestRecord.serializer(), record)
        for (secret in listOf("private-key", "private-event", "private response", "private usage", "private body", "private prompt")) {
            assertFalse(secret, stored.contains(secret))
        }
    }

    @Test
    fun `all APIs retain raw counters without normalizing or mixing response events`() {
        val examples = mapOf(
            PromptCacheApi.CLAUDE to """{"model":"returned-model","usage":{"input_tokens":10,"output_tokens":2,"cache_read_input_tokens":40,"cache_creation_input_tokens":50}}""",
            PromptCacheApi.CHAT_COMPLETIONS to """{"model":"returned-model","usage":{"prompt_tokens":100,"completion_tokens":2,"prompt_tokens_details":{"cached_tokens":40}}}""",
            PromptCacheApi.RESPONSES to """{"type":"response.completed","response":{"model":"returned-model","usage":{"input_tokens":100,"output_tokens":2,"input_tokens_details":{"cached_tokens":40}}}}""",
            PromptCacheApi.GEMINI to """{"modelVersion":"returned-model","usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":2,"cachedContentTokenCount":40}}""",
        )
        for ((api, data) in examples) {
            val evidence = CacheUsageEvidence(api, emptyList())
            evidence.wire(data, null)
            assertEquals(api.name, "returned-model", evidence.responseModel)
            val event = evidence.events().single()
            assertEquals(40, event.cacheReadTokens)
            assertEquals(if (api == PromptCacheApi.CLAUDE) 10 else 100, event.inputTokens)
            assertEquals(2, event.outputTokens)
            assertEquals(if (api == PromptCacheApi.CLAUDE) 50 else null, event.cacheWriteTokens)
        }
    }

    @Test
    fun `legacy records decode without evidence and content comparison fields`() {
        finish(begin())
        val encoded = Json.encodeToJsonElement(CacheRequestRecord.serializer(), records.single()).jsonObject
        val legacy = JsonObject(encoded - setOf("successfulCacheReference", "responseModel", "usageEvents", "usageEventCount", "usageEventsTruncated") +
            ("comparison" to JsonObject(encoded["comparison"]!!.jsonObject - setOf("promptContentChanged", "cacheControlChanged"))))
        val decoded = Json.decodeFromJsonElement(CacheRequestRecord.serializer(), legacy)
        assertNull(decoded.successfulCacheReference)
        assertNull(decoded.responseModel)
        assertTrue(decoded.usageEvents.isEmpty())
        assertNull(decoded.comparison.promptContentChanged)
        assertNull(decoded.comparison.cacheControlChanged)
    }
}
