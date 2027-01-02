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
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.usage.CacheReuseTotals
import me.rerere.rikkahub.data.usage.UsageTotals
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class CachePerformanceInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)
    private var state by mutableStateOf(UsageStatsState(
        loading = false,
        cacheReuse = CacheReuseTotals(900, 1000, 1),
        totals = UsageTotals(requests = 100, usageReports = 100, cacheReports = 100,
            inputTokens = 10000, cacheTokens = 8000, totalTokens = 11000,
            firstTokenTotalMs = 13920, firstTokenSamples = 2),
    ))
    private var retries = 0

    private fun show(narrow: Boolean = false) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, if (narrow) 1.5f else 1f)) {
                MaterialExpressiveTheme(colorScheme = PresetThemes[0].getColorScheme(narrow), typography = Typography) {
                    Surface(Modifier.then(if (narrow) Modifier.widthIn(max = 320.dp) else Modifier).fillMaxSize(),
                        color = MaterialTheme.colorScheme.surfaceContainer) {
                        UsageStatsBody(state, {}, {}, {}, {}, {}, { retries++ })
                    }
                }
            }
        }
    }

    private fun scroll(text: String) {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
    }

    private fun screenshot(name: String) {
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        compose.waitForIdle()
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val folder = File(directory).apply { mkdirs() }
        File(folder, name + ".png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun summaryShowsUsageMetricsAndCacheReuse() {
        show()
        scroll("平均首字响应")
        listOf("用量汇总", "统计说明", "累计 Token", usageTokens(11000), "缓存命中率",
            String.format("%.1f%%", 80.0), "平均首字响应", String.format("%.2f 秒", 6.96),
            "缓存复用效率", String.format("%.1f%%", 90.0), "1 次有效请求").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        val total = compose.onNodeWithText("累计 Token").fetchSemanticsNode().boundsInRoot
        val rate = compose.onNodeWithText("缓存命中率").fetchSemanticsNode().boundsInRoot
        val time = compose.onNodeWithText("平均首字响应").fetchSemanticsNode().boundsInRoot
        assertTrue(total.right < rate.left && rate.right < time.left)
        assertEquals(total.top, rate.top, 1f)
        assertEquals(total.top, time.top, 1f)
        listOf("单次命中率中位数", "前缀复用效率", "次有效样本", "输入 Token", "输出 Token", "缓存读取 Token",
            "次请求", "次用量上报", "次缓存上报", "次首字计时").forEach {
            compose.onNodeWithText(it, substring = true).assertDoesNotExist()
        }
        listOf("连续对话缓存表现", "缓存说明", "普通聊天", "工具续跑", "内部续跑",
            "全部连续请求", "严格 A", "宽松 A+B", "单次缓存命中率中位数").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
        screenshot("stats-summary-compact")
    }

    @Test
    fun narrowDarkLargeTextKeepsAllThreeMetricsReachable() {
        show(narrow = true)
        listOf("累计 Token", "缓存命中率", "平均首字响应", String.format("%.2f 秒", 6.96)).forEach {
            scroll(it)
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        val total = compose.onNodeWithText("累计 Token").fetchSemanticsNode().boundsInRoot
        val rate = compose.onNodeWithText("缓存命中率").fetchSemanticsNode().boundsInRoot
        val time = compose.onNodeWithText("平均首字响应").fetchSemanticsNode().boundsInRoot
        assertTrue(total.right < rate.left && rate.right < time.left)
        assertEquals(total.top, rate.top, 1f)
        assertEquals(total.top, time.top, 1f)
        scroll("缓存复用效率")
        compose.onNodeWithText("缓存复用效率").assertIsDisplayed()
        screenshot("stats-summary-compact-narrow")
    }

    @Test
    fun zeroAndMissingFirstTokenTimesRemainDistinct() {
        state = state.copy(totals = state.totals.copy(firstTokenTotalMs = 0))
        show()
        scroll("平均首字响应")
        compose.onNodeWithText(String.format("%.2f 秒", 0.0)).assertIsDisplayed()
        compose.runOnIdle { state = state.copy(totals = state.totals.copy(firstTokenSamples = 0)) }
        compose.onNodeWithText("暂无样本").assertIsDisplayed()
        compose.onNodeWithText(String.format("%.2f 秒", 0.0)).assertDoesNotExist()
    }

    @Test
    fun summaryHelpDescribesVisibleMetrics() {
        show()
        scroll("统计说明")
        compose.onNodeWithText("统计说明").performClick()
        compose.onNodeWithText("缓存命中率 =", substring = true).assertExists()
        compose.onNodeWithText("首字计时从", substring = true).assertExists()
        compose.onNodeWithText("单次命中率中位数", substring = true).assertDoesNotExist()
        compose.onNodeWithText("前缀复用效率", substring = true).assertDoesNotExist()
        compose.onNodeWithText("缓存复用效率 =", substring = true).assertExists()
        compose.onNodeWithText("更早缺少关联数据的记录无法可靠回算", substring = true).assertExists()
        compose.onNodeWithText("知道了").performClick()
    }

    @Test
    fun pendingAndFailedQueriesHidePreviousSummaryAndAllowRetry() {
        state = state.copy(loading = true)
        show()
        compose.onNodeWithText("用量汇总").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(loading = false, error = true) }
        compose.onNodeWithText("无法读取本机用量统计").assertIsDisplayed()
        compose.onNodeWithText("用量汇总").assertDoesNotExist()
        scroll("重试")
        compose.onNodeWithText("重试").performClick()
        assertEquals(1, retries)
    }
}
