package me.rerere.rikkahub.data.usage

data class CacheRateMetrics(
    val samples: Int = 0,
    val median: Double? = null,
    val reuseEfficiency: Double? = null,
    val reuseSamples: Int = 0,
)

data class CachePerformance(
    val group: CacheSampleGroup,
    val metrics: CacheRateMetrics,
    val candidates: Int,
    val inferredSamples: Int,
    val sampleStart: Long?,
    val sampleEnd: Long?,
) {
    val key: String get() = listOf(group.providerId, group.modelId, group.apiModelId, group.api, group.configurationId).joinToString(":")
}

fun cacheRateMetrics(records: List<CacheSampleRecord>): CacheRateMetrics {
    val valid = records.filter { record ->
        val input = record.inputTokens
        val cache = record.cacheTokens
        input != null && input > 0 && cache != null && cache >= 0 && cache <= input
    }
    val rates = valid.map { it.cacheTokens!!.toDouble() / it.inputTokens!! }.sorted()
    if (rates.isEmpty()) return CacheRateMetrics()
    val middle = rates.size / 2
    val median = if (rates.size % 2 == 0) (rates[middle - 1] + rates[middle]) / 2 else rates[middle]
    val reusable = valid.filter { record ->
        val prefix = record.reusableInputTokens
        prefix != null && prefix > 0 && prefix <= record.inputTokens!! && record.cacheTokens!! <= prefix
    }
    return CacheRateMetrics(
        samples = rates.size, median = median,
        reuseEfficiency = if (reusable.isEmpty()) null else
            reusable.sumOf { it.cacheTokens!!.toDouble() } / reusable.sumOf { it.reusableInputTokens!!.toDouble() },
        reuseSamples = reusable.size,
    )
}

private fun acceptedCacheRecords(records: List<CacheSampleRecord>, strict: Boolean): List<CacheSampleRecord> {
    val confirmed = records.filter { it.candidate && it.reason == "ELIGIBLE" && it.confidence == "A" }
    // 旧版低于门槛的记录已确认前缀，但无法恢复原始 A/B 判定，按 B 参与。
    val inferred = records.filter {
        it.candidate && ((it.reason == "ELIGIBLE" && it.confidence == "B") || it.reason == "BELOW_THRESHOLD")
    }
    return if (strict) confirmed else confirmed + inferred
}

fun cacheSummaryMetrics(windows: List<List<CacheSampleRecord>>): CacheRateMetrics {
    val records = windows.flatten()
    val measured = cacheRateMetrics(records.filter { it.candidate })
    val reusable = cacheRateMetrics(acceptedCacheRecords(records, strict = true))
    return measured.copy(reuseEfficiency = reusable.reuseEfficiency, reuseSamples = reusable.reuseSamples)
}

fun cachePerformance(group: CacheSampleGroup, records: List<CacheSampleRecord>, strict: Boolean): CachePerformance {
    val accepted = acceptedCacheRecords(records, strict)
    return CachePerformance(
        group = group,
        metrics = cacheRateMetrics(accepted),
        candidates = records.size,
        inferredSamples = cacheRateMetrics(acceptedCacheRecords(records, strict = false)).samples -
            cacheRateMetrics(acceptedCacheRecords(records, strict = true)).samples,
        sampleStart = records.minOfOrNull { it.startedAt },
        sampleEnd = records.maxOfOrNull { it.startedAt },
    )
}
