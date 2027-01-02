package me.rerere.ai.provider

import me.rerere.ai.core.TokenUsage
import kotlinx.serialization.json.JsonObject
import okhttp3.Request

enum class CacheSampleKind { CHAT, TOOL, INTERNAL }
enum class CacheSampleConfidence { A, B, C }
enum class CacheSampleReason {
    ELIGIBLE, BASELINE, PREFIX_UNKNOWN, PREFIX_CHANGED, CONFIGURATION_CHANGED,
    BELOW_THRESHOLD, CACHING_DISABLED, FAILED, CANCELLED, USAGE_MISSING, CACHE_MISSING, INVALID_USAGE,
}

data class CacheSamplingContext(
    val sessionId: String,
    val kind: CacheSampleKind,
    val continuous: Boolean,
)

data class CacheSample(
    val requestId: String,
    val configurationId: String,
    val startedAt: Long,
    val completedAt: Long,
    val api: PromptCacheApi,
    val requestedModelId: String?,
    val kind: CacheSampleKind,
    val candidate: Boolean,
    val confidence: CacheSampleConfidence,
    val reason: CacheSampleReason,
    val intervalMillis: Long?,
    val inputTokens: Long?,
    val cacheTokens: Long?,
    val attempt: Int,
    val reusableInputTokens: Long? = null,
)

fun interface CacheSamplingObserver {
    fun begin(request: Request, body: JsonObject, api: PromptCacheApi): CacheSamplingCall?
}

interface CacheSamplingCall {
    fun usage(usage: TokenUsage?)
    fun finish(outcome: CacheRequestOutcome)
}
