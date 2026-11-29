package me.rerere.rikkahub.data.log

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.CacheReadAssessment

@Serializable
data class CacheDiagnosticExport(
    val schemaVersion: Int = 5,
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
)

object CacheLogExport {
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun encode(entries: List<ChatLogEntry>, versionName: String, versionCode: Int, now: Long = System.currentTimeMillis()): String {
        val selected = entries.filter {
            it is ChatLogEntry.CacheRequest || it is ChatLogEntry.RequestUsage ||
                it is ChatLogEntry.ReasoningRequest || it is ChatLogEntry.ReasoningResult
        }.sortedBy { it.timestamp }
        val requests = selected.filterIsInstance<ChatLogEntry.CacheRequest>().map { it.request }
        val ids = requests.map { it.requestId }.toSet()
        return json.encodeToString(CacheDiagnosticExport.serializer(), CacheDiagnosticExport(
            exportedAt = now,
            versionName = versionName,
            versionCode = versionCode,
            firstRecordAt = selected.firstOrNull()?.timestamp,
            lastRecordAt = selected.lastOrNull()?.timestamp,
            requestCount = requests.size,
            assessments = requests.groupingBy { it.assessment }.eachCount(),
            missingPreviousRequestIds = requests.flatMap { listOfNotNull(
                it.comparison.previousRequestId, it.successfulCacheReference?.comparison?.previousRequestId,
            ) }
                .filterNot { it in ids }.distinct(),
            stepSummaries = summarizeCacheLogs(selected),
            entries = selected,
        ))
    }
}
