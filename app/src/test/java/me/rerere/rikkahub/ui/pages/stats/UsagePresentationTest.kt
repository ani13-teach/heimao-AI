package me.rerere.rikkahub.ui.pages.stats

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.usage.UsageDateRange
import me.rerere.rikkahub.data.usage.UsageTotals
import me.rerere.rikkahub.utils.formatCompactTokens
import me.rerere.rikkahub.utils.formatTokenCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.text.NumberFormat
import java.time.Instant
import kotlin.uuid.Uuid

class UsagePresentationTest {
    @Test
    fun `new stats page starts with the last 24 hours selected`() {
        val range = UsageStatsState().filter.range
        val now = Instant.parse("2026-03-08T04:01:00Z")
        assertEquals(UsageDateRange(last24Hours = true), range)
        assertEquals(
            Instant.parse("2026-03-07T04:01:00Z").toEpochMilli() to now.toEpochMilli(),
            range.bounds(now = now),
        )
    }

    @Test
    fun `missing cache reporting is distinct from reported zero and missing input samples`() {
        assertEquals("未上报", usageCacheRate(UsageTotals(requests = 1, inputTokens = 100)))
        assertEquals("暂无数据", usageCacheRate(UsageTotals(requests = 1, cacheReports = 1)))
        val reportedZero = usageCacheRate(UsageTotals(cacheReports = 1, inputTokens = 100))
        assertNotEquals("未上报", reportedZero)
        assertNotEquals("暂无数据", reportedZero)
        assertEquals(String.format("%.1f%%", 0.0), reportedZero)
        assertEquals(String.format("%.1f%%", 77.5), usageCacheRate(UsageTotals(
            cacheReports = 1, inputTokens = 1000, cacheTokens = 775,
        )))
    }

    @Test
    fun `timing distinguishes no samples from a measured zero`() {
        assertEquals("暂无样本", usageFirstTokenTime(UsageTotals()))
        assertEquals(String.format("%.2f 秒", 0.0), usageFirstTokenTime(UsageTotals(firstTokenSamples = 1)))
    }

    @Test
    fun `first token time averages only timed samples and formats seconds`() {
        val totals = UsageTotals(requests = 3, firstTokenTotalMs = 13920, firstTokenSamples = 2)
        assertEquals(String.format("%.2f 秒", 6.96), usageFirstTokenTime(totals))
    }

    @Test
    fun `unreported totals differ from an explicit zero report and large totals use token units`() {
        assertEquals("未上报", usageTotal(UsageTotals(requests = 1)))
        assertEquals("0", usageTotal(UsageTotals(requests = 1, usageReports = 1)))
        assertEquals("%.2fm".format(1.05), usageTotal(UsageTotals(usageReports = 1, totalTokens = 1_049_244)))
    }

    @Test
    fun `stats token units start at one thousand and do not shorten request counts`() {
        val integers = NumberFormat.getIntegerInstance()
        assertEquals("0", usageTokens(0))
        assertEquals(integers.format(999L), usageTokens(999))
        assertEquals("1k", usageTokens(1_000))
        assertEquals("1k", usageTokens(1_001))
        assertEquals("%.2fk".format(1.01), usageTokens(1_010))
        assertEquals("%.2fk".format(76.81), usageTokens(76_813))
        assertEquals("%.2fk".format(54.79), usageTokens(54_794))
        assertEquals("%.2fk".format(24.12), usageTokens(24_121))
        assertEquals("%.2fk".format(23.73), usageTokens(23_727))
        assertEquals("100k", usageTokens(99_999))
        assertEquals("%.1fm".format(0.1), usageTokens(100_000))
        assertEquals("%.2fm".format(0.83), usageTokens(827_771))
        assertEquals("1m", usageTokens(999_999))
        assertEquals("1m", usageTokens(1_000_000))
        assertEquals("1m", usageTokens(1_000_001))
        assertEquals("100m", usageTokens(100_000_000))
        assertEquals("125m", usageTokens(125_000_000))
        assertEquals("1000m", usageTokens(1_000_000_000))
        assertEquals("1B", usageTokens(1_000_000_001))
        assertEquals("3B", usageTokens(3_000_000_000L))
        assertEquals(integers.format(125_000_000L), usageCount(125_000_000))
    }

    @Test
    fun `message and log counts keep their small formats but share large token units`() {
        assertEquals("12K", 12_000.formatCompactTokens())
        assertEquals("12000", 12_000.formatTokenCount())
        assertEquals("827771", 827_771.formatTokenCount())
        assertEquals("827.8K", 827_771.formatCompactTokens())
        for (count in listOf(1_250_000, 125_000_000, 1_250_000_000)) {
            assertEquals(usageTokens(count.toLong()), count.formatCompactTokens())
            assertEquals(usageTokens(count.toLong()), count.formatTokenCount())
        }
        assertEquals("%.2fB".format(1.25), 1_250_000_000.formatTokenCount())
    }

    @Test
    fun `same name provider options remain distinct without displaying credentials or url paths`() {
        val options = configuredProviderOptions(listOf(
            ProviderSetting.OpenAI(id = Uuid.parse("00000000-0000-0000-0000-000000000001"), name = "8888",
                baseUrl = "https://user:secret@one.example/private?api_key=secret"),
            ProviderSetting.Claude(id = Uuid.parse("00000000-0000-0000-0000-000000000002"), name = "8888",
                baseUrl = "https://two.example/v1"),
        ))
        assertNotEquals(options[0].id, options[1].id)
        assertEquals("one.example · 配置 1", options[0].detail)
        assertEquals("two.example · 配置 2", options[1].detail)
        assertFalse(options.any { it.detail.orEmpty().contains("secret") || it.detail.orEmpty().contains("private") })
    }
}
