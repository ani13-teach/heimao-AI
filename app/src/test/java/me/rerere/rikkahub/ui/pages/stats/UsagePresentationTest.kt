package me.rerere.rikkahub.ui.pages.stats

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.usage.UsageTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.text.NumberFormat
import kotlin.uuid.Uuid

class UsagePresentationTest {
    @Test
    fun `missing cache reporting is distinct from reported zero and missing input samples`() {
        assertEquals("未上报", usageCacheRate(UsageTotals(requests = 1, inputTokens = 100)))
        assertEquals("暂无样本", usageCacheRate(UsageTotals(requests = 1, cacheReports = 1)))
        val reportedZero = usageCacheRate(UsageTotals(cacheReports = 1, cacheInputTokens = 100))
        assertNotEquals("未上报", reportedZero)
        assertNotEquals("暂无样本", reportedZero)
        assertEquals(String.format("%.1f%%", 0.0), reportedZero)
        assertEquals(String.format("%.1f%%", 77.5), usageCacheRate(UsageTotals(
            cacheReports = 1, cacheInputTokens = 1000, reportedCacheTokens = 775,
        )))
    }

    @Test
    fun `unreported totals differ from an explicit zero report and keep exact large counts`() {
        assertEquals("未上报", usageTotal(UsageTotals(requests = 1)))
        assertEquals("0", usageTotal(UsageTotals(requests = 1, usageReports = 1)))
        assertEquals(NumberFormat.getIntegerInstance().format(1_049_244L), usageTotal(UsageTotals(usageReports = 1, totalTokens = 1_049_244)))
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
