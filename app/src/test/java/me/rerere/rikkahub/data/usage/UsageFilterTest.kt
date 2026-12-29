package me.rerere.rikkahub.data.usage

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class UsageFilterTest {
    private fun group(provider: String, model: String = "model", totals: UsageTotals = UsageTotals()) = UsageGroup(
        provider, provider, model, "Same model", "api-model", totals,
    )

    @Test
    fun `same model on different providers stays separate and filters intersect`() {
        val groups = listOf(group("one"), group("two"), group("one", "other"))
        assertEquals(2, usageRows(groups, UsageGrouping.PROVIDER).size)
        assertEquals(3, usageRows(groups, UsageGrouping.MODEL).size)
        assertEquals(listOf(groups[0]), filterUsageGroups(groups, UsageFilter(providerId = "one", modelKey = usageModelKey("one", "model"))))
        assertEquals(listOf(groups[0]), filterUsageGroups(groups, UsageFilter(modelKey = usageModelKey("one", "model"))))
        assertTrue(filterUsageGroups(groups, UsageFilter(providerId = "missing")).isEmpty())
    }

    @Test
    fun `ratios and latency are weighted by their actual samples`() {
        val first = UsageTotals(requests = 2, usageReports = 1, cacheReports = 1, inputTokens = 100,
            cacheInputTokens = 100, reportedCacheTokens = 100, firstTokenTotalMs = 100, firstTokenSamples = 1)
        val second = UsageTotals(requests = 3, usageReports = 3, cacheReports = 1, inputTokens = 9000,
            cacheInputTokens = 900, reportedCacheTokens = 0, firstTokenTotalMs = 900, firstTokenSamples = 3)
        val total = usageRows(listOf(group("p", "a", first), group("p", "b", second)), UsageGrouping.PROVIDER).single().totals
        assertEquals(0.1, total.cacheHitRate!!, 0.00001)
        assertEquals(250.0, total.averageFirstTokenMs!!, 0.00001)
        assertEquals(9100L, total.inputTokens)
        assertEquals(5L, total.requests)
        assertNull(UsageTotals().cacheHitRate)
        assertNull(UsageTotals().averageFirstTokenMs)
    }

    @Test
    fun `local inclusive end date becomes next midnight and honors daylight saving`() {
        val date = LocalDate.of(2026, 3, 8)
        val (start, end) = UsageDateRange(date, date).bounds(ZoneId.of("America/New_York"))
        assertEquals(23 * 60 * 60 * 1000L, end - start)
        val (chinaStart, chinaEnd) = UsageDateRange(date, date).bounds(ZoneId.of("Asia/Shanghai"))
        assertEquals(date.minusDays(1).atTime(16, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), chinaStart)
        assertEquals(24 * 60 * 60 * 1000L, chinaEnd - chinaStart)
        assertEquals(Long.MIN_VALUE to Long.MAX_VALUE, UsageDateRange().bounds())
    }

    @Test
    fun `provider options rank period totals across models and retain zero and removed providers`() {
        val configured = listOf(UsageOption("a", "A", "a.example"), UsageOption("z", "Z"), UsageOption("empty", "Empty"))
        val groups = listOf(
            group("a", "one", UsageTotals(usageReports = 1, totalTokens = 60)),
            group("a", "two", UsageTotals(usageReports = 1, totalTokens = 50)),
            group("z", totals = UsageTotals(usageReports = 1, totalTokens = 100)),
            group("removed", totals = UsageTotals(usageReports = 1, totalTokens = 500)),
        )
        val options = usageProviderOptions(configured, groups)
        assertEquals(listOf("removed", "a", "z", "empty"), options.map { it.id })
        assertEquals(listOf(500L, 110L, 100L, 0L), options.map { it.tokens })
        assertEquals("A", options[1].label)
        assertEquals("a.example", options[1].detail)
        assertEquals("已移除的供应商", options[0].detail)
        val nextPeriod = listOf(group("z", totals = UsageTotals(usageReports = 1, totalTokens = 200)))
        assertEquals(listOf("z", "a", "empty"), usageProviderOptions(configured, nextPeriod).map { it.id })
        assertEquals(listOf("a", "empty", "z"), usageProviderOptions(configured, emptyList()).map { it.id })
    }

    @Test
    fun `provider usage ties have a deterministic order even when names match`() {
        val configured = listOf(UsageOption("b", "Same"), UsageOption("a", "Same"))
        val groups = listOf(group("a", totals = UsageTotals(usageReports = 1, totalTokens = 100)), group("b", totals = UsageTotals(usageReports = 1, totalTokens = 100)))
        assertEquals(listOf("a", "b"), usageProviderOptions(configured, groups).map { it.id })
        assertEquals(listOf("a", "b"), usageRows(groups.reversed(), UsageGrouping.PROVIDER).map { it.key })
    }

    @Test
    fun `provider selector does not present unreported usage as an explicit zero`() {
        val configured = listOf(UsageOption("unknown", "Unknown", "unknown.example"), UsageOption("zero", "Zero"), UsageOption("empty", "Empty"))
        val groups = listOf(
            group("unknown", totals = UsageTotals(requests = 1)),
            group("zero", totals = UsageTotals(requests = 1, usageReports = 1)),
        )
        val options = usageProviderOptions(configured, groups)
        assertEquals(listOf("empty", "zero", "unknown"), options.map { it.id })
        assertEquals(listOf(0L, 0L, null), options.map { it.tokens })
        assertEquals("unknown.example · 未上报用量", options.last().detail)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `invalid ranges are rejected`() {
        UsageDateRange(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 1))
    }
}
