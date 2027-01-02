package me.rerere.rikkahub.ui.pages.chatlog

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import com.dokar.sonner.rememberToasterState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.*
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext

@OptIn(ExperimentalTestApi::class)
class ToolStatisticsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)

    @Test fun toolTabShowsAggregatesAndClearRemovesThem() {
        val logs = GlobalContext.get().get<ChatLogStore>()
        val settings = GlobalContext.get().get<SettingsStore>()
        val original = settings.settingsFlow.value.chatLogCategories
        val name = "mcp__long_service_name__web_search"
        runBlocking { settings.transformLatest { it.copy(chatLogCategories = setOf(ChatLogCategory.ERROR)) } }
        try {
            logs.finishTool(name, ToolCallInputContext(ToolCallInput("{}")))
            logs.finishTool(name, ToolCallInputContext(ToolCallInput("{}")), IllegalStateException("test"))
            compose.setContent {
                val navigator = remember { Navigator(mutableStateListOf<NavKey>(Screen.ChatLogs)) }
                CompositionLocalProvider(
                    LocalNavController provides navigator, LocalToaster provides rememberToasterState(),
                    LocalDensity provides Density(LocalDensity.current.density, 1.3f),
                ) {
                    MaterialExpressiveTheme { Box(Modifier.width(320.dp)) { ChatLogPage() } }
                }
            }
            compose.onNodeWithText("工具").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("成功 1 / 2", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("成功 1 / 2", substring = true).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(name).performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription(compose.activity.getString(me.rerere.rikkahub.R.string.chat_log_clear)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText("最近 24 小时暂无工具调用").performScrollTo().assertIsDisplayed()
        } finally {
            runBlocking { settings.transformLatest { it.copy(chatLogCategories = original) } }
        }
    }
}
