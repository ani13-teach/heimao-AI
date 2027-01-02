package me.rerere.rikkahub.ui.components.ai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.core.net.toFile
import androidx.core.net.toUri
import com.dokar.sonner.rememberToasterState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext

class LongTextInputInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val state = ChatInputState()
    private val longText = "长文本\n".repeat(9000)

    @After
    fun removeAttachments() {
        GlobalContext.get().get<FilesManager>().deleteChatFiles(
            state.messageContent.filterIsInstance<UIMessagePart.Document>().map { it.url.toUri() },
        )
    }

    @Test fun imeCommitConverts36kWithoutLeavingTextInTheField() = checkConversion(false, false)
    @Test fun clipboardPasteConverts36kWithoutDuplicateAttachments() = checkConversion(false, true)
    @Test fun fullScreenImeCommitUsesTheSameConversion() = checkConversion(true, false)
    @Test fun fullScreenClipboardPasteUsesTheSameConversion() = checkConversion(true, true)

    @Test
    fun disabledSettingLeavesLongTextInline() {
        showInput(enabled = false)
        compose.onNodeWithTag("chat_input").performTextInput(longText)
        compose.runOnIdle {
            assertEquals(longText, state.textContent.text.toString())
            assertTrue(state.messageContent.isEmpty())
            assertFalse(state.longTextInput.isImporting)
        }
    }

    private fun checkConversion(fullScreen: Boolean, clipboard: Boolean) {
        state.setMessageText("保留草稿")
        showInput(enabled = true)
        compose.onNodeWithTag("chat_input").performClick()
        val tag = if (fullScreen) {
            compose.onNodeWithTag("chat_input_fullscreen_button").performClick()
            "chat_input_fullscreen"
        } else "chat_input"
        val field = compose.onNodeWithTag(tag).assertIsDisplayed()
        if (clipboard) {
            compose.runOnIdle {
                val clipboardManager = compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboardManager.setPrimaryClip(ClipData.newPlainText("long input", longText))
            }
            field.performClick().performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.V)
                keyUp(Key.CtrlLeft)
            }
        } else {
            field.performTextInput(longText)
        }
        compose.waitUntil(15000) {
            state.messageContent.isNotEmpty() && !state.longTextInput.isImporting
        }
        compose.runOnIdle {
            assertEquals("保留草稿", state.textContent.text.toString())
            val document = state.messageContent.single() as UIMessagePart.Document
            assertEquals(longText, document.url.toUri().toFile().readText())
            assertFalse(state.isEmpty())
        }
    }

    private fun showInput(enabled: Boolean) {
        compose.setContent {
            MaterialExpressiveTheme(
                colorScheme = PresetThemes[0].getColorScheme(dark = false),
                typography = Typography,
            ) {
                CompositionLocalProvider(
                    LocalSettings provides Settings(displaySetting = DisplaySetting(
                        pasteLongTextAsFile = enabled, pasteLongTextThreshold = 1000,
                    )),
                    LocalToaster provides rememberToasterState(),
                ) {
                    Box(Modifier.width(360.dp)) {
                        TextInputRow(state = state, completionProviders = emptyList(), onSendMessage = {})
                    }
                }
            }
        }
    }
}
