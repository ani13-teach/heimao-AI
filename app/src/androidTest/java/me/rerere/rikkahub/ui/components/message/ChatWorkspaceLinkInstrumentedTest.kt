package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext

class ChatWorkspaceLinkInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nativeMessageOpensTheChineseFileInTheCurrentDirectory() = checkMessageLinks(false)

    @Test fun htmlMessageOpensTheChineseFileInTheCurrentDirectory() = checkMessageLinks(true)

    private fun checkMessageLinks(html: Boolean): Unit = runBlocking {
        val repository = GlobalContext.get().get<WorkspaceRepository>()
        val workspace = repository.create("chat-links-${System.nanoTime()}")
        val path = "docs/主动耦合技术支持_标准面试提问脚本与带教指南.md"
        val stack = mutableStateListOf<NavKey>(Screen.Workspaces)
        try {
            repository.writeText(workspace.id, "项目/$path", "# 面试指南", false)
            val prefix = if (html) "<span>完整版已保存至工作区</span>\n\n" else "完整版已保存至工作区\n\n"
            val message = MessageNode.of(UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("$prefix`$path`\n\n`/workspace/项目/docs/`")),
            ))
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalSettings provides Settings(),
                        LocalNavController provides Navigator(stack),
                    ) {
                        Surface(Modifier.width(320.dp)) {
                            Column {
                                ChatMessage(
                                    node = message,
                                    workspaceId = workspace.id,
                                    workspaceCwd = "/workspace/项目",
                                    onFork = {}, onRegenerate = {}, onEdit = {},
                                    onShare = {}, onDelete = {}, onUpdate = {},
                                )
                            }
                        }
                    }
                }
            }
            clickPath(path)
            compose.waitUntil(15000) { stack.size == 2 }
            assertEquals(Screen.WorkspaceFileEditor(workspace.id, "FILES", "项目/$path"), stack.last())
            compose.runOnIdle { stack.removeAt(stack.lastIndex) }
            clickPath("/workspace/项目/docs/")
            compose.waitUntil(15000) { stack.size == 2 }
            assertEquals(Screen.WorkspaceDetail(workspace.id, "项目/docs"), stack.last())
        } finally {
            repository.delete(workspace.id)
        }
    }

    private fun clickPath(path: String) {
        val node = compose.onNodeWithText(path, substring = true)
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val bounds = layout.getBoundingBox(layout.layoutInput.text.text.indexOf(path))
        node.performTouchInput { click(bounds.center) }
    }
}
