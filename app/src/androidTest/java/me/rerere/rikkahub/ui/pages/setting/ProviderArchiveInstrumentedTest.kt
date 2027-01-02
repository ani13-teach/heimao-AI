package me.rerere.rikkahub.ui.pages.setting

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.navigation3.runtime.NavKey
import androidx.test.platform.app.InstrumentationRegistry
import com.dokar.sonner.rememberToasterState
import kotlinx.coroutines.Dispatchers
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.setProviderArchived
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.pages.setting.components.ProviderArchiveAction
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.Locale

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class ProviderArchiveInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)

    private val active = ProviderSetting.OpenAI(name = "当前供应商", models = listOf(Model(modelId = "test")))
    private val archived = ProviderSetting.Google(name = "归档供应商", enabled = false, archived = true)
    private var current by mutableStateOf(Settings(providers = listOf(active, archived)))
    private var deleteCount = 0

    private fun showPage() {
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
            val context = LocalContext.current.createConfigurationContext(configuration)
            val navigator = remember { Navigator(mutableStateListOf<NavKey>(Screen.SettingProvider)) }
            CompositionLocalProvider(
                LocalContext provides context,
                LocalActivityResultRegistryOwner provides compose.activity,
                LocalConfiguration provides configuration,
                LocalNavController provides navigator,
                LocalToaster provides rememberToasterState(),
            ) {
                MaterialExpressiveTheme(
                    colorScheme = PresetThemes[0].getColorScheme(dark = false),
                    typography = Typography,
                ) {
                    ProviderPageContent(
                        settings = current,
                        onAdd = { current = current.copy(providers = current.providers + it) },
                        onDelete = { deleteCount++ },
                        onSetArchived = { id, value -> current = current.setProviderArchived(id, value) },
                        onReorder = {},
                    )
                }
            }
        }
    }

    @Test
    fun tabsSearchAndRestorePreserveDisabledStateAndOrder() {
        showPage()
        compose.onNodeWithText(active.name).assertIsDisplayed()
        compose.onNodeWithText(archived.name).assertDoesNotExist()
        compose.onNodeWithText("已归档").performClick()
        compose.onNodeWithText(archived.name).assertIsDisplayed()
        compose.onNodeWithText(active.name).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("不存在")
        compose.onNodeWithText("没有匹配的供应商").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNodeWithText("恢复").performClick()
        compose.onNodeWithText("暂无已归档供应商").assertIsDisplayed()
        compose.onNodeWithText("当前").performClick()
        compose.onNodeWithText(active.name).assertIsDisplayed()
        compose.onNodeWithText(archived.name).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(active.id, archived.id), current.providers.map { it.id })
            assertFalse(current.providers.last().enabled)
            assertFalse(current.providers.last().archived)
            assertEquals(0, deleteCount)
        }
    }

    @Test
    fun swipeArchiveMovesProviderBetweenTabsAndPreservesConfiguration() {
        current = current.copy(providers = listOf(active.copy(enabled = false), archived))
        val before = current.providers
        showPage()
        compose.onNode(hasClickAction() and hasText(active.name)).performTouchInput { swipeLeft() }
        compose.onNodeWithText("确认归档").assertIsDisplayed()
        val cancel = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.cancel)
        compose.onNodeWithText(cancel).performClick()
        compose.runOnIdle { assertEquals(before, current.providers) }
        compose.onNode(hasClickAction() and hasText(active.name)).performTouchInput { swipeLeft() }
        compose.onNodeWithText("归档", substring = false).performClick()
        compose.onNodeWithText(active.name).assertDoesNotExist()
        compose.onNodeWithText("已归档").performClick()
        compose.onNodeWithText(active.name).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(before.map { it.copyProvider(archived = true) }, current.providers)
            assertEquals(0, deleteCount)
        }
        compose.onNode(hasClickAction() and hasText(active.name)).performTouchInput { swipeLeft() }
        compose.onNodeWithText("确认归档").assertDoesNotExist()
        compose.onAllNodesWithText("恢复")[0].performClick()
        compose.onNodeWithText("当前").performClick()
        compose.onNodeWithText(active.name).assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(before, current.providers) }
        compose.onNode(hasClickAction() and hasText(active.name)).performTouchInput { swipeLeft() }
        compose.onNodeWithText("确认归档").assertIsDisplayed()
        compose.onNodeWithText(cancel).performClick()
    }

    @Test
    fun archiveConfirmationCanBeCancelledAndConfirmedAndThenRestored() {
        compose.setContent {
            MaterialExpressiveTheme {
                Column {
                    ProviderArchiveAction(
                        provider = current.providers.first(),
                        references = listOf("默认模型", "聚合模型"),
                        onSetArchived = { current = current.setProviderArchived(active.id, it) },
                    )
                }
            }
        }
        compose.onNodeWithText("归档供应商").performClick()
        compose.onNodeWithText("当前用于：默认模型、聚合模型。", substring = true).assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertFalse(current.providers.first().archived) }
        compose.onNodeWithText("归档供应商").performClick()
        compose.onNodeWithText("归档", substring = false).performClick()
        compose.onNodeWithText("取消归档").assertIsDisplayed().performClick()
        compose.onNodeWithText("归档供应商").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(active, current.providers.first())
            assertEquals(archived, current.providers.last())
        }
    }
}
