package me.rerere.rikkahub.ui.pages.stats

import me.rerere.rikkahub.data.usage.UsageFilter

data class CachePerformanceState(
    val loading: Boolean = true,
    val error: Boolean = false,
    val usageFilter: UsageFilter = UsageFilter(),
    val median: Double? = null,
    val reuseEfficiency: Double? = null,
    val reuseSamples: Int = 0,
)
