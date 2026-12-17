package me.rerere.workspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException
import java.util.zip.ZipInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceZipExportTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun archive(root: File, vararg paths: String): Map<String, ByteArray> {
        val out = ByteArrayOutputStream()
        exportWorkspaceZip(root, paths.toList(), out) {}
        return ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    check(put(entry.name, zip.readBytes()) == null)
                }
            }
        }
    }

    @Test fun exportsAnEntireFolderWithNestedBinaryAndEmptyDirectories() {
        val root = temporary.newFolder()
        File(root, "当前/资料/子目录/空目录").mkdirs()
        val bytes = ByteArray(30_000) { it.toByte() }
        File(root, "当前/资料/子目录/data.bin").writeBytes(bytes)
        File(root, "当前/other.txt").writeText("unselected")
        val contents = archive(root, "当前/资料")
        assertEquals(setOf("资料/", "资料/子目录/", "资料/子目录/空目录/", "资料/子目录/data.bin"), contents.keys)
        assertArrayEquals(bytes, contents.getValue("资料/子目录/data.bin"))
    }

    @Test fun exportsOnlySelectedFilesInsideAFolder() {
        val root = temporary.newFolder()
        File(root, "parent").mkdir()
        File(root, "parent/a.txt").writeText("one")
        File(root, "parent/b.txt").writeText("two")
        File(root, "parent/c.txt").writeText("unselected")
        val contents = archive(root, "parent/a.txt", "parent/b.txt")
        assertEquals(setOf("a.txt", "b.txt"), contents.keys)
        assertEquals("one", contents.getValue("a.txt").decodeToString())
        assertEquals("two", contents.getValue("b.txt").decodeToString())
    }

    @Test fun exportsMultipleFoldersAndFilesTogetherWithoutFlatteningNames() {
        val root = temporary.newFolder()
        File(root, "one").mkdir()
        File(root, "two").mkdir()
        File(root, "one/same.txt").writeText("one")
        File(root, "two/same.txt").writeText("two")
        File(root, "loose.txt").writeText("three")
        assertEquals(setOf("one/", "one/same.txt", "two/", "two/same.txt"), archive(root, "one", "two").keys)
        val contents = archive(root, "one", "two", "loose.txt")
        assertEquals("one", contents.getValue("one/same.txt").decodeToString())
        assertEquals("two", contents.getValue("two/same.txt").decodeToString())
        assertEquals("three", contents.getValue("loose.txt").decodeToString())
    }

    @Test fun rejectsMissingAndOutOfBoundsSelectionsBeforeWriting() {
        val root = temporary.newFolder()
        File(root, "valid.txt").writeText("valid")
        for (invalid in listOf("missing.txt", "../valid.txt", "/valid.txt", "C:valid.txt")) {
            val output = ByteArrayOutputStream()
            assertThrows(IllegalArgumentException::class.java) {
                exportWorkspaceZip(root, listOf("valid.txt", invalid), output) {}
            }
            assertEquals(0, output.size())
        }
    }

    @Test fun checksCancellationDuringLargeFileCopy() {
        val root = temporary.newFolder()
        File(root, "large.bin").writeBytes(ByteArray(64_000))
        var checks = 0
        assertThrows(CancellationException::class.java) {
            exportWorkspaceZip(root, listOf("large.bin"), ByteArrayOutputStream()) {
                if (++checks == 5) throw CancellationException()
            }
        }
    }
}
