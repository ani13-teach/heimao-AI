package me.rerere.rikkahub.ui.pages.chatlog

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import me.rerere.rikkahub.data.log.ToolCallInput
import me.rerere.rikkahub.data.log.ToolFailureStage
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ToolCallInputInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowLightViewExpandsAndCopiesFullInput() = checkView(false, 320)
    @Test fun darkViewExpandsAndCopiesFullInput() = checkView(true, 390)

    private fun checkView(dark: Boolean, width: Int) {
        val raw = """{ "path":"/workspace/项目/配置.txt", "edits":[{"oldText":"旧内容\n第二行","newText":"${"新内容".repeat(1500)}完整尾部"}] }"""
        val input = ToolCallInput(raw, """{"path":"/workspace/项目/配置.txt","oldText":"旧内容","newText":"新内容"}""",
            callId = "call-123456789012345678901234567890", modelId = "test-model", stage = ToolFailureStage.EXECUTION)
        compose.setContent {
            MaterialExpressiveTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme(), typography = Typography) {
                Surface(Modifier.width(width.dp)) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("工具调用失败", style = MaterialTheme.typography.titleSmall)
                        ToolCallInputBody(input)
                    }
                }
            }
        }
        compose.onNodeWithText("模型原始输入").assertDoesNotExist()
        compose.onNodeWithText("展开调用参数").performClick()
        compose.onNodeWithText("复制模型原始输入").performScrollTo().performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(raw, clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        compose.onNodeWithText("处理后参数").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("复制处理后参数").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(input.executedInput, clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        compose.onNodeWithText("模型原始输入").performScrollTo()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.cacheDir, "tool-input-${if (dark) "dark" else "light"}-$width.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        compose.onNodeWithText("收起调用参数").performScrollTo().performClick()
        compose.onNodeWithText("模型原始输入").assertDoesNotExist()
    }
}
