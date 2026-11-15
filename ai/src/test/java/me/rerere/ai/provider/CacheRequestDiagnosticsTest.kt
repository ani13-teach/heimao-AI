package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import me.rerere.ai.ui.StreamChunk
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test

class CacheRequestDiagnosticsTest {
    private val provider = ProviderSetting.OpenAI(baseUrl = "https://relay.example/v1")
    private val params = TextGenerationParams(Model(modelId = "test"))
    private val zero = UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 0)
    private fun body(text: String = "private prompt", extra: String = ""): JsonObject = buildJsonObject {
        put("model", "test")
        put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", text) }) })
        if (extra.isNotEmpty()) put("private-custom-key", extra)
    }
    private fun request(key: String = "private-key", route: String = "private-route") = Request.Builder()
        .url("https://relay.example/v1/chat/completions?private=query-value")
        .header("Authorization", "Bearer $key").header("x-session-id", route).build()

    private fun record(diagnostics: CacheRequestDiagnostics, value: JsonObject = body(), req: Request = request(),
                       usage: me.rerere.ai.core.TokenUsage? = zero, p: TextGenerationParams = params) {
        val call = diagnostics.begin(req, value, provider, PromptCacheApi.CHAT_COMPLETIONS, p)!!
        call.usage(usage)
        call.finish(CacheRequestOutcome.SUCCESS)
    }

    @Test
    fun `read results are independent of baseline and prompt changes`() {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session", records::add)
        record(diagnostics)
        record(diagnostics)
        record(diagnostics, body("rewritten"))
        record(diagnostics, body("rewritten"), usage = UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 50))
        assertEquals(listOf(CacheReadAssessment.NO_READ, CacheReadAssessment.NO_READ,
            CacheReadAssessment.NO_READ, CacheReadAssessment.HIT), records.map { it.assessment })
        assertFalse(records[1].comparison.requestChanged!!)
        assertEquals(records[0].requestId, records[1].comparison.previousRequestId)
        assertTrue(records[2].comparison.firstChangedPath!!.contains("content"))
        assertTrue(records[2].comparison.commonPrefixItems!! > 0)
        assertEquals(listOf(1, 2, 3, 4), records.map { it.requestIndex })
    }

    @Test
    fun `canonical key order is stable but array order and all custom options are compared`() {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s", records::add)
        val original = body()
        record(diagnostics, original)
        record(diagnostics, JsonObject(original.entries.reversed().associate { it.toPair() }))
        assertEquals(CacheReadAssessment.NO_READ, records.last().assessment)
        record(diagnostics, body(extra = "private option"))
        assertEquals(CacheReadAssessment.NO_READ, records.last().assessment)
        assertFalse(records.last().comparison.promptChanged!!)
        assertTrue(records.last().comparison.configurationChanged!!)
        val array = buildJsonObject { put("messages", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))) }
        record(diagnostics, array)
        record(diagnostics, buildJsonObject { put("messages", JsonArray(array["messages"]!!.jsonArray.reversed())) })
        assertTrue(records.last().comparison.promptChanged!!)
    }

    @Test
    fun `credential and actual affinity changes do not become unchanged misses`() {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s", records::add)
        record(diagnostics)
        record(diagnostics, req = request(key = "different"))
        assertTrue(records.last().comparison.credentialChanged!!)
        assertFalse(records.last().comparison.routingChanged!!)
        assertEquals(CacheReadAssessment.NO_READ, records.last().assessment)
        record(diagnostics, req = request(key = "different", route = "different-route"))
        assertTrue(records.last().comparison.routingChanged!!)
        assertFalse(records.last().comparison.credentialChanged!!)
        assertEquals(listOf("x-session-id"), records.last().policy.affinityHeadersSent)
        assertNotEquals(records[0].comparison.credentialAlias, records[1].comparison.credentialAlias)
        assertEquals(records[1].comparison.credentialAlias, records[2].comparison.credentialAlias)
        assertNotEquals(records[1].comparison.routingAlias, records[2].comparison.routingAlias)
        record(diagnostics)
        assertEquals(records[0].comparison.credentialAlias, records.last().comparison.credentialAlias)
    }

    @Test
    fun `absent counters and write only counters never become measured read zeros`() {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s", records::add)
        record(diagnostics, usage = null)
        record(diagnostics, usage = UsageNormalizer.normalize(totalInputTokens = 100))
        record(diagnostics, usage = UsageNormalizer.normalize(totalInputTokens = 100, cacheWriteTokens = 100))
        record(diagnostics)
        assertEquals(listOf(CacheReadAssessment.USAGE_NOT_REPORTED, CacheReadAssessment.CACHE_USAGE_NOT_REPORTED,
            CacheReadAssessment.CACHE_READ_NOT_REPORTED, CacheReadAssessment.NO_READ), records.map { it.assessment })
    }

    @Test
    fun `stream evidence is retained failure and cancellation are not misses and finish is idempotent`() = runBlocking {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s", records::add)
        val call = diagnostics.begin(request(), body(), provider, PromptCacheApi.CHAT_COMPLETIONS, params)!!
        call.chunks(listOf(StreamChunk.Usage(UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 50))))
        call.chunks(listOf(StreamChunk.Usage(UsageNormalizer.normalize(totalInputTokens = null, completionTokens = 20))))
        call.finish(CacheRequestOutcome.SUCCESS)
        call.finish(CacheRequestOutcome.CANCELLED)
        assertEquals(1, records.size)
        assertEquals(CacheReadAssessment.HIT, records.single().assessment)
        assertEquals(true, records.single().usage!!.cacheReadReported)
        assertEquals(50, records.single().usage!!.cacheReadTokens)
        for (error in listOf(IOException("private error text"), CancellationException("cancelled"))) {
            val failing = diagnostics.begin(request(), body(), provider, PromptCacheApi.CHAT_COMPLETIONS, params)!!
            assertSame(error, runCatching { failing.observe<Unit> { throw error } }.exceptionOrNull())
        }
        assertEquals(CacheReadAssessment.REQUEST_FAILED, records[1].assessment)
        assertEquals(CacheReadAssessment.REQUEST_CANCELLED, records[2].assessment)
    }

    @Test
    fun `process-local tracker eviction clearing session and API changes reset baseline`() {
        val records = mutableListOf<CacheRequestRecord>()
        val tracker = CacheWireTracker(1)
        val one = CacheRequestDiagnostics(tracker, "one", records::add)
        val two = CacheRequestDiagnostics(tracker, "two", records::add)
        record(one); record(two); record(one)
        tracker.clear(); record(one)
        assertTrue(records.all { it.comparison.baseline })
        assertEquals(4, records.size)
        assertNotEquals(records[0].stepId, records[1].stepId)
    }

    @Test
    fun `exported record contains no content keys credentials routing values errors or digests`() {
        val records = mutableListOf<CacheRequestRecord>()
        val tracker = CacheWireTracker()
        val diagnostics = CacheRequestDiagnostics(tracker, "s", records::add)
        val value = buildJsonObject {
            put("messages", buildJsonArray { add(buildJsonObject { put("sensitive-object-key", "private prompt") }) })
        }
        val call = diagnostics.begin(request(), value, provider, PromptCacheApi.CHAT_COMPLETIONS, params)!!
        call.response(Response.Builder().request(request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("x-request-id", "req_123").build())
        call.finish(CacheRequestOutcome.FAILED, IOException("private error text"))
        val stored = Json.encodeToString(CacheRequestRecord.serializer(), records.single())
        for (secret in listOf("private prompt", "private-key", "private-route", "query-value", "sensitive-object-key", "private error text", tracker.digest("private prompt"))) {
            assertFalse(secret, stored.contains(secret))
        }
        assertEquals("req_123", records.single().serverRequestId)
    }

    @Test
    fun `long prompts cap prefix state without losing whole prompt equality`() {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s", records::add)
        fun longBody(tail: String) = buildJsonObject {
            put("messages", JsonArray(List(5000) { JsonPrimitive(if (it == 4999) tail else "text-$it") }))
        }
        record(diagnostics, longBody("one")); record(diagnostics, longBody("two"))
        assertTrue(records.last().comparison.prefixComparisonTruncated)
        assertTrue(records.last().comparison.promptItems <= 4097)
        assertTrue(records.last().comparison.promptChanged!!)
    }

    @Test
    fun `actual custom Claude cache controls and skip policy are visible without caller values`() {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s", records::add)
        val value = buildJsonObject { put("system", buildJsonArray { add(buildJsonObject {
            put("type", "text"); put("text", "private prompt")
            put("cache_control", buildJsonObject { put("type", "ephemeral"); put("ttl", "1h") })
        }) }) }
        val p = params.copy(customBody = listOf(CustomBody("system", value["system"]!!)))
        val call = diagnostics.begin(request(), value, ProviderSetting.Claude(promptCaching = true), PromptCacheApi.CLAUDE, p)!!
        call.finish(CacheRequestOutcome.SUCCESS)
        assertEquals("CUSTOM_LAYOUT_SKIPPED", records.single().policy.automaticBoundaryStatus)
        assertEquals(listOf("1h"), records.single().policy.actualCacheTtls)
        assertEquals(listOf("system[0].cache_control"), records.single().policy.cacheControlPaths)
    }

    @Test
    fun `cache controls after the prefix limit are still captured`() {
        val records = mutableListOf<CacheRequestRecord>()
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s", records::add)
        val value = buildJsonObject {
            put("messages", buildJsonArray {
                repeat(5000) { add(buildJsonObject { put("content", "text") }) }
                add(buildJsonObject { put("content", buildJsonArray { add(buildJsonObject {
                    put("type", "text"); put("text", "tail")
                    put("cache_control", buildJsonObject { put("type", "ephemeral") })
                }) }) })
            })
        }
        diagnostics.begin(request(), value, ProviderSetting.Claude(promptCaching = true),
            PromptCacheApi.CLAUDE, params)!!.finish(CacheRequestOutcome.SUCCESS)
        assertTrue(records.single().comparison.prefixComparisonTruncated)
        assertEquals(listOf("messages[5000].content[0].cache_control"), records.single().policy.cacheControlPaths)
        assertEquals("APPLIED", records.single().policy.automaticBoundaryStatus)
    }

    @Test
    fun `broken reporting cannot break generation`() = runBlocking {
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s") { error("logger unavailable") }
        val call = diagnostics.begin(request(), body(), provider, PromptCacheApi.CHAT_COMPLETIONS, params)!!
        assertEquals("ok", call.observe { "ok" })
        val encoded = Json.encodeToString(TextGenerationParams.serializer(), params.copy(cacheDiagnostics = diagnostics))
        assertFalse(encoded.contains("cacheDiagnostics"))
        assertFalse(encoded.contains("cacheAttempt"))
    }
}
