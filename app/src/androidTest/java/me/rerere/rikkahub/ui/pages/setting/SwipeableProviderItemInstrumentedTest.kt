package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SwipeableProviderItemInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private val providerName = "测试供应商"
    private var deleteCount = 0
    private var archiveCount = 0
    private var openCount = 0
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun card() = compose.onNode(hasClickAction() and hasText(providerName))

    private fun showProvider(archived: Boolean = false, swipeEnabled: Boolean = true): Rect {
        val provider = ProviderSetting.OpenAI(name = providerName, archived = archived)
        compose.setContent {
            MaterialExpressiveTheme {
                Box(Modifier.padding(16.dp)) {
                    var deleted by remember { mutableStateOf(false) }
                    if (!deleted) {
                        SwipeableProviderItem(
                            provider = provider,
                            modifier = Modifier.fillMaxWidth().testTag("provider-row"),
                            swipeEnabled = swipeEnabled,
                            dragHandle = {},
                            onDelete = {
                                deleteCount++
                                deleted = true
                            },
                            onArchive = {
                                archiveCount++
                                deleted = true
                            },
                            onClick = { openCount++ },
                        )
                    }
                }
            }
        }
        return card().fetchSemanticsNode().boundsInRoot
    }

    private fun swipeToDelete() {
        compose.onNodeWithTag("provider-row").performTouchInput { swipeRight() }
        compose.onNode(isDialog()).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.confirm_delete)).assertIsDisplayed()
    }

    private fun swipeToArchive() {
        compose.onNodeWithTag("provider-row").performTouchInput { swipeLeft() }
        compose.onNode(isDialog()).assertIsDisplayed()
        compose.onNodeWithText("确认归档").assertIsDisplayed()
    }

    private fun assertRestored(original: Rect) {
        compose.onNode(isDialog()).assertDoesNotExist()
        card().assertIsDisplayed()
        val restored = card().fetchSemanticsNode().boundsInRoot
        assertEquals(original.left, restored.left, 1f)
        assertEquals(original.right, restored.right, 1f)
        assertEquals(0, deleteCount)
        assertEquals(0, archiveCount)
    }

    @Test
    fun cancelRestoresCardAndAllowsAnotherSwipe() {
        val original = showProvider()
        repeat(2) {
            swipeToDelete()
            compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
            assertRestored(original)
        }
        card().performClick()
        compose.runOnIdle { assertEquals(1, openCount) }
    }

    @Test
    fun backRestoresCardAndAllowsAnotherSwipe() {
        val original = showProvider()
        swipeToDelete()
        pressBack()
        assertRestored(original)
        swipeToDelete()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertRestored(original)
    }

    @Test
    fun confirmDeletesProviderOnce() {
        showProvider()
        swipeToDelete()
        compose.onNodeWithText(context.getString(R.string.delete)).performClick()
        compose.onNodeWithTag("provider-row").assertDoesNotExist()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, deleteCount)
            assertEquals(0, archiveCount)
        }
    }

    @Test
    fun cancelArchiveRestoresCardAndAllowsOppositeSwipe() {
        val original = showProvider()
        repeat(2) {
            swipeToArchive()
            compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
            assertRestored(original)
        }
        swipeToDelete()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertRestored(original)
        card().performClick()
        compose.runOnIdle { assertEquals(1, openCount) }
    }

    @Test
    fun backFromArchiveRestoresCardAndAllowsAnotherSwipe() {
        val original = showProvider()
        swipeToArchive()
        pressBack()
        assertRestored(original)
        swipeToArchive()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertRestored(original)
    }

    @Test
    fun confirmArchivesProviderOnceWithoutDeleting() {
        showProvider()
        swipeToArchive()
        compose.runOnIdle {
            assertEquals(0, archiveCount)
            assertEquals(0, deleteCount)
        }
        compose.onNodeWithText("归档").performClick()
        compose.onNodeWithTag("provider-row").assertDoesNotExist()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, archiveCount)
            assertEquals(0, deleteCount)
        }
    }

    @Test
    fun archivedProviderCannotBeArchivedAgainButCanBeDeleted() {
        val original = showProvider(archived = true)
        compose.onNodeWithTag("provider-row").performTouchInput { swipeLeft() }
        assertRestored(original)
        swipeToDelete()
        compose.onNodeWithText(context.getString(R.string.delete)).performClick()
        compose.runOnIdle {
            assertEquals(1, deleteCount)
            assertEquals(0, archiveCount)
        }
    }

    @Test
    fun draggingDisablesBothSwipeActions() {
        val original = showProvider(swipeEnabled = false)
        compose.onNodeWithTag("provider-row").performTouchInput { swipeLeft() }
        assertRestored(original)
        compose.onNodeWithTag("provider-row").performTouchInput { swipeRight() }
        assertRestored(original)
    }
}
