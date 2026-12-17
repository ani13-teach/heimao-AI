package me.rerere.rikkahub.data.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class WorkspaceArchiveFullBackupInstrumentedTest {
    @Test fun fullBackupRestoresFilesHomeAndAttachmentDeletions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".debug"))
        val koin = GlobalContext.get()
        val repository = koin.get<WorkspaceRepository>()
        assumeTrue("Requires an empty workspace catalog", repository.getAll().isEmpty())
        val service = koin.get<WorkspaceArchiveService>()
        val prefix = "portable-full-${UUID.randomUUID()}"
        val workspace = repository.create(prefix)
        val workspaces = File(context.filesDir, "workspaces")
        val files = File(workspaces, "${workspace.root}/files")
        val home = WorkspaceManager(workspaces, portableRuntime = true).runtimePaths(workspace.root).homeDir
        val upload = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() }
        val picture = File(upload, "$prefix.png")
        val staleAttachment = File(upload, "$prefix-stale.txt")
        val original = ByteArray(1024 * 1024) { (it % 251).toByte() }
        var archive: File? = null
        try {
            File(files, "saved.txt").writeText("saved files")
            File(home, "saved.txt").writeText("saved home")
            picture.writeBytes(original)
            val full = service.createBackupFile(includeDatabase = false, includeFiles = true)
            archive = full
            service.verifyBackupFile(full)
            ZipFile(full).use { zip ->
                assertNull(zip.getEntry("incremental.json"))
                val entry = zip.getEntry("${FileFolders.UPLOAD}/${picture.name}")
                assertArrayEquals(original, zip.getInputStream(entry).use { it.readBytes() })
            }
            repository.delete(workspace.id)
            picture.delete()
            staleAttachment.writeText("stale")
            service.restoreBackupFile(full, includeDatabase = false, includeFiles = true)
            assertEquals("saved files", File(files, "saved.txt").readText())
            assertEquals("saved home", File(home, "saved.txt").readText())
            assertArrayEquals(original, picture.readBytes())
            assertFalse(staleAttachment.exists())
        } finally {
            repository.delete(workspace.id)
            archive?.delete()
            picture.delete()
            staleAttachment.delete()
        }
    }
}
