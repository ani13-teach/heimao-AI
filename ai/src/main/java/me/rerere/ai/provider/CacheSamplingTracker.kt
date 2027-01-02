package me.rerere.ai.provider

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonPrimitive

class CacheSamplingTracker(
    private val maxEntries: Int = 64,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nanos: () -> Long = System::nanoTime,
) {
    private data class Reference(
        val order: Long,
        val completedNanos: Long,
        val prefix: CacheSamplePrefix,
        val inputTokens: Long?,
    )

    private val fingerprints = CacheSampleFingerprints()
    private val sequence = AtomicLong()
    private val references = object : LinkedHashMap<String, Reference>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Reference>) = size > maxEntries
    }

    init { require(maxEntries > 0) }

    fun observer(
        scope: String,
        context: CacheSamplingContext,
        attempt: Int,
        report: (CacheSample) -> Unit,
    ): CacheSamplingObserver {
        val count = AtomicInteger()
        return CacheSamplingObserver { request, body, api ->
            val index = count.getAndIncrement()
            val startedAt = clock()
            val order = sequence.incrementAndGet()
            val startedNanos = nanos()
            val configurationId = fingerprints.configurationId(request, body, api)
            val prefix = runCatching { fingerprints.prefix(request, body, api, configurationId) }.getOrNull()
            val key = scope + ":" + context.sessionId + ":" + api.name
            val previous = synchronized(references) { references[key] }
            val kind = if (index == 0) context.kind else CacheSampleKind.INTERNAL
            val interval = previous?.let { (startedNanos - it.completedNanos).takeIf { duration -> duration >= 0 }?.div(1_000_000) }
            val reason = if (previous != null && interval == null) CacheSampleReason.PREFIX_UNKNOWN else prefixReason(previous, prefix)
            val confidence = when {
                reason != CacheSampleReason.ELIGIBLE -> CacheSampleConfidence.C
                previous?.inputTokens != null -> CacheSampleConfidence.A
                else -> CacheSampleConfidence.B
            }
            object : CacheSamplingCall {
                private var usage: TokenUsage? = null
                private var finished = false

                @Synchronized
                override fun usage(usage: TokenUsage?) {
                    if (!finished && usage != null) this.usage = this.usage.merge(usage)
                }

                @Synchronized
                override fun finish(outcome: CacheRequestOutcome) {
                    if (finished) return
                    finished = true
                    val completedNanos = nanos()
                    val input = usage?.promptTokens?.toLong()
                    val read = usage?.takeIf { it.cacheReadReported == true || it.cacheReadTokens > 0 || it.cachedTokens > 0 }
                        ?.let { maxOf(it.cacheReadTokens, it.cachedTokens).toLong() }
                    val finalReason = resultReason(outcome, reason, usage, input, read)
                    if (outcome == CacheRequestOutcome.SUCCESS && prefix != null) {
                        synchronized(references) {
                            if ((references[key]?.order ?: Long.MIN_VALUE) < order) {
                                references[key] = Reference(order, completedNanos, prefix, input?.takeIf { it > 0 })
                            }
                        }
                    }
                    report(CacheSample(
                        requestId = UUID.randomUUID().toString(),
                        configurationId = configurationId,
                        startedAt = startedAt,
                        completedAt = startedAt + ((completedNanos - startedNanos) / 1_000_000).coerceAtLeast(0),
                        api = api, requestedModelId = (body["model"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() },
                        kind = kind,
                        candidate = context.continuous || kind != CacheSampleKind.CHAT,
                        confidence = confidence,
                        reason = finalReason, intervalMillis = interval,
                        inputTokens = input, cacheTokens = read, attempt = attempt,
                        reusableInputTokens = previous?.inputTokens?.takeIf {
                            reason == CacheSampleReason.ELIGIBLE
                        },
                    ))
                }
            }
        }
    }

    private fun prefixReason(previous: Reference?, current: CacheSamplePrefix?): CacheSampleReason = when {
        current == null -> CacheSampleReason.PREFIX_UNKNOWN
        !current.cachingEnabled -> CacheSampleReason.CACHING_DISABLED
        previous == null -> CacheSampleReason.BASELINE
        previous.prefix.configurationId != current.configurationId || previous.prefix.configuration != current.configuration ||
            previous.prefix.affinity != current.affinity -> CacheSampleReason.CONFIGURATION_CHANGED
        previous.prefix.messages.size > current.messages.size ||
            current.messages.take(previous.prefix.messages.size) != previous.prefix.messages -> CacheSampleReason.PREFIX_CHANGED
        else -> CacheSampleReason.ELIGIBLE
    }

    private fun resultReason(
        outcome: CacheRequestOutcome,
        prefixReason: CacheSampleReason,
        usage: TokenUsage?,
        input: Long?,
        read: Long?,
    ): CacheSampleReason = when {
        outcome == CacheRequestOutcome.FAILED -> CacheSampleReason.FAILED
        outcome == CacheRequestOutcome.CANCELLED -> CacheSampleReason.CANCELLED
        prefixReason != CacheSampleReason.ELIGIBLE -> prefixReason
        usage == null -> CacheSampleReason.USAGE_MISSING
        input == null || input <= 0 || (read != null && (read < 0 || read > input)) -> CacheSampleReason.INVALID_USAGE
        read == null -> CacheSampleReason.CACHE_MISSING
        else -> CacheSampleReason.ELIGIBLE
    }
}
