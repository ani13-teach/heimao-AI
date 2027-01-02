package me.rerere.rikkahub.ui.pages.stats

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.usage.CacheReuseTotals
import me.rerere.rikkahub.data.usage.UsageFilter
import me.rerere.rikkahub.data.usage.UsageGroup
import me.rerere.rikkahub.data.usage.UsageOption
import me.rerere.rikkahub.data.usage.UsageRow
import me.rerere.rikkahub.data.usage.UsageTotals
import me.rerere.rikkahub.data.usage.usageProviderOptions
import me.rerere.rikkahub.data.usage.usageRows
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class UsageStatsInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)

    private val groups = listOf(
        UsageGroup("p1", "主力渠道", "m1", "Model 1", "api-1", UsageTotals(
            requests = 60, usageReports = 50, cacheReports = 50, totalTokens = 800000,
            inputTokens = 760000, outputTokens = 40000, cacheTokens = 608000,
            firstTokenTotalMs = 265500, firstTokenSamples = 50,
        )),
        UsageGroup("p2", "备用渠道", "m2", "Model 2", "api-2", UsageTotals(
            requests = 18, usageReports = 17, cacheReports = 17, totalTokens = 249244,
            inputTokens = 227260, outputTokens = 21984, cacheTokens = 156993,
            firstTokenTotalMs = 95580, firstTokenSamples = 18,
        )),
    )
    private var current by mutableStateOf(UsageStatsState(
        loading = false,
        providers = usageProviderOptions(listOf(UsageOption("p1", "主力渠道", "one.example"), UsageOption("p2", "备用渠道", "two.example")), groups),
        totals = groups.fold(UsageTotals()) { total, group -> total + group.totals },
        rows = usageRows(groups, UsageFilter().grouping),
    ))
    private var resetCount = 0

    private fun showPage(dark: Boolean = false, fontScale: Float = 1f, narrow: Boolean = false) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MaterialExpressiveTheme(colorScheme = PresetThemes[0].getColorScheme(dark), typography = Typography) {
                    Surface(
                        modifier = Modifier.then(if (narrow) Modifier.widthIn(max = 320.dp) else Modifier).fillMaxSize(),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        UsageStatsBody(
                            state = current,
                            onRange = { current = current.copy(filter = current.filter.copy(range = it)) },
                            onProvider = { current = current.copy(filter = current.filter.copy(providerId = it, modelKey = null)) },
                            onModel = { current = current.copy(filter = current.filter.copy(modelKey = it)) },
                            onGrouping = { current = current.copy(filter = current.filter.copy(grouping = it)) },
                            onReset = { resetCount++; current = current.copy(filter = UsageFilter()) },
                            onRetry = { current = current.copy(error = false) },
                        )
                    }
                }
            }
        }
    }

    private fun screenshot(name: String) {
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?.let { java.io.File(it).apply { mkdirs() } } ?: context.getExternalFilesDir(null)!!
        output.resolve("$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun cacheReuseIsVisibleInSummaryAndCollapsedDetailsWithHistoryExplanation() {
        current = current.copy(
            cacheReuse = CacheReuseTotals(9500, 10000, 2),
            cacheReuseRows = mapOf("p1" to CacheReuseTotals(4800, 5000, 1)),
        )
        showPage()
        compose.onNodeWithText(String.format("%.1f%%", 95.0)).assertIsDisplayed()
        compose.onNodeWithText("2 次有效请求").assertIsDisplayed()
        screenshot("stats-cache-reuse-summary")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("展开主力渠道详情"))
        compose.onNodeWithText(String.format("%.1f%%", 96.0), substring = true).assertIsDisplayed()
        compose.onNodeWithText("1 次有效请求", substring = true).assertIsDisplayed()
        screenshot("stats-cache-reuse-detail")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("统计说明"))
        compose.onNodeWithText("统计说明").performClick()
        compose.onNodeWithText("更早缺少关联数据的记录无法可靠回算", substring = true).assertExists()
        compose.onNodeWithText("知道了").performClick()
    }

    @Test
    fun cacheReuseKeepsUnknownZeroAndAboveOneDistinctOnNarrowDarkScreen() {
        current = current.copy(rows = emptyList())
        showPage(dark = true, fontScale = 1.5f, narrow = true)
        compose.onNodeWithText("缓存复用效率").assertIsDisplayed()
        compose.onNodeWithText("0 次有效请求").assertIsDisplayed()
        compose.runOnIdle { current = current.copy(cacheReuse = CacheReuseTotals(0, 5000, 1)) }
        compose.onNodeWithText(String.format("%.1f%%", 0.0)).assertIsDisplayed()
        compose.runOnIdle { current = current.copy(cacheReuse = CacheReuseTotals(5500, 5000, 1)) }
        compose.onNodeWithText(String.format("%.1f%%", 110.0)).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("缓存复用效率").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        screenshot("stats-cache-reuse-narrow-dark")
        assertFalse(
            "Reuse label overflows: size=${layout.size}, constraints=${layout.layoutInput.constraints}, " +
                "width=${layout.didOverflowWidth}, height=${layout.didOverflowHeight}, lines=${layout.lineCount}",
            layout.hasVisualOverflow,
        )
    }

    @Test
    fun summaryAndCollapsedDetailsKeepCacheHitRateVisible() {
        showPage()
        compose.onNodeWithText(String.format("%.2fm", 1.05)).assertIsDisplayed()
        compose.onNodeWithText(String.format("%.1f%%", 77.5)).assertIsDisplayed()
        screenshot("stats-summary")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("展开主力渠道详情"))
        compose.onNodeWithText(String.format("%.1f%%", 80.0)).assertIsDisplayed()
        screenshot("stats-detail-collapsed")
        compose.onNodeWithContentDescription("展开主力渠道详情").performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("收起主力渠道详情"))
        compose.onNodeWithContentDescription("收起主力渠道详情").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        val input = compose.onNodeWithText(usageTokens(760000), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val output = compose.onNodeWithText(usageTokens(40000), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("Expanded metric columns overlap: $input / $output", input.right < output.left)
        screenshot("stats-detail-expanded")
    }

    private fun showCompactDetail(totals: UsageTotals, fontScale: Float = 1f, dark: Boolean = false) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MaterialExpressiveTheme(colorScheme = PresetThemes[0].getColorScheme(dark), typography = Typography) {
                    Box(modifier = Modifier.width(320.dp)) {
                        UsageDetailRow(
                            UsageRow("compact", "测试渠道", "1 个模型", totals),
                            cacheReuse = CacheReuseTotals(900, 1000, 1),
                        )
                    }
                }
            }
        }
    }

    private fun assertCompactMetrics(totals: UsageTotals) {
        val labels = listOf("累计 Token", "缓存命中率", "平均首字响应")
        val values = listOf(usageTotal(totals), usageCacheRate(totals), usageFirstTokenTime(totals))
        for (texts in listOf(labels, values)) {
            val bounds = texts.map { text ->
                val node = compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                assertEquals("$text should occupy one line", 1, layouts.single().lineCount)
                assertFalse("$text should fit its column", layouts.single().hasVisualOverflow)
                node.fetchSemanticsNode().boundsInRoot
            }
            bounds.zipWithNext().forEach { (left, right) ->
                assertEquals("Metrics should share a row", left.top, right.top, 1f)
                assertTrue("Metric columns should not overlap", left.right < right.left)
            }
        }
    }

    @Test
    fun collapsedDetailsShowThreeMetricsOnOneRow() {
        val totals = groups.first().totals.copy(totalTokens = 827771)
        showCompactDetail(totals)
        assertCompactMetrics(totals)
        screenshot("stats-three-metrics")
    }

    @Test
    fun compactMetricsFitLargeTextAndMissingTimingOnNarrowDarkScreen() {
        val totals = groups.first().totals.copy(firstTokenTotalMs = 0, firstTokenSamples = 0)
        showCompactDetail(totals, fontScale = 1.5f, dark = true)
        assertCompactMetrics(totals)
        screenshot("stats-three-metrics-large-text-dark")
    }

    @Test
    fun cacheRateUsesAllInputTokensEvenWhenSomeRequestsDoNotReportCacheReads() {
        current = current.copy(totals = UsageTotals(
            requests = 2, usageReports = 2, cacheReports = 1, inputTokens = 10000, cacheTokens = 600,
        ), rows = emptyList())
        showPage()
        compose.onNodeWithText("缓存命中率").assertIsDisplayed()
        compose.onNodeWithText(String.format("%.1f%%", 6.0)).assertIsDisplayed()
        compose.onNodeWithText("Token 加权命中率").assertDoesNotExist()
    }

    @Test
    fun providerSearchDistinguishesSameNamesAndKeepsSelection() {
        current = current.copy(providers = listOf(
            UsageOption("p1", "8888", "one.example · 配置 1", 1_250_000_000),
            UsageOption("p2", "8888", "two.example · 配置 2", 249244),
        ))
        showPage()
        compose.onNodeWithText("全部供应商").performClick()
        compose.onNodeWithText("选择供应商").assertIsDisplayed()
        compose.onNode(hasText(String.format("%.2fB Token", 1.25), substring = true)).assertIsDisplayed()
        screenshot("stats-provider-picker")
        compose.onNode(hasSetTextAction()).performTextInput("two.example")
        compose.onNodeWithText("8888").performClick()
        assertEquals("p2", current.filter.providerId)
        compose.onNodeWithText("8888 · two.example · 配置 2").assertIsDisplayed().performClick()
        compose.onNode(hasText("8888") and hasText("two.example · 配置 2", substring = true)).assertIsSelected()
    }

    @Test
    fun emptyStateResetsFiltersWithoutRenderingAnEmptyMetricsCard() {
        current = current.copy(totals = UsageTotals(), rows = emptyList(), filter = UsageFilter(providerId = "p1"))
        showPage()
        compose.onNodeWithText("当前筛选下暂无请求记录").assertIsDisplayed()
        compose.onNodeWithText("用量汇总").assertDoesNotExist()
        screenshot("stats-empty")
        compose.onAllNodesWithText("重置筛选").onLast().performClick()
        assertEquals(1, resetCount)
        assertEquals(UsageFilter(), current.filter)
    }

    @Test
    fun pendingDateQueryDoesNotExposeOldProviderUsage() {
        current = current.copy(loading = true)
        showPage()
        compose.onNodeWithText("全部供应商").assertIsNotEnabled()
        compose.onNodeWithText("全部模型").assertIsNotEnabled()
        compose.onNodeWithText("用量汇总").assertDoesNotExist()
    }

    @Test
    fun missingReportsAndZeroHitsRemainDistinct() {
        current = current.copy(totals = UsageTotals(requests = 1), rows = emptyList())
        showPage()
        compose.onNodeWithText(String.format("%.1f%%", 0.0)).assertDoesNotExist()
        screenshot("stats-unreported")
        compose.runOnIdle {
            current = current.copy(totals = UsageTotals(requests = 1, usageReports = 1, cacheReports = 1, inputTokens = 100))
        }
        compose.onNodeWithText(String.format("%.1f%%", 0.0)).assertIsDisplayed()
    }

    @Test
    fun narrowDarkScreenWithLargeTextCanReachMetricsAndHelp() {
        showPage(dark = true, fontScale = 1.5f, narrow = true)
        val summaryRate = hasText("缓存命中率") and !hasClickAction()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(summaryRate)
        compose.onNode(summaryRate).assertIsDisplayed()
        compose.onNodeWithText(String.format("%.1f%%", 77.5)).assertIsDisplayed()
        screenshot("stats-large-text-dark")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("统计说明"))
        compose.onNodeWithText("统计说明").performClick()
        compose.onNodeWithText("知道了").assertIsDisplayed()
        screenshot("stats-help")
        compose.onNodeWithText("知道了").performClick()
    }
}
