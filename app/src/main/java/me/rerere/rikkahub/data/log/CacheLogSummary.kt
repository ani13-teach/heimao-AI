package me.rerere.rikkahub.data.log

import kotlinx.serialization.Serializable

/** Aggregates only reported cache samples; absent counters never become measured misses. */
@Serializable
data class CacheLogSummary(
    val sessionKey: String?,
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val steps: Int,
    val usageReports: Int,
    val cacheReports: Int,
    val hitSteps: Int,
    val inputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val cacheWriteReports: Int = 0,
    val zeroReadSteps: Int = 0,
    val unreportedReadSteps: Int = 0,
    val inputDecreaseRequests: Int = 0,
    val missingToolNames: Int = 0,
    val missingRequiredArguments: Int = 0,
) {
    val cacheHitRate: Double?
        get() = if (inputTokens > 0) cacheReadTokens.toDouble() / inputTokens else null
}

fun summarizeCacheLogs(entries: List<ChatLogEntry>): List<CacheLogSummary> = entries
    .filterIsInstance<ChatLogEntry.RequestUsage>()
    .groupBy { Triple(it.sessionKey, it.providerId, it.modelId) }
    .map { (identity, requests) ->
        val samples = requests.filter { it.usageReported == true && it.cacheUsageReported == true && it.cacheReadReported != false }
        val detailed = entries.filterIsInstance<ChatLogEntry.CacheRequest>().filter {
            it.sessionKey == identity.first && it.providerId == identity.second && it.modelId == identity.third
        }
        val callIds = detailed.flatMap { it.request.tools?.responseCalls.orEmpty() }.map { it.callId }.toSet()
        val failures = entries.filterIsInstance<ChatLogEntry.ToolFailure>().filter {
            it.input?.callId in callIds && it.input?.providerId == identity.second && it.input?.modelId == identity.third
        }
        CacheLogSummary(
            sessionKey = identity.first,
            providerId = identity.second,
            providerName = requests.maxBy { it.timestamp }.providerName,
            modelId = identity.third,
            steps = requests.size,
            usageReports = requests.count { it.usageReported == true },
            cacheReports = samples.size,
            hitSteps = samples.count { it.cacheReadTokens > 0 },
            inputTokens = samples.sumOf { it.promptTokens.toLong() },
            cacheReadTokens = samples.sumOf { it.cacheReadTokens.toLong() },
            cacheWriteTokens = samples.sumOf { it.cacheWriteTokens.toLong() },
            cacheWriteReports = requests.count { it.cacheWriteReported == true || it.cacheWriteTokens > 0 },
            zeroReadSteps = samples.count { it.cacheReadTokens == 0 },
            unreportedReadSteps = requests.size - samples.size,
            inputDecreaseRequests = detailed.count { (it.request.usageObservation?.inputDecreaseCount ?: 0) > 0 },
            missingToolNames = failures.count { it.toolName.isBlank() },
            missingRequiredArguments = failures.count { it.input?.stage == ToolFailureStage.VALIDATION && it.errorMessage.startsWith("缺少必填字段") },
        )
    }
