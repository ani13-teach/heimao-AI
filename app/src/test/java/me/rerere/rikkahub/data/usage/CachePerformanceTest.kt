package me.rerere.rikkahub.data.usage

import org.junit.Assert.*
import org.junit.Test

class CachePerformanceTest {
    private val group = CacheSampleGroup("provider", "Provider", "model", "Model", "api", "CHAT_COMPLETIONS", "config")

    private fun record(input: Long?, cached: Long?) = CacheSampleRecord(
        requestId = "request", configurationId = "config", providerId = "provider", providerName = "Provider",
        modelId = "model", modelName = "Model", apiModelId = "api", api = "CHAT_COMPLETIONS",
        startedAt = 0, completedAt = 1, kind = "CHAT", candidate = true, confidence = "A", reason = "ELIGIBLE",
        intervalMillis = 100, inputTokens = input, cacheTokens = cached, attempt = 1,
    )

    @Test
    fun medianGivesEachRequestEqualWeightAndRetainsZeroHits() {
        val metrics = cacheRateMetrics(listOf(record(100, 96), record(10000, 0)))
        assertEquals(2, metrics.samples)
        assertEquals(0.48, metrics.median!!, 0.000001)
    }

    @Test
    fun medianUsesTheMiddleRequestOfUnsortedOddSamples() {
        val metrics = cacheRateMetrics(listOf(record(100, 96), record(100, 0), record(10, 9)))
        assertEquals(3, metrics.samples)
        assertEquals(0.9, metrics.median!!, 0.000001)
    }

    @Test
    fun unknownAndInvalidCountsDoNotBecomeMeasuredZeros() {
        val invalid = listOf(record(0, 0), record(-1, 0), record(null, 0), record(100, null), record(10, 11), record(10, -1))
        assertEquals(CacheRateMetrics(), cacheRateMetrics(invalid))
        assertEquals(CacheRateMetrics(), cacheRateMetrics(emptyList()))
        assertEquals(CacheRateMetrics(1, 0.0), cacheRateMetrics(invalid + record(10, 0)))
    }

    @Test
    fun medianDoesNotRoundIndividualRatesBeforeCalculation() {
        val metrics = cacheRateMetrics(listOf(record(100000, 12344), record(100000, 12345)))
        assertEquals(0.123445, metrics.median!!, 0.000000001)
    }

    @Test
    fun summaryMergesRequestsInsteadOfTakingTheMedianOfGroupMedians() {
        val windows = listOf(
            listOf(record(100, 0)),
            listOf(record(100, 90), record(100, 95), record(100, 100)),
        )
        assertEquals(CacheRateMetrics(samples = 4, median = 0.925), cacheSummaryMetrics(windows))
    }

    @Test
    fun summaryUsesReportedCountsWithoutModelConfidenceOrPrefixRequirements() {
        val windows = listOf(listOf(
            record(100, 0), record(100, 90).copy(confidence = "B", apiModelId = "relay-alias"),
            record(100, 100).copy(candidate = false),
            record(100, 100).copy(confidence = "C", reason = "PREFIX_CHANGED"),
            record(100, 80).copy(confidence = "C", reason = "PREFIX_UNKNOWN"),
            record(100, 70).copy(confidence = "C", reason = "BASELINE"),
            record(100, null), record(10, 11), record(null, 0), record(0, 0), record(10, -1),
        ))
        assertEquals(CacheRateMetrics(samples = 5, median = 0.8), cacheSummaryMetrics(windows))
        assertEquals(CacheRateMetrics(), cacheSummaryMetrics(emptyList()))
    }

    @Test
    fun summaryRetainsMeasuredUsageFromFailedAndCancelledRequests() {
        val records = listOf(
            record(100, 0).copy(reason = "FAILED", confidence = "C"),
            record(100, 80).copy(reason = "CANCELLED", confidence = "C"),
        )
        assertEquals(CacheRateMetrics(samples = 2, median = 0.4), cacheSummaryMetrics(listOf(records)))
    }

