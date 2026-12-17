package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.theme.Typography
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext
import java.io.File

class WorkspaceFileImportInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun documentPickerAllowsMultipleFiles() {
        val intent = ActivityResultContracts.OpenMultipleDocuments().createIntent(context, arrayOf("*/*"))
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertTrue(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    }

    @Test fun selectionWaitsForConfirmationAndSupportsAddingRemovingAndCancelling(): Unit = runBlocking {
        withWorkspace { vm, root, sources ->
            val first = File(sources, "first.txt").apply { writeText("first") }
            val second = File(sources, "second.txt").apply { writeText("second") }
            instrumentation.runOnMainSync { vm.beginFileImport(); vm.addImportFiles(context.contentResolver, listOf(Uri.fromFile(first))) }
            waitForSelection(vm, 1)
            assertFalse(File(root, "first.txt").exists())
            compose.setContent {
                MaterialExpressiveTheme(colorScheme = lightColorScheme(), typography = Typography) {
                    val state by vm.state.collectAsState()
                    state.fileImport?.let {
                        WorkspaceFileImportDialog(it, state.importBusy, state.importCount, state.importPath,
                            onAdd = { vm.addImportFiles(context.contentResolver, listOf(Uri.fromFile(first), Uri.fromFile(second))) },
                            onRemove = vm::removeImportFile,
                            onConfirm = { vm.importFiles(context.contentResolver) },
                            onDismiss = vm::dismissFileImport)
                    }
                }
            }
            compose.onNodeWithText("导入文件（1）").assertIsDisplayed()
            compose.onNodeWithText("first.txt").assertIsDisplayed()
            compose.onNodeWithText("导入").assertIsEnabled()
            compose.onNodeWithText("继续添加").performClick()
            waitForSelection(vm, 2)
            assertFalse(File(root, "second.txt").exists())
            instrumentation.runOnMainSync { vm.addImportFiles(context.contentResolver, emptyList()) }
            assertEquals(2, vm.state.value.fileImport!!.files.size)
            compose.onNodeWithContentDescription("移除 first.txt").performClick()
            compose.onNodeWithText("导入文件（1）").assertIsDisplayed()
            compose.onNodeWithContentDescription("移除 second.txt").performClick()
            compose.onNodeWithText("导入").assertIsNotEnabled()
            compose.onNodeWithText("选择文件").assertIsDisplayed()
            compose.onNodeWithText("取消").performClick()
            assertNull(vm.state.value.fileImport)
            assertTrue(root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun batchImportKeepsDestinationAndRenamesCollisions(): Unit = runBlocking {
        withWorkspace { vm, root, sources ->
            File(root, "target").mkdirs()
            File(root, "other").mkdirs()
            File(root, "target/report.txt").writeText("existing")
            val first = File(sources, "one/report.txt").apply { parentFile!!.mkdirs(); writeText("one") }
            val second = File(sources, "two/report.txt").apply { parentFile!!.mkdirs(); writeText("two") }
            instrumentation.runOnMainSync {
                vm.navigateTo("target")
                vm.beginFileImport()
                vm.addImportFiles(context.contentResolver, listOf(Uri.fromFile(first), Uri.fromFile(second)))
            }
            waitForSelection(vm, 2)
            instrumentation.runOnMainSync { vm.navigateTo("other"); vm.importFiles(context.contentResolver) }
            compose.waitUntil(15000) { !vm.state.value.importBusy }
            assertNull(vm.state.value.fileImport)
            assertEquals(2, vm.state.value.importCount)
            assertEquals(setOf("existing", "one", "two"), File(root, "target").listFiles()!!.map { it.readText() }.toSet())
            assertTrue(File(root, "other").listFiles()!!.isEmpty())
        }
    }

    @Test fun failedFilesRemainForRetryWithoutImportingSuccessfulFilesAgain(): Unit = runBlocking {
        withWorkspace { vm, root, sources ->
            val good = File(sources, "good.txt").apply { writeText("good") }
            val missing = File(sources, "missing.txt")
            instrumentation.runOnMainSync {
                vm.beginFileImport()
                vm.addImportFiles(context.contentResolver, listOf(Uri.fromFile(missing), Uri.fromFile(good)))
            }
            waitForSelection(vm, 2)
            instrumentation.runOnMainSync { vm.importFiles(context.contentResolver) }
            compose.waitUntil(15000) { !vm.state.value.importBusy }
            assertEquals("good", File(root, "good.txt").readText())
            assertEquals(listOf(Uri.fromFile(missing)), vm.state.value.fileImport!!.files.map { it.uri })
            assertNotNull(vm.state.value.fileImport!!.error)
            missing.writeText("recovered")
            instrumentation.runOnMainSync { vm.importFiles(context.contentResolver) }
            compose.waitUntil(15000) { !vm.state.value.importBusy }
            assertNull(vm.state.value.fileImport)
            assertEquals(setOf("good.txt", "missing.txt"), root.listFiles()!!.map { it.name }.toSet())
        }
    }

    private fun waitForSelection(vm: WorkspaceDetailVM, count: Int) {
        compose.waitUntil(15000) { vm.state.value.fileImport?.let { !it.loading && it.files.size == count } == true }
    }

    private suspend fun withWorkspace(action: suspend (WorkspaceDetailVM, File, File) -> Unit) {
        val koin = GlobalContext.get()
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("file-import-test-${System.nanoTime()}")
        val root = koin.get<WorkspaceManager>().filesDir(workspace.root)
        val sources = File(context.cacheDir, "file-import-test-${System.nanoTime()}").apply { mkdirs() }
        val store = ViewModelStore()
        lateinit var vm: WorkspaceDetailVM
        try {
            instrumentation.runOnMainSync { vm = WorkspaceDetailVM(workspace.id, repo); store.put("import", vm) }
            action(vm, root, sources)
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            repo.delete(workspace.id)
            sources.deleteRecursively()
        }
    }
}
