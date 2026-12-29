package me.rerere.rikkahub.data.usage

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting

@Entity(tableName = "token_usage", indices = [Index("startedAt")])
data class TokenUsageRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startedAt: Long,
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val modelName: String,
    val apiModelId: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheTokens: Long,
    val totalTokens: Long,
    val usageReported: Boolean,
    val cacheReadReported: Boolean,
    val firstTokenMs: Long?,
)

fun tokenUsageRecord(
    provider: ProviderSetting,
    model: Model,
    startedAt: Long,
    usage: TokenUsage?,
    firstTokenMs: Long?,
): TokenUsageRecord {
    val input = usage?.promptTokens?.toLong()?.coerceAtLeast(0) ?: 0
    val output = usage?.completionTokens?.toLong()?.coerceAtLeast(0) ?: 0
    val cache = maxOf(usage?.cacheReadTokens ?: 0, usage?.cachedTokens ?: 0).toLong().coerceAtLeast(0)
    return TokenUsageRecord(
        startedAt = startedAt,
        providerId = provider.id.toString(),
        providerName = provider.name,
        modelId = model.id.toString(),
        modelName = model.displayName.ifBlank { model.modelId },
        apiModelId = model.modelId,
        inputTokens = input,
        outputTokens = output,
        cacheTokens = cache,
        totalTokens = usage?.totalTokens?.toLong()?.takeIf { it > 0 } ?: (input + output),
        usageReported = usage != null,
        cacheReadReported = usage?.cacheReadReported == true || cache > 0,
        firstTokenMs = firstTokenMs,
    )
}

data class UsageTotals(
    val requests: Long = 0,
    val usageReports: Long = 0,
    val cacheReports: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheTokens: Long = 0,
    val totalTokens: Long = 0,
    val cacheInputTokens: Long = 0,
    val reportedCacheTokens: Long = 0,
    val firstTokenTotalMs: Long = 0,
    val firstTokenSamples: Long = 0,
) {
    val cacheHitRate: Double?
        get() = if (cacheInputTokens > 0) reportedCacheTokens.toDouble() / cacheInputTokens else null
    val averageFirstTokenMs: Double?
        get() = if (firstTokenSamples > 0) firstTokenTotalMs.toDouble() / firstTokenSamples else null

    operator fun plus(other: UsageTotals) = UsageTotals(
        requests + other.requests, usageReports + other.usageReports, cacheReports + other.cacheReports,
        inputTokens + other.inputTokens, outputTokens + other.outputTokens, cacheTokens + other.cacheTokens,
        totalTokens + other.totalTokens, cacheInputTokens + other.cacheInputTokens,
        reportedCacheTokens + other.reportedCacheTokens, firstTokenTotalMs + other.firstTokenTotalMs,
        firstTokenSamples + other.firstTokenSamples,
    )
}

data class UsageGroup(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val modelName: String,
    val apiModelId: String,
    @androidx.room.Embedded val totals: UsageTotals,
)
