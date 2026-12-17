package me.rerere.rikkahub.data.log

import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import me.rerere.ai.provider.*
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class CacheLogExportTest {
    private fun request(): ChatLogEntry.CacheRequest {
        var result: CacheRequestRecord? = null
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session") { result = it }
        val call = diagnostics.begin(Request.Builder().url("https://relay.example").header("Authorization", "Bearer private-key").build(),
            Json.parseToJsonElement("""{"messages":[{"role":"user","content":"private prompt"}]}""").let { it as kotlinx.serialization.json.JsonObject },
            ProviderSetting.OpenAI(), PromptCacheApi.CHAT_COMPLETIONS, TextGenerationParams(Model()))!!
        call.usage(UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 0))
        call.finish(CacheRequestOutcome.SUCCESS)
        return ChatLogEntry.CacheRequest(1000, "session", "provider", "Provider", "test", result!!)
    }

    private fun usage() = ChatLogEntry.RequestUsage(
        timestamp = 2000, modelId = "test", providerId = "provider", providerName = "Provider",
        promptTokens = 100, completionTokens = 20, cacheReadTokens = 0, cacheWriteTokens = 0,
        totalTokens = 120, usageReported = true, cacheUsageReported = true,
    )

    @Test
    fun `export roundtrips errors and requests while counting model steps once`() {
        val record = request()
        val encoded = CacheLogExport.encode(listOf(
            usage(), record, ChatLogEntry.ToolFailure(500, "tool", "Error", "private tool arguments"),
            ChatLogEntry.Crash(600, "main", "Error", "private stack trace"),
        ), "version", 123, now = 3000)
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded)
        assertEquals(7, decoded.schemaVersion)
        assertEquals(3000L, decoded.exportedAt)
        assertEquals(123, decoded.versionCode)
        assertEquals(1, decoded.requestCount)
        assertEquals(4, decoded.entries.size)
        assertEquals(500L, decoded.firstRecordAt)
        assertEquals(2000L, decoded.lastRecordAt)
        assertEquals(1, decoded.stepSummaries.single().steps)
        assertEquals(record, decoded.entries[2])
        assertEquals(1, decoded.assessments[CacheReadAssessment.NO_READ])
        for (secret in listOf("private prompt", "private-key")) assertFalse(encoded.contains(secret))
        assertTrue(encoded.contains("private tool arguments"))
        assertTrue(encoded.contains("private stack trace"))
    }

    @Test
    fun `export does not apply UI five hundred row limit and reports missing predecessors`() {
        val base = request()
        val entries = List(600) { index ->
            base.copy(timestamp = index.toLong(), request = base.request.copy(requestId = "request-$index", comparison = base.request.comparison.copy(
                baseline = false, previousRequestId = if (index == 0) "pruned-request" else "request-${index - 1}",
            )))
        }
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), CacheLogExport.encode(entries, "v", 1))
        assertEquals(600, decoded.requestCount)
        assertEquals(600, decoded.entries.size)
        assertEquals(listOf("pruned-request"), decoded.missingPreviousRequestIds)
    }

    @Test
    fun `export includes reasoning wire records and display counts with request correlation`() {
        val base = request()
        var captured: CacheRequestRecord? = null
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session") { captured = it }
        diagnostics.captureReasoning = true
        val call = diagnostics.begin(Request.Builder().url("https://relay.example").header("Authorization", "Bearer opaquecredential123").build(),
            Json.parseToJsonElement("""{"reasoning_effort":"high"}""") as kotlinx.serialization.json.JsonObject,
            ProviderSetting.OpenAI(), PromptCacheApi.CHAT_COMPLETIONS, TextGenerationParams(Model()))!!
        call.wireEvent("""{"choices":[{"delta":{"reasoning_content":"thinking opaquecredential123"}}]}""")
        call.chunks(listOf(me.rerere.ai.ui.StreamChunk.ReasoningDelta("r", "thinking")))
        call.finish(CacheRequestOutcome.SUCCESS)
        val wire = ChatLogEntry.ReasoningRequest(1500, "session", "provider", "Provider", "test", captured!!)
        val display = ChatLogEntry.ReasoningResult(2000, "session", "provider", "Provider", "test", captured!!.stepId, 1, 8, 0)
        val encoded = CacheLogExport.encode(listOf(base, wire, display), "v", 1)
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded)
        assertEquals(3, decoded.entries.size)
        assertEquals(wire, decoded.entries[1])
        assertEquals(display, decoded.entries[2])
        assertEquals(1, decoded.requestCount)
        assertFalse(encoded.contains("opaquecredential123"))
        assertTrue(encoded.contains("reasoning_content"))
        assertTrue(ChatLogLevel.ALL.allows(wire))
        assertFalse(ChatLogLevel.ERRORS_ONLY.allows(wire))
        assertFalse(ChatLogLevel.OFF.allows(display))
    }

    @Test
    fun `export preserves staged evidence and identifies missing successful references`() {
        var captured: CacheRequestRecord? = null
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session") { captured = it }
        repeat(2) {
            val call = diagnostics.begin(Request.Builder().url("https://relay.example").build(),
                Json.parseToJsonElement("""{"messages":[{"role":"user","content":"private prompt"}]}""") as kotlinx.serialization.json.JsonObject,
                ProviderSetting.Claude(), PromptCacheApi.CLAUDE, TextGenerationParams(Model()))!!
            call.wireEvent("""{"type":"message_start","message":{"model":"returned-model","usage":{"input_tokens":10,"cache_read_input_tokens":60,"cache_creation_input_tokens":30}}}""", "message_start")
            call.usage(UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 60, cacheWriteTokens = 30))
            call.finish(CacheRequestOutcome.SUCCESS)
        }
        val request = requireNotNull(captured)
        val referenceId = request.successfulCacheReference!!.comparison.previousRequestId!!
        val entry = ChatLogEntry.CacheRequest(1000, "session", "provider", "Provider", "test",
            request.copy(comparison = request.comparison.copy(previousRequestId = "missing-adjacent")))
        val encoded = CacheLogExport.encode(listOf(entry), "v", 1)
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded)
        assertEquals(listOf("missing-adjacent", referenceId), decoded.missingPreviousRequestIds)
        assertEquals(entry, decoded.entries.single())
        assertEquals(1, decoded.requestCount)
        assertEquals(1, decoded.assessments[CacheReadAssessment.HIT])
        assertFalse(encoded.contains("private prompt"))
        assertTrue(encoded.contains("returned-model"))
        assertTrue(encoded.contains("MESSAGE_START"))
    }

    @Test
    fun `export preserves per request tool and assistant snapshots`() {
        val base = request()
        val tools = CacheToolTrace(
            definitions = listOf(CacheToolEntry("tools[0]", "DEFINITION", "lookup", payloadBytes = 120)),
            history = listOf(CacheToolEntry("messages[1]", "RESULT", callId = "call-1", payloadBytes = 300, contentChanged = true)),
            responseCalls = listOf(CacheResponseToolCall("call-2", "lookup", 50, true)),
            definitionCount = 1, historyCount = 1, responseCallCount = 1,
        )
        val assistant = CacheAssistantContext("assistant", "conversation", kotlinx.serialization.json.buildJsonObject {
            put("enableMemory", kotlinx.serialization.json.JsonPrimitive(true))
        })
        val entry = base.copy(request = base.request.copy(tools = tools, assistantContext = assistant))
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), CacheLogExport.encode(listOf(entry), "v", 1))
        assertEquals(entry, decoded.entries.single())
        assertEquals(1, decoded.requestCount)
        assertEquals(7, decoded.schemaVersion)
    }

    @Test
    fun `compact export omits optional empty defaults and preserves diagnostic values`() {
        val payload = buildJsonObject {
            put("explicitNull", JsonNull)
            put("emptyList", JsonArray(emptyList()))
            put("emptyObject", JsonObject(emptyMap()))
            put("zero", 0)
            put("disabled", false)
        }
        val base = request()
        val entry = base.copy(request = base.request.copy(
            durationMillis = 0,
            assistantContext = CacheAssistantContext("assistant", "conversation", payload),
            tools = CacheToolTrace(
                definitions = emptyList(), history = emptyList(), definitionCount = 0, historyCount = 0,
                effectiveParameters = payload,
            ),
        ))
        val encoded = CacheLogExport.encode(listOf(entry), "v", 1, now = 3000)
        val root = Json.parseToJsonElement(encoded).jsonObject
        val wire = root.getValue("entries").jsonArray.single().jsonObject.getValue("request").jsonObject
        assertFalse(encoded.contains('\n'))
        assertEquals(JsonPrimitive(7), root["schemaVersion"])
        assertEquals(JsonPrimitive(0), wire["durationMillis"])
        assertEquals(JsonNull, wire["errorType"])
        assertFalse(wire.containsKey("reasoning"))
        assertFalse(wire.getValue("usage").jsonObject.containsKey("provider"))
        val tools = wire.getValue("tools").jsonObject
        assertFalse(tools.containsKey("responseCalls"))
        assertFalse(tools.containsKey("requestedParameters"))
        assertEquals(JsonPrimitive(false), tools["truncated"])
        assertEquals(JsonPrimitive(0), tools["responseCallCount"])
        assertEquals(JsonArray(emptyList()), tools["definitions"])
        assertEquals(payload, tools["effectiveParameters"])
        assertEquals(payload, wire.getValue("assistantContext").jsonObject["settings"])
        assertEquals(listOf(entry), Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded).entries)
    }

    @Test
    fun `compact and legacy formatted exports decode to identical records`() {
        val entries = listOf(request(), usage(), ChatLogEntry.ToolFailure(2500, "lookup", "Error", "line 1\nline 2"))
        val encoded = CacheLogExport.encode(entries, "v", 1, now = 3000)
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded)
        val legacy = Json { prettyPrint = true; encodeDefaults = true }
            .encodeToString(CacheDiagnosticExport.serializer(), decoded)
        assertTrue(encoded.length * 2 < legacy.length)
        assertEquals(decoded, Json.decodeFromString(CacheDiagnosticExport.serializer(), legacy))
        assertEquals(decoded, Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded))
        assertEquals(entries, decoded.entries)
    }

    @Test
    fun `empty export and legacy usage records remain readable`() {
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), CacheLogExport.encode(emptyList(), "v", 1))
        assertEquals(0, decoded.requestCount)
        assertNull(decoded.firstRecordAt)
        assertTrue(decoded.entries.isEmpty())
        val old = usage().copy(usageReported = null, cacheUsageReported = null)
        val legacy = Json.decodeFromString(CacheDiagnosticExport.serializer(), CacheLogExport.encode(listOf(old), "v", 1))
        assertEquals(old, legacy.entries.single())
        assertEquals(0, legacy.stepSummaries.single().cacheReports)
    }
}
