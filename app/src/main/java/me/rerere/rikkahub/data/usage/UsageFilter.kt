package me.rerere.rikkahub.data.usage

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class UsageDateRange(
    val start: LocalDate? = null,
    val end: LocalDate? = null,
    val last24Hours: Boolean = false,
) {
    init {
        require((start == null && end == null) || (start != null && end != null && !end.isBefore(start)))
        require(!last24Hours || (start == null && end == null))
    }

    fun bounds(zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): Pair<Long, Long> =
        if (last24Hours) {
            now.minus(Duration.ofHours(24)).toEpochMilli() to now.toEpochMilli()
        } else {
            (start?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MIN_VALUE) to
                (end?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE)
        }
}

enum class UsageGrouping { PROVIDER, MODEL }

data class UsageFilter(
    val range: UsageDateRange = UsageDateRange(),
    val providerId: String? = null,
    val modelKey: String? = null,
    val grouping: UsageGrouping = UsageGrouping.PROVIDER,
)

data class UsageOption(
    val id: String,
    val label: String,
    val detail: String? = null,
    val tokens: Long? = null,
)
data class UsageRow(val key: String, val label: String, val detail: String, val totals: UsageTotals)

fun usageModelKey(providerId: String, modelId: String): String = "$providerId:$modelId"

fun filterUsageGroups(groups: List<UsageGroup>, filter: UsageFilter): List<UsageGroup> = groups.filter {
    (filter.providerId == null || filter.providerId == it.providerId) &&
        (filter.modelKey == null || filter.modelKey == usageModelKey(it.providerId, it.modelId))
}

fun usageProviderOptions(configured: List<UsageOption>, groups: List<UsageGroup>): List<UsageOption> {
    val totals = usageRows(groups, UsageGrouping.PROVIDER).associate { it.key to it.totals }
    return configured.distinctBy { it.id }
        .map { option ->
            val total = totals[option.id]
            val unreported = total != null && total.usageReports == 0L
            option.copy(
                tokens = if (unreported) null else total?.totalTokens ?: 0L,
                detail = if (unreported) listOfNotNull(option.detail, "未上报用量").joinToString(" · ") else option.detail,
            )
        }
        .sortedWith(compareByDescending<UsageOption> { it.tokens }.thenBy { it.label }.thenBy { it.id })
}

fun usageRows(groups: List<UsageGroup>, grouping: UsageGrouping): List<UsageRow> = groups.groupBy {
    when (grouping) {
        UsageGrouping.PROVIDER -> listOf(it.providerId)
        UsageGrouping.MODEL -> listOf(it.providerId, it.modelId, it.apiModelId)
    }
}.map { (key, entries) ->
    val first = entries.first()
    UsageRow(
        key = key.joinToString("\u001f"),
        label = if (grouping == UsageGrouping.PROVIDER) first.providerName else first.modelName,
        detail = if (grouping == UsageGrouping.PROVIDER) "${entries.size} 个模型" else "${first.providerName} · ${first.apiModelId}",
        totals = entries.fold(UsageTotals()) { total, group -> total + group.totals },
    )
}.sortedWith(compareByDescending<UsageRow> { it.totals.totalTokens }.thenBy { it.key })
