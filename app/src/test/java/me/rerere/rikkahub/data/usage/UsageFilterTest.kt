package me.rerere.rikkahub.data.usage

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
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
    fun `cache rate includes all input tokens while latency uses timed samples`() {
        val first = UsageTotals(requests = 2, usageReports = 1, cacheReports = 1, inputTokens = 100,
            cacheTokens = 100, firstTokenTotalMs = 100, firstTokenSamples = 1)
        val second = UsageTotals(requests = 3, usageReports = 3, cacheReports = 1, inputTokens = 9000,
            cacheTokens = 0, firstTokenTotalMs = 900, firstTokenSamples = 3)
        val total = usageRows(listOf(group("p", "a", first), group("p", "b", second)), UsageGrouping.PROVIDER).single().totals
        assertEquals(100.0 / 9100, total.cacheHitRate!!, 0.00001)
        assertEquals(250.0, total.averageFirstTokenMs!!, 0.00001)
        assertEquals(9100L, total.inputTokens)
        assertEquals(5L, total.requests)
        assertNull(UsageTotals().cacheHitRate)
        assertNull(UsageTotals().averageFirstTokenMs)
    }

    @Test
    fun `cache reporting distinguishes an unknown rate from a measured zero`() {
        assertNull(UsageTotals(inputTokens = 100).cacheHitRate)
        assertEquals(0.0, UsageTotals(inputTokens = 100, cacheReports = 1).cacheHitRate!!, 0.0)
        assertEquals(0.06, UsageTotals(inputTokens = 10000, cacheTokens = 600, cacheReports = 1).cacheHitRate!!, 0.000001)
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
    fun `last 24 hours crosses midnight and keeps a fixed duration across daylight saving`() {
        val range = UsageDateRange(last24Hours = true)
        val now = Instant.parse("2026-03-08T16:01:00Z")
        val expected = Instant.parse("2026-03-07T16:01:00Z").toEpochMilli() to now.toEpochMilli()

        assertEquals(expected, range.bounds(ZoneId.of("Asia/Shanghai"), now))
        assertEquals(expected, range.bounds(ZoneId.of("America/New_York"), now))
        assertEquals(24 * 60 * 60 * 1000L, expected.second - expected.first)
        assertEquals(
            Instant.parse("2026-03-07T17:01:00Z").toEpochMilli() to Instant.parse("2026-03-08T17:01:00Z").toEpochMilli(),
            range.bounds(now = now.plusSeconds(3600)),
        )
        assertNotEquals(UsageDateRange(), range)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `last 24 hours cannot also specify calendar dates`() {
        val date = LocalDate.of(2026, 3, 8)
        UsageDateRange(date, date, last24Hours = true)
    }

    @Test
    fun `provider options rank configured providers by period totals and exclude removed providers`() {
        val configured = listOf(UsageOption("a", "A", "a.example"), UsageOption("z", "Z"), UsageOption("empty", "Empty"))
        val groups = listOf(
            group("a", "one", UsageTotals(usageReports = 1, totalTokens = 60)),
            group("a", "two", UsageTotals(usageReports = 1, totalTokens = 50)),
            group("z", totals = UsageTotals(usageReports = 1, totalTokens = 100)),
            group("removed", totals = UsageTotals(usageReports = 1, totalTokens = 500)),
        )
        val options = usageProviderOptions(configured, groups)
        assertEquals(listOf("a", "z", "empty"), options.map { it.id })
        assertEquals(listOf(110L, 100L, 0L), options.map { it.tokens })
        assertEquals("A", options[0].label)
        assertEquals("a.example", options[0].detail)
        assertEquals(4, groups.size)
        assertEquals(710L, groups.fold(UsageTotals()) { total, group -> total + group.totals }.totalTokens)
        val nextPeriod = listOf(group("z", totals = UsageTotals(usageReports = 1, totalTokens = 200)))
        assertEquals(listOf("z", "a", "empty"), usageProviderOptions(configured, nextPeriod).map { it.id })
        assertEquals(listOf("a", "empty", "z"), usageProviderOptions(configured, emptyList()).map { it.id })
    }

    @Test
    fun `removed providers are excluded by id even when their names match configured providers`() {
        val historical = group("removed", totals = UsageTotals(usageReports = 1, totalTokens = 500))
            .copy(providerName = "Same")
        val configured = listOf(UsageOption("current", "Same"))

        assertEquals(listOf(UsageOption("current", "Same", tokens = 0)), usageProviderOptions(configured, listOf(historical)))
        assertTrue(usageProviderOptions(emptyList(), listOf(historical)).isEmpty())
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
