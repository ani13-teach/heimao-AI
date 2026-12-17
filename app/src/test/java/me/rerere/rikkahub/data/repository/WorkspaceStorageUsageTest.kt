package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspaceStorageUsageTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun missingAndEmptyDirectoriesUseNoSpace() {
        assertEquals(0L, workspaceDirectoryBytes(File(temporary.root, "missing")))
        assertEquals(0L, workspaceDirectoryBytes(temporary.newFolder("empty")))
    }

    @Test
    fun nestedFilesUseTheirActualByteLengths() {
        val root = temporary.newFolder("workspace")
        File(root, "first.bin").writeBytes(byteArrayOf(1, 2, 3))
        File(root, "nested").mkdirs()
        File(root, "nested/second.bin").writeBytes(byteArrayOf(4, 5))
        File(root, "empty").mkdirs()
        assertEquals(5L, workspaceDirectoryBytes(root))
        File(root, "nested/second.bin").writeBytes(byteArrayOf(4))
        assertEquals(4L, workspaceDirectoryBytes(root))
    }

    @Test
    fun symbolicLinksDoNotCountExternalFilesOrLoopBack() {
        val root = temporary.newFolder("workspace")
        File(root, "local.bin").writeBytes(byteArrayOf(1, 2))
        val external = temporary.newFile("external.bin").apply { writeBytes(ByteArray(128)) }
        try {
            Files.createSymbolicLink(File(root, "outside.bin").toPath(), external.toPath())
            Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        } catch (error: Exception) {
            assumeNoException("Symbolic links are unavailable", error)
        }
        assertEquals(2L, workspaceDirectoryBytes(root))
        assertEquals(0L, workspaceDirectoryBytes(File(root, "loop")))
    }
}
