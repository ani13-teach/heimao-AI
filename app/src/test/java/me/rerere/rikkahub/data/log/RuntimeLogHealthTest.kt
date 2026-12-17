package me.rerere.rikkahub.data.log

import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import me.rerere.ai.provider.*
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class RuntimeLogHealthTest {
    private fun detailed(): ChatLogEntry.CacheRequest {
        var record: CacheRequestRecord? = null
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s") { record = it }
        val call = diagnostics.begin(Request.Builder().url("https://relay.example").build(),
            Json.parseToJsonElement("""{"contents":[{"role":"user","parts":[{"text":"private-prompt"}]}]}""").jsonObject,
            ProviderSetting.Google(), PromptCacheApi.GEMINI, TextGenerationParams(Model()))!!
        call.wireEvent("""{"usageMetadata":{"promptTokenCount":15964,"cachedContentTokenCount":0}}""")
        call.wireEvent("""{"usageMetadata":{"promptTokenCount":710,"cachedContentTokenCount":0}}""")
        call.usage(UsageNormalizer.normalize(totalInputTokens = 710, cacheReadTokens = 0))
        call.finish(CacheRequestOutcome.SUCCESS)
        return ChatLogEntry.CacheRequest(1000, "s", "p", "Provider", "model", record!!)
    }

    @Test fun exportSummarizesAnomaliesAndKeepsRawEventsWithoutCountingThemAsRequests() {
        val request = detailed()
        val usage = ChatLogEntry.RequestUsage(2000, "model", "p", "Provider", 710, 0, 0, 0, 710,
            sessionKey = "s", usageReported = true, cacheUsageReported = true,
            stepId = request.request.stepId, cacheReadReported = true, cacheWriteReported = false)
        val failedInput = ToolCallInput("{}", stage = ToolFailureStage.VALIDATION)
        val entries = listOf(request, usage,
            ChatLogEntry.ToolFailure(2100, "", "Error", "unknown tool", input = failedInput),
            ChatLogEntry.ToolFailure(2200, "search", "Error", "缺少必填字段 参数.query", input = failedInput))
        val encoded = CacheLogExport.encode(entries, "test", 1)
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded)
        assertEquals(1, decoded.requestCount)
        assertEquals(1, decoded.health.inputDecreaseRequests)
        assertEquals(1, decoded.health.zeroCacheReadRequests)
        assertEquals(0, decoded.health.unreportedCacheReadRequests)
        assertEquals(1, decoded.health.missingToolNames)
        assertEquals(1, decoded.health.missingRequiredArguments)
        assertEquals(1, decoded.stepSummaries.single().steps)
        assertEquals(0, decoded.stepSummaries.single().cacheWriteReports)
        assertEquals(1, decoded.stepSummaries.single().zeroReadSteps)
        assertEquals(1, decoded.stepSummaries.single().inputDecreaseRequests)
        assertEquals(entries, decoded.entries)
        assertFalse(encoded.contains("private-prompt"))
    }

    @Test fun versionSixLogsRemainReadableWhenNewFieldsAreAbsent() {
        val encoded = CacheLogExport.encode(listOf(detailed()), "test", 1)
        fun legacy(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.filterKeys { it !in setOf("health", "usageObservation", "toolWireEvents", "toolWireEventCount", "toolWireEventsTruncated", "cacheWriteReported", "parameterSchema", "wireSequences") }.mapValues { legacy(it.value) })
            is JsonArray -> JsonArray(value.map { legacy(it) })
            else -> value
        }
        val old = JsonObject(legacy(Json.parseToJsonElement(encoded)).jsonObject + ("schemaVersion" to JsonPrimitive(6)))
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), old.toString())
        assertEquals(6, decoded.schemaVersion)
        val request = (decoded.entries.single() as ChatLogEntry.CacheRequest).request
        assertNull(request.usageObservation)
        assertNull(request.usage?.cacheWriteReported)
        assertEquals(2, request.usageEvents.size)
    }
}
