package me.rerere.workspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

class WorkspaceDirectoryImportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fileSystem = WorkspaceFileSystem()

    private open class Document(
        override val name: String,
        private val data: ByteArray? = null,
        private val entries: List<WorkspaceImportDocument> = emptyList(),
    ) : WorkspaceImportDocument {
        override val isDirectory = data == null
        override fun children() = entries
        override fun openInputStream(): InputStream = ByteArrayInputStream(checkNotNull(data))
    }

    private fun folder(name: String, vararg entries: WorkspaceImportDocument) = Document(name, entries = entries.toList())
    private fun file(name: String, text: String) = Document(name, text.toByteArray())
    private fun assertNoStaging(root: File) {
        assertFalse(root.walkTopDown().any { it.name.startsWith(".workspace-import-") })
    }

    @Test fun importsNestedBinaryFilesAndEmptyDirectoriesAtCurrentPath() {
        val root = temporary.newFolder()
        File(root, "current").mkdir()
        val bytes = ByteArray(24_000) { it.toByte() }
        val source = folder("资料.v1", folder("子目录", Document("data.bin", bytes), folder("空目录")), file("说明.txt", "内容"))
        val result = fileSystem.importDirectory(root, "current", source)
        assertEquals("current/资料.v1", result.path)
        assertTrue(result.isDirectory)
        assertArrayEquals(bytes, File(root, "current/资料.v1/子目录/data.bin").readBytes())
        assertTrue(File(root, "current/资料.v1/子目录/空目录").isDirectory)
        assertEquals("内容", File(root, "current/资料.v1/说明.txt").readText())
        assertNoStaging(root)
    }

    @Test fun importsEmptyRootFolder() {
        val root = temporary.newFolder()
        fileSystem.importDirectory(root, "", folder("empty"))
        assertTrue(File(root, "empty").isDirectory)
        assertTrue(File(root, "empty").listFiles()!!.isEmpty())
    }

    @Test fun sameNamesCreateSeparateFoldersWithoutChangingExistingContents() {
        val root = temporary.newFolder()
        File(root, "data.v1").mkdir()
        File(root, "data.v1/old").writeText("keep")
        File(root, "data.v1 (1)").writeText("also keep")
        val result = fileSystem.importDirectory(root, "", folder("data.v1", file("new", "new")))
        assertEquals("data.v1 (2)", result.name)
        assertEquals("keep", File(root, "data.v1/old").readText())
        assertEquals("also keep", File(root, "data.v1 (1)").readText())
        assertEquals("new", File(root, "data.v1 (2)/new").readText())
    }

    @Test fun readFailureClosesStreamAndRemovesPartialImport() {
        val root = temporary.newFolder()
        var closed = false
        val broken = object : Document("broken", byteArrayOf()) {
            override fun openInputStream() = object : InputStream() {
                override fun read(): Int = throw IOException("read failed")
                override fun close() { closed = true }
            }
        }
        assertThrows(IOException::class.java) {
            fileSystem.importDirectory(root, "", folder("source", file("first", "copied"), broken))
        }
        assertTrue(closed)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun cancellationDuringStreamCopyClosesStreamAndRemovesPartialImport() {
        val root = temporary.newFolder()
        var cancelled = false
        var closed = false
        val source = object : Document("large", byteArrayOf()) {
            override fun openInputStream() = object : ByteArrayInputStream(ByteArray(24_000)) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    cancelled = true
                    return super.read(bytes, offset, length)
                }
                override fun close() { closed = true; super.close() }
            }
        }
        assertThrows(CancellationException::class.java) {
            fileSystem.importDirectory(root, "", folder("source", source)) {
                if (cancelled) throw CancellationException("cancelled")
            }
        }
        assertTrue(closed)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsNamesThatEscapeOrChangeDirectoryStructure() {
        val root = temporary.newFolder()
        for (name in listOf("..", ".", "../escape", "/absolute", "nested/file", "nested\\file", "bad\u0000name", " ")) {
            assertThrows(IllegalArgumentException::class.java) {
                fileSystem.importDirectory(root, "", folder("source", file(name, "bad")))
            }
            assertThrows(IllegalArgumentException::class.java) {
                fileSystem.importDirectory(root, "", folder(name))
            }
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun rejectsDuplicateChildNamesAndFailedDirectoryListingWithoutPartialImport() {
        val root = temporary.newFolder()
        assertThrows(IllegalArgumentException::class.java) {
            fileSystem.importDirectory(root, "", folder("source", file("same", "a"), file("same", "b")))
        }
        val broken = object : Document("source") {
            override fun children(): List<WorkspaceImportDocument> = throw IOException("listing failed")
        }
        assertThrows(IOException::class.java) { fileSystem.importDirectory(root, "", broken) }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsNonDirectorySourcesAndDestinationsOutsideWorkspace() {
        val root = temporary.newFolder()
        assertThrows(IllegalArgumentException::class.java) { fileSystem.importDirectory(root, "", file("file", "text")) }
        assertThrows(IllegalArgumentException::class.java) { fileSystem.importDirectory(root, "../outside", folder("source")) }
        assertThrows(IllegalArgumentException::class.java) { fileSystem.importDirectory(root, "missing", folder("source")) }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsCyclicSourceAndCleansStaging() {
        val root = temporary.newFolder()
        val source = object : Document("cycle") {
            override fun children() = listOf(this)
        }
        assertThrows(IllegalArgumentException::class.java) { fileSystem.importDirectory(root, "", source) }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun managerImportsIntoSelectedWorkspaceStorageArea() {
        val manager = WorkspaceManager(temporary.newFolder(), portableRuntime = true)
        manager.ensureWorkspaceFiles("one")
        manager.homeDir("one").mkdirs()
        manager.importDirectory("one", "", WorkspaceStorageArea.FILES, folder("files", file("data", "workspace")))
        manager.importDirectory("one", "", WorkspaceStorageArea.LINUX, folder("home", file("data", "personal")))
        assertEquals("workspace", File(manager.filesDir("one"), "files/data").readText())
        assertEquals("personal", File(manager.homeDir("one"), "home/data").readText())
        assertFalse(File(manager.filesDir("one"), "home").exists())
    }
}
