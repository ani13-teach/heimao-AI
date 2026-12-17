package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.navigation3.runtime.NavKey
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.Typography
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext
import java.io.File

class WorkspaceExperienceInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowBrowserShowsAllFilesSearchesAndRefreshesExternalChanges(): Unit = runBlocking {
        val koin = GlobalContext.get()
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("ux-browser-${System.nanoTime()}")
        val root = koin.get<WorkspaceManager>().filesDir(workspace.root)
        repeat(520) { File(root, "record-${it.toString().padStart(4, '0')}.txt").writeText("row $it") }
        val store = ViewModelStore()
        lateinit var vm: WorkspaceDetailVM
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                vm = WorkspaceDetailVM(workspace.id, repo)
                store.put("browser", vm)
            }
            compose.setContent {
                MaterialExpressiveTheme(colorScheme = lightColorScheme(), typography = Typography) {
                    Surface(Modifier.width(320.dp).fillMaxHeight()) {
                        val state by vm.state.collectAsState()
                        WorkspaceBrowser(state, vm, {}, {}, {}, {}, {})
                    }
                }
            }
            compose.waitUntil(15000) { !vm.state.value.loading && vm.state.value.totalEntries == 520 }
            compose.onNodeWithText("520 项").assertIsDisplayed()
            screenshot("workspace-browser-light-320.png")
            compose.onNode(hasSetTextAction()).performTextInput("0519")
            compose.waitUntil(15000) { !vm.state.value.loading && vm.state.value.entries.singleOrNull()?.name == "record-0519.txt" }
            compose.onNodeWithText("record-0519.txt").assertIsDisplayed()
            compose.onNodeWithText("record-0519.txt").performTouchInput { longClick() }
            compose.onNodeWithText("已选 1 项").assertIsDisplayed()
            compose.onNodeWithText("取消").performClick()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { vm.watchDirectory() }
            File(root, "new-0519.txt").writeText("external")
            compose.waitUntil(15000) { vm.state.value.entries.any { it.name == "new-0519.txt" } }
            assertEquals(2, vm.state.value.totalEntries)
            compose.onNodeWithText("new-0519.txt").assertIsDisplayed()
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
            repo.delete(workspace.id)
        }
    }

    @Test fun darkBrowserSupportsCreateRenameAndBatchMove(): Unit = runBlocking {
        val koin = GlobalContext.get()
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("ux-manage-${System.nanoTime()}")
        repo.writeText(workspace.id, "报告-很长的中文名称-用于检查窄屏显示.txt", "content", false)
        repo.createDirectory(workspace.id, "归档")
        val store = ViewModelStore()
        lateinit var vm: WorkspaceDetailVM
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                vm = WorkspaceDetailVM(workspace.id, repo)
                store.put("browser", vm)
            }
            compose.setContent {
                MaterialExpressiveTheme(colorScheme = darkColorScheme(), typography = Typography) {
                    Surface(Modifier.width(320.dp).fillMaxHeight()) {
                        val state by vm.state.collectAsState()
                        WorkspaceBrowser(state, vm, {}, {}, {}, {}, {})
                    }
                }
            }
            compose.waitUntil(15000) { vm.state.value.entries.size == 2 && !vm.state.value.loading }
            screenshot("workspace-browser-dark-320.png")
            compose.onNodeWithText("新建").performClick()
            compose.onNodeWithText("文件").performClick()
            compose.onNodeWithText("名称").performTextInput("draft.md")
            compose.onNodeWithText("确定").performClick()
            compose.waitUntil(15000) { vm.state.value.entries.any { it.name == "draft.md" } }
            val draft = vm.state.value.entries.first { it.name == "draft.md" }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { vm.rename(draft, "renamed.md") }
            compose.waitUntil(15000) { vm.state.value.entries.any { it.name == "renamed.md" } }
            val renamed = vm.state.value.entries.first { it.name == "renamed.md" }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { vm.toggleSelection(renamed); vm.moveSelected("归档") }
            compose.waitUntil(15000) { !vm.state.value.operationBusy && vm.state.value.entries.none { it.name == "renamed.md" } }
            assertEquals("", repo.readText(workspace.id, "归档/renamed.md"))
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
            repo.delete(workspace.id)
        }
    }

    @Test fun editorKeepsUnsavedDraftAndShowsConflictingDiskChanges(): Unit = runBlocking {
        val repo = GlobalContext.get().get<WorkspaceRepository>()
        val workspace = repo.create("ux-editor-${System.nanoTime()}")
        repo.writeText(workspace.id, "note.txt", "original", false)
        val stack = mutableStateListOf<NavKey>(Screen.Workspaces, Screen.WorkspaceFileEditor(workspace.id, "FILES", "note.txt"))
        try {
            compose.setContent {
                MaterialExpressiveTheme(colorScheme = lightColorScheme(), typography = Typography) {
                    CompositionLocalProvider(LocalNavController provides Navigator(stack)) {
                        WorkspaceFileEditorPage(workspace.id, WorkspaceStorageArea.FILES, "note.txt")
                    }
                }
            }
            compose.waitUntil(15000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
            compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("my unsaved draft")
            compose.onNodeWithText("未保存").assertIsDisplayed()
            compose.onNode(hasContentDescription("返回") or hasContentDescription("Back")).performClick()
            compose.onNodeWithText("保存修改？").assertIsDisplayed()
            compose.onNodeWithText("继续编辑").performClick()
            assertEquals(2, stack.size)
            repo.writeText(workspace.id, "note.txt", "AI changed disk", true)
            compose.onNodeWithText("保存", useUnmergedTree = true).performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithText("文件已被其他操作修改").fetchSemanticsNodes().isNotEmpty() }
            screenshot("workspace-editor-conflict.png")
            assertEquals("AI changed disk", repo.readText(workspace.id, "note.txt"))
            compose.onNodeWithText("保留草稿").performClick()
            compose.onNodeWithText("保存", useUnmergedTree = true).performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithText("已保存").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("my unsaved draft", repo.readText(workspace.id, "note.txt"))
        } finally { repo.delete(workspace.id) }
    }

    @Test fun previewsMarkdownCsvAndLargeLogs(): Unit = runBlocking {
        val repo = GlobalContext.get().get<WorkspaceRepository>()
        val workspace = repo.create("ux-preview-${System.nanoTime()}")
        repo.writeText(workspace.id, "report.md", "# 工作报告\n\n本周完成设备调试。\n\n- 检查产物\n- 分享文件", false)
        repo.writeText(workspace.id, "report.csv", "姓名,结果\n张三,\"你好,世界\"\n李四,完成", false)
        repo.writeText(workspace.id, "large.log", "日志条目中文🙂\n".repeat(40000), false)
        val current = mutableStateOf("report.md")
        val stack = mutableStateListOf<NavKey>(Screen.Workspaces, Screen.WorkspaceDetail(workspace.id))
        try {
            compose.setContent {
                MaterialExpressiveTheme(colorScheme = darkColorScheme(), typography = Typography) {
                    CompositionLocalProvider(LocalNavController provides Navigator(stack), me.rerere.rikkahub.ui.context.LocalSettings provides me.rerere.rikkahub.data.datastore.Settings()) {
                        key(current.value) { WorkspaceFileEditorPage(workspace.id, WorkspaceStorageArea.FILES, current.value) }
                    }
                }
            }
            compose.waitUntil(15000) { compose.onAllNodesWithText("工作报告", substring = true).fetchSemanticsNodes().isNotEmpty() }
            screenshot("workspace-preview-markdown-dark.png")
            compose.runOnIdle { current.value = "report.csv" }
            compose.waitUntil(15000) { compose.onAllNodesWithText("张三").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("你好,世界").assertIsDisplayed()
            screenshot("workspace-preview-csv-dark.png")
            compose.runOnIdle { current.value = "large.log" }
            compose.waitUntil(15000) { compose.onAllNodesWithText("分页阅读").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("下一页").performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithText("第 2 页").fetchSemanticsNodes().isNotEmpty() }
            screenshot("workspace-preview-large-log.png")
        } finally { repo.delete(workspace.id) }
    }

    @Test fun terminalRunsInTheSelectedDirectory(): Unit = runBlocking {
        val repo = GlobalContext.get().get<WorkspaceRepository>()
        val workspace = repo.create("ux-terminal-${System.nanoTime()}")
        repo.createDirectory(workspace.id, "项目")
        val stack = mutableStateListOf<NavKey>(Screen.Workspaces, Screen.WorkspaceTerminal(workspace.id, "项目"))
        try {
            compose.setContent {
                MaterialExpressiveTheme(colorScheme = lightColorScheme(), typography = Typography) {
                    CompositionLocalProvider(LocalNavController provides Navigator(stack)) { WorkspaceTerminalPage(workspace.id, "项目") }
                }
            }
            compose.waitUntil(15000) { compose.onAllNodes(hasSetTextAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("目录：/workspace/项目").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).performTextInput("pwd")
            compose.onNodeWithText("执行", useUnmergedTree = true).performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithText("退出码：0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("/workspace/项目\n").assertExists()
            screenshot("workspace-terminal-directory.png")
        } finally { repo.delete(workspace.id) }
    }

    @Test fun chatFileSummariesShowContentWithoutArtifactActions() {
        val metadata = kotlinx.serialization.json.buildJsonObject {
            put("workspace_id", kotlinx.serialization.json.JsonPrimitive("original-workspace"))
            put("workspace_path", kotlinx.serialization.json.JsonPrimitive("output/result.csv"))
            put("diff", kotlinx.serialization.json.JsonPrimitive("@@ -1 +1 @@\n-old value\n+updated value"))
        }
        val arguments = kotlinx.serialization.json.buildJsonObject {
            put("path", kotlinx.serialization.json.JsonPrimitive("/workspace/output/result.csv"))
            put("text", kotlinx.serialization.json.JsonPrimitive("name,value\n中文,1"))
        }
        val editTool = me.rerere.ai.ui.UIMessagePart.Tool("edit-call", "workspace_edit_file", arguments.toString(),
            output = listOf(me.rerere.ai.ui.UIMessagePart.Text("{}", metadata = metadata)))
        val writeTool = me.rerere.ai.ui.UIMessagePart.Tool("write-call", "workspace_write_file", arguments.toString(),
            output = listOf(me.rerere.ai.ui.UIMessagePart.Text("{}", metadata = metadata)))
        val content = kotlinx.serialization.json.JsonObject(emptyMap())
        compose.setContent {
            MaterialExpressiveTheme(colorScheme = lightColorScheme(), typography = Typography) {
                Surface(Modifier.width(320.dp)) {
                    Column {
                        me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry.resolve(editTool.toolName)
                            .Summary(me.rerere.rikkahub.ui.components.message.tools.ToolUIContext(editTool, arguments, content, false))
                        me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry.resolve(writeTool.toolName)
                            .Summary(me.rerere.rikkahub.ui.components.message.tools.ToolUIContext(writeTool, arguments, content, false))
                    }
                }
            }
        }
        compose.onNodeWithText("updated value", substring = true).assertIsDisplayed()
        compose.onNodeWithText("中文,1", substring = true).assertIsDisplayed()
        compose.onNodeWithText("打开文件").assertDoesNotExist()
        compose.onNodeWithText("所在目录").assertDoesNotExist()
        compose.onNodeWithText("分享").assertDoesNotExist()
        screenshot("workspace-chat-file-summaries-light-320.png")
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.cacheDir, name).outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
