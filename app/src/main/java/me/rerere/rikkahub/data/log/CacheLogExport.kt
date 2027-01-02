package me.rerere.rikkahub.data.log

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.provider.CacheReadAssessment

@Serializable
data class RuntimeLogHealth(
    val zeroCacheReadRequests: Int = 0,
    val unreportedCacheReadRequests: Int = 0,
    val inputDecreaseRequests: Int = 0,
    val missingToolNames: Int = 0,
    val missingRequiredArguments: Int = 0,
)

@Serializable
data class CacheDiagnosticExport(
    val schemaVersion: Int = 7,
    val exportedAt: Long,
    val versionName: String,
    val versionCode: Int,
    val firstRecordAt: Long?,
    val lastRecordAt: Long?,
    val requestCount: Int,
    val assessments: Map<CacheReadAssessment, Int>,
    val missingPreviousRequestIds: List<String>,
    val stepSummaries: List<CacheLogSummary>,
    val entries: List<ChatLogEntry>,
    val health: RuntimeLogHealth = RuntimeLogHealth(),
    val cacheRequestCount: Int = requestCount,
    val toolStatistics: List<ToolStatistics> = emptyList(),
    val toolCallCount: Int = toolStatistics.sumOf { it.calls },
)

object CacheLogExport {
    private val json = Json { encodeDefaults = true }
    private val withoutDefaults = Json { encodeDefaults = false }

    // Omit only empty fields that the existing reader can restore from defaults.
    // Required empty fields, explicit JSON payloads, zero and false retain their meaning.
    private fun compact(value: JsonElement, sparse: JsonElement?): JsonElement = when (value) {
        is JsonObject -> {
            val fields = sparse as? JsonObject
            JsonObject(value.filter { (key, item) ->
                val empty = item == JsonNull || item is JsonArray && item.isEmpty() ||
                    item is JsonObject && item.isEmpty()
                !empty || fields?.containsKey(key) == true
            }.mapValues { (key, item) -> compact(item, fields?.get(key)) })
        }
        is JsonArray -> JsonArray(value.mapIndexed { index, item ->
            compact(item, (sparse as? JsonArray)?.getOrNull(index))
        })
        else -> value
    }

    fun encode(
        entries: List<ChatLogEntry>, versionName: String, versionCode: Int,
        now: Long = System.currentTimeMillis(), toolStatistics: List<ToolStatistics> = emptyList(),
    ): String {
        val selected = entries.sortedBy { it.timestamp }
        val requests = selected.filterIsInstance<ChatLogEntry.CacheRequest>().map { it.request }
        val ids = requests.map { it.requestId }.toSet()
        val export = CacheDiagnosticExport(
            exportedAt = now,
            versionName = versionName,
            versionCode = versionCode,
            firstRecordAt = selected.firstOrNull()?.timestamp,
            lastRecordAt = selected.lastOrNull()?.timestamp,
            requestCount = requests.size,
            toolStatistics = toolStatistics,
            assessments = requests.groupingBy { it.assessment }.eachCount(),
            missingPreviousRequestIds = requests.flatMap { listOfNotNull(
                it.comparison.previousRequestId, it.successfulCacheReference?.comparison?.previousRequestId,
            ) }
                .filterNot { it in ids }.distinct(),
            stepSummaries = summarizeCacheLogs(selected),
            entries = selected,
            health = RuntimeLogHealth(
                zeroCacheReadRequests = requests.count { it.usage?.cacheReadReported == true && it.usage?.cacheReadTokens == 0 },
                unreportedCacheReadRequests = requests.count { it.usage?.cacheReadReported != true && (it.usage?.cacheReadTokens ?: 0) <= 0 },
                inputDecreaseRequests = requests.count { (it.usageObservation?.inputDecreaseCount ?: 0) > 0 },
                missingToolNames = selected.filterIsInstance<ChatLogEntry.ToolFailure>().count { it.toolName.isBlank() },
                missingRequiredArguments = selected.filterIsInstance<ChatLogEntry.ToolFailure>().count {
                    it.input?.stage == ToolFailureStage.VALIDATION && it.errorMessage.startsWith("缺少必填字段")
                },
            ),
        )
        val serializer = CacheDiagnosticExport.serializer()
        return compact(
            json.encodeToJsonElement(serializer, export),
            withoutDefaults.encodeToJsonElement(serializer, export),
        ).toString()
    }
}
