package me.rerere.rikkahub.ui.pages.stats

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.usage.UsageFilter
import me.rerere.rikkahub.data.usage.UsageGroup
import me.rerere.rikkahub.data.usage.UsageOption
import me.rerere.rikkahub.data.usage.UsageTotals
import me.rerere.rikkahub.data.usage.usageProviderOptions
import me.rerere.rikkahub.data.usage.usageRows
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.assertEquals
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
            cacheInputTokens = 760000, reportedCacheTokens = 608000, firstTokenTotalMs = 265500, firstTokenSamples = 50,
        )),
        UsageGroup("p2", "备用渠道", "m2", "Model 2", "api-2", UsageTotals(
            requests = 18, usageReports = 17, cacheReports = 17, totalTokens = 249244,
            inputTokens = 227260, outputTokens = 21984, cacheTokens = 156993,
            cacheInputTokens = 227260, reportedCacheTokens = 156993, firstTokenTotalMs = 95580, firstTokenSamples = 18,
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
        context.getExternalFilesDir(null)!!.resolve("$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun summaryAndCollapsedDetailsKeepCacheHitRateVisible() {
        showPage()
        compose.onNodeWithText(usageCount(1_049_244)).assertIsDisplayed()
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
        val input = compose.onNodeWithText(usageCount(760000), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val output = compose.onNodeWithText(usageCount(40000), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("Expanded metric columns overlap: $input / $output", input.right < output.left)
        screenshot("stats-detail-expanded")
    }

    @Test
    fun providerSearchDistinguishesSameNamesAndKeepsSelection() {
        current = current.copy(providers = listOf(
            UsageOption("p1", "8888", "one.example · 配置 1", 800000),
            UsageOption("p2", "8888", "two.example · 配置 2", 249244),
        ))
        showPage()
        compose.onNodeWithText("全部供应商").performClick()
        compose.onNodeWithText("选择供应商").assertIsDisplayed()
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
            current = current.copy(totals = UsageTotals(requests = 1, usageReports = 1, cacheReports = 1, cacheInputTokens = 100))
        }
        compose.onNodeWithText(String.format("%.1f%%", 0.0)).assertIsDisplayed()
    }

    @Test
    fun narrowDarkScreenWithLargeTextCanReachMetricsAndHelp() {
        showPage(dark = true, fontScale = 1.5f, narrow = true)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("缓存命中率"))
        compose.onNodeWithText("缓存命中率").assertIsDisplayed()
        screenshot("stats-large-text-dark")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("统计说明"))
        compose.onNodeWithText("统计说明").performClick()
        compose.onNodeWithText("知道了").assertIsDisplayed()
        screenshot("stats-help")
        compose.onNodeWithText("知道了").performClick()
    }
}
