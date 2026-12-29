package me.rerere.rikkahub.ui.pages.setting

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.navigation3.runtime.NavKey
import androidx.test.platform.app.InstrumentationRegistry
import com.dokar.sonner.rememberToasterState
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.DEFAULT_SETTINGS_ITEM_ORDER
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class SettingsOrderInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val configuration get() = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
    private val localizedContext get() = context.createConfigurationContext(configuration)
    private fun text(id: Int) = localizedContext.getString(id)
    private var current by mutableStateOf(Settings(
        providers = listOf(ProviderSetting.OpenAI(models = listOf(Model(modelId = "test")))),
    ))
    private var saveCount = 0
    private var failSave = false
    private var saveGate: CompletableDeferred<Unit>? = null

    private fun showPage() {
        compose.setContent {
            val navigator = remember { Navigator(mutableStateListOf<NavKey>(Screen.Setting)) }
            CompositionLocalProvider(
                LocalNavController provides navigator,
                LocalToaster provides rememberToasterState(),
                LocalContext provides localizedContext,
                LocalConfiguration provides configuration,
            ) {
                MaterialExpressiveTheme(
                    colorScheme = PresetThemes[0].getColorScheme(dark = false),
                    typography = Typography,
                ) {
                    SettingsPageContent(
                        settings = current,
                        onSaveOrder = { order ->
                            saveGate?.await()
                            if (failSave) throw IOException("Test write failure")
                            saveCount++
                            current = current.copy(settingsItemOrder = order)
                        },
                        countChatFiles = { 0 to 0L },
                    )
                }
            }
        }
    }

    private fun click(id: Int) {
        compose.onNodeWithText(text(id)).performClick()
        compose.waitForIdle()
    }
    private fun top(id: Int) = compose.onNodeWithText(text(id)).fetchSemanticsNode().boundsInRoot.top

    private fun moveProviderDown() {
        val handle = localizedContext.getString(R.string.setting_page_drag_item, text(R.string.setting_page_providers))
        val actions = compose.onNodeWithContentDescription(handle).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle {
            assertTrue(actions.first { it.label == text(R.string.setting_page_move_down) }.action())
        }
    }

    private fun screenshot(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        context.getExternalFilesDir(null)!!.resolve("$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun defaultOrderAndSortLayout() {
        showPage()
        assertTrue(top(R.string.setting_page_providers) < top(R.string.setting_page_assistant))
        assertTrue(top(R.string.setting_page_assistant) < top(R.string.setting_page_default_model))
        assertTrue(top(R.string.setting_page_default_model) < top(R.string.setting_page_preferences_general))
        compose.onNodeWithText(text(R.string.setting_page_general_settings)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.setting_page_model_and_services)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.setting_page_data_settings)).assertDoesNotExist()
        screenshot("settings-order-default")
        click(R.string.setting_page_sort)
        compose.onNodeWithText(text(R.string.cancel)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.setting_page_sort_done)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.setting_page_restore_order)).assertIsDisplayed()
        screenshot("settings-order-edit")
    }

    @Test
    fun dragOnlyPersistsAfterDone() {
        showPage()
        click(R.string.setting_page_sort)
        val offset = top(R.string.setting_page_providers) - top(R.string.setting_page_assistant)
        val handle = localizedContext.getString(R.string.setting_page_drag_item, text(R.string.setting_page_assistant))
        compose.onNodeWithContentDescription(handle).performTouchInput {
            swipe(center, center + Offset(0f, offset), durationMillis = 800)
        }
        compose.waitForIdle()
        assertTrue(top(R.string.setting_page_assistant) < top(R.string.setting_page_providers))
        assertEquals(0, saveCount)
        click(R.string.setting_page_sort_done)
        compose.onNodeWithText(text(R.string.setting_page_sort)).assertIsDisplayed()
        assertEquals(1, saveCount)
        assertEquals("assistants", current.settingsItemOrder.first())
    }

    @Test
    fun draggingAtBottomEdgeScrollsThroughTheList() {
        showPage()
        click(R.string.setting_page_sort)
        val handle = localizedContext.getString(R.string.setting_page_drag_item, text(R.string.setting_page_providers))
        val rootBounds = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val start = compose.onNodeWithContentDescription(handle).fetchSemanticsNode().boundsInRoot.center - rootBounds.topLeft
        val end = Offset(start.x, top(R.string.setting_page_restore_order) - rootBounds.top - 16f)
        compose.onRoot().performTouchInput {
            down(start)
            repeat(30) { step ->
                moveTo(start + (end - start) * ((step + 1) / 30f), delayMillis = 26)
            }
        }
        val scrollRange = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        compose.waitUntil(timeoutMillis = 10_000) { scrollRange.value() > 2f }
        screenshot("settings-order-edge-held")
        val scrollPosition = scrollRange.value()
        compose.onRoot().performTouchInput { up() }
        click(R.string.setting_page_sort_done)
        assertTrue("Saved order: ${current.settingsItemOrder}; root=$rootBounds; start=$start; end=$end; scroll=$scrollPosition", current.settingsItemOrder.indexOf("providers") >= 6)
    }

    @Test
    fun cancelAndBackDiscardDraft() {
        showPage()
        repeat(2) { attempt ->
            click(R.string.setting_page_sort)
            moveProviderDown()
            assertTrue(top(R.string.setting_page_assistant) < top(R.string.setting_page_providers))
            if (attempt == 0) click(R.string.cancel) else {
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitForIdle()
            }
            assertTrue(top(R.string.setting_page_providers) < top(R.string.setting_page_assistant))
            assertEquals(0, saveCount)
        }
    }

    @Test
    fun restoreDefaultsCanBeCancelledOrSaved() {
        val custom = listOf("assistants", "providers") + DEFAULT_SETTINGS_ITEM_ORDER.drop(2)
        current = current.copy(settingsItemOrder = custom)
        showPage()
        click(R.string.setting_page_sort)
        click(R.string.setting_page_restore_order)
        assertTrue(top(R.string.setting_page_providers) < top(R.string.setting_page_assistant))
        click(R.string.cancel)
        assertEquals(custom, current.settingsItemOrder)
        click(R.string.setting_page_sort)
        click(R.string.setting_page_restore_order)
        click(R.string.setting_page_sort_done)
        assertEquals(DEFAULT_SETTINGS_ITEM_ORDER, current.settingsItemOrder)
    }

    @Test
    fun failedSaveKeepsDraftForRetry() {
        failSave = true
        showPage()
        click(R.string.setting_page_sort)
        moveProviderDown()
        click(R.string.setting_page_sort_done)
        compose.onNodeWithText(text(R.string.setting_page_sort_done)).assertIsDisplayed()
        assertEquals(0, saveCount)
        assertTrue(top(R.string.setting_page_assistant) < top(R.string.setting_page_providers))
        failSave = false
        click(R.string.setting_page_sort_done)
        assertEquals("assistants", current.settingsItemOrder.first())
    }

    @Test
    fun scrollCanReachLastEntryAndSaveFinishesBeforeLeavingSortMode() {
        saveGate = CompletableDeferred()
        showPage()
        click(R.string.setting_page_sort)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text(R.string.setting_page_chat_log)))
        compose.onNodeWithText(text(R.string.setting_page_chat_log)).assertIsDisplayed()
        screenshot("settings-order-bottom")
        click(R.string.setting_page_sort_done)
        compose.onNodeWithText(text(R.string.setting_page_saving_order)).assertIsDisplayed()
        assertEquals(0, saveCount)
        compose.runOnIdle { saveGate!!.complete(Unit) }
        compose.onNodeWithText(text(R.string.setting_page_sort)).assertIsDisplayed()
        assertEquals(1, saveCount)
    }
}
