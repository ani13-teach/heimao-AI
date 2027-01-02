package me.rerere.rikkahub.ui.pages.setting

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class AggregateModelTimeoutInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)
    private var seconds by mutableIntStateOf(300)
    private var saves = 0

    private fun show(fontScale: Float = 1f) {
        compose.setContent {
            MaterialExpressiveTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    Box(Modifier.width(320.dp)) {
                        AggregateModelTimeoutSetting(seconds, { seconds = it; saves++ })
                    }
                }
            }
        }
    }

    @Test fun defaultValueCanBeEditedSavedAndReopened() {
        show()
        compose.onNodeWithText("300 秒").assertIsDisplayed()
        compose.onNodeWithText("聚合模型超时重试时间").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("789")
        compose.onNodeWithText("保存").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("789 秒").assertIsDisplayed()
        compose.onNodeWithText("聚合模型超时重试时间").performClick()
        compose.onNodeWithText("789").assertIsDisplayed()
        compose.runOnIdle { assertEquals(789, seconds); assertEquals(1, saves) }
    }

    @Test fun invalidInputCannotSaveAndCancelPreservesTheStoredTime() {
        show()
        compose.onNodeWithText("聚合模型超时重试时间").performClick()
        for (value in listOf("", "0", "-1", "abc", "2147483648")) {
            compose.onNode(hasSetTextAction()).performTextReplacement(value)
            compose.onNodeWithText("保存").assertIsNotEnabled()
            compose.onNodeWithText("请输入大于 0 的整数秒数").assertIsDisplayed()
        }
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("300 秒").assertIsDisplayed()
        compose.runOnIdle { assertEquals(300, seconds); assertEquals(0, saves) }
    }

    @Test fun narrowLayoutAndLargeFontKeepTitleValueAndActionsVisible() {
        show(fontScale = 1.5f)
        compose.onNodeWithText("聚合模型超时重试时间").assertIsDisplayed().performClick()
        compose.onNodeWithText("时间（秒）").assertIsDisplayed()
        compose.onNodeWithText("保存").assertIsDisplayed()
        compose.onNodeWithText("取消").assertIsDisplayed().performClick()
        compose.onNodeWithText("300 秒").assertIsDisplayed()
    }
}
