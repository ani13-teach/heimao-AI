package me.rerere.rikkahub.data.usage

data class CacheReuseTotals(
    val cacheReadTokens: Long = 0,
    val reusableInputTokens: Long = 0,
    val samples: Long = 0,
) {
    val efficiency: Double?
        get() = if (samples > 0 && reusableInputTokens > 0) cacheReadTokens.toDouble() / reusableInputTokens else null

    operator fun plus(other: CacheReuseTotals) = CacheReuseTotals(
        cacheReadTokens + other.cacheReadTokens,
        reusableInputTokens + other.reusableInputTokens,
        samples + other.samples,
    )
}

data class CacheReuseGroup(
    val providerId: String,
    val modelId: String,
    val apiModelId: String,
    @androidx.room.Embedded val totals: CacheReuseTotals,
)

fun filterCacheReuseGroups(groups: List<CacheReuseGroup>, filter: UsageFilter): List<CacheReuseGroup> = groups.filter {
    (filter.providerId == null || filter.providerId == it.providerId) &&
        (filter.modelKey == null || filter.modelKey == usageModelKey(it.providerId, it.modelId))
}

fun cacheReuseRows(groups: List<CacheReuseGroup>, grouping: UsageGrouping): Map<String, CacheReuseTotals> = groups.groupBy {
    when (grouping) {
        UsageGrouping.PROVIDER -> it.providerId
        UsageGrouping.MODEL -> listOf(it.providerId, it.modelId, it.apiModelId).joinToString("\u001f")
    }
}.mapValues { (_, entries) -> entries.fold(CacheReuseTotals()) { total, group -> total + group.totals } }