    @Test
    fun olderShortInputSamplesRemainAvailableWithoutInventingStrictConfidence() {
        val records = listOf(record(500, 0).copy(reason = "BELOW_THRESHOLD", confidence = "C"))
        val strict = cachePerformance(group, records, strict = true)
        val relaxed = cachePerformance(group, records, strict = false)
        assertEquals(CacheRateMetrics(), strict.metrics)
        assertEquals(1, strict.inferredSamples)
        assertEquals(CacheRateMetrics(samples = 1, median = 0.0), relaxed.metrics)
    }

    @Test
    fun reuseEfficiencyExcludesNewInputAndWeightsByReusableTokenVolume() {
        val example = record(15000, 9000).copy(reusableInputTokens = 10000)
        val single = cacheSummaryMetrics(listOf(listOf(example)))
        assertEquals(0.6, single.median!!, 0.000001)
        assertEquals(0.9, single.reuseEfficiency!!, 0.000001)
        assertEquals(1, single.reuseSamples)
        val weighted = cacheSummaryMetrics(listOf(
            listOf(example), listOf(record(2000, 0).copy(reusableInputTokens = 1000)),
        ))
        assertEquals(9000.0 / 11000, weighted.reuseEfficiency!!, 0.000001)
        assertEquals(2, weighted.reuseSamples)
    }

    @Test
    fun reuseEfficiencyExcludesUnknownInvalidAndInsufficientReferencesWithoutClamping() {
        val example = record(15000, 9000)
        val excluded = listOf(
            example, example.copy(reusableInputTokens = 0), example.copy(reusableInputTokens = -1),
            example.copy(reusableInputTokens = 16000), example.copy(reusableInputTokens = 8000),
            record(15000, null).copy(reusableInputTokens = 10000),
        )
        val missing = cacheRateMetrics(excluded)
        assertNull(missing.reuseEfficiency)
        assertEquals(0, missing.reuseSamples)
        assertEquals(5, missing.samples)
        val zero = cacheRateMetrics(excluded + record(15000, 0).copy(reusableInputTokens = 10000))
        assertEquals(0.0, zero.reuseEfficiency!!, 0.0)
        assertEquals(1, zero.reuseSamples)
    }

    @Test
    fun reuseEfficiencyKeepsStrictSelectionWhileMedianUsesAllMeasuredCandidates() {
        val example = record(15000, 9000).copy(reusableInputTokens = 10000)
        val summary = cacheSummaryMetrics(listOf(listOf(
            example, example.copy(confidence = "B"), example.copy(candidate = false),
            example.copy(reason = "PREFIX_CHANGED"), example.copy(reason = "FAILED"),
        )))
        assertEquals(4, summary.samples)
        assertEquals(0.6, summary.median!!, 0.000001)
        assertEquals(1, summary.reuseSamples)
        assertEquals(0.9, summary.reuseEfficiency!!, 0.000001)
    }

    @Test
    fun confidenceAndValidityAreAppliedWithinTheSameCandidateWindow() {
        val records = listOf(
            record(100, 0).copy(startedAt = 1),
            record(1000, 900).copy(startedAt = 2, confidence = "B"),
            record(100, 100).copy(startedAt = 3, reason = "FAILED"),
            record(100, null).copy(startedAt = 4, reason = "CACHE_MISSING"),
            record(100, 100).copy(startedAt = 5, confidence = "C", reason = "PREFIX_CHANGED"),
        )
        val strict = cachePerformance(group, records, strict = true)
        val relaxed = cachePerformance(group, records, strict = false)
        assertEquals(5, strict.candidates)
        assertEquals(1, strict.metrics.samples)
        assertEquals(0.0, strict.metrics.median!!, 0.0)
        assertEquals(2, relaxed.metrics.samples)
        assertEquals(0.45, relaxed.metrics.median!!, 0.000001)
        assertEquals(1, strict.inferredSamples)
        assertEquals(strict.candidates, relaxed.candidates)
        assertEquals(1L, strict.sampleStart)
        assertEquals(5L, strict.sampleEnd)
        assertEquals(strict.sampleStart, relaxed.sampleStart)
        assertEquals(strict.sampleEnd, relaxed.sampleEnd)
    }
}
