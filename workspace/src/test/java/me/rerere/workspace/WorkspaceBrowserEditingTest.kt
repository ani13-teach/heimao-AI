package me.rerere.workspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceBrowserEditingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val files = WorkspaceFileSystem()

    @Test fun searchIncludesMatchesBeyondTheLegacyFiveHundredEntries() {
        repeat(610) { File(temporary.root, "file-${it.toString().padStart(4, '0')}.txt").writeText("$it") }
        val result = files.listPage(temporary.root, "", 0, 100, "0609")
        assertEquals(1, result.totalEntries)
        assertEquals("file-0609.txt", result.entries.single().name)
        val all = (0..6).flatMap { files.listPage(temporary.root, "", it * 100, 100).entries }
        assertEquals(610, all.map { it.path }.distinct().size)
    }

    @Test fun nameSearchFindsNestedFilesWithoutMatchingTheirContentsOrParentNames() {
        File(temporary.root, "一级/二级/三级/四级").mkdirs()
        File(temporary.root, "一级/二级/报告.TXT").writeText("third level")
        File(temporary.root, "一级/二级/三级/四级/报告.txt").writeText("deeper")
        File(temporary.root, "一级/二级/内容.txt").writeText("报告")
        File(temporary.root, "报告文件夹").mkdir()
        File(temporary.root, "报告文件夹/其他.txt").writeText("unrelated name")

        val result = files.listPage(temporary.root, "", 0, 100, "报告")
        assertEquals(listOf("报告文件夹", "一级/二级/报告.TXT", "一级/二级/三级/四级/报告.txt"), result.entries.map { it.path })
        assertEquals(3, result.totalEntries)
        assertEquals(2, files.listPage(temporary.root, "", 0, 100, "报告.txt").totalEntries)
    }

    @Test fun searchStaysInSelectedSubtreeAndClearingItRestoresDirectChildren() {
        File(temporary.root, "selected/deep").mkdirs()
        File(temporary.root, "sibling/deep").mkdirs()
        File(temporary.root, "selected/deep/target.txt").writeText("inside")
        File(temporary.root, "sibling/deep/target.txt").writeText("outside")
        File(temporary.root, "selected/direct.txt").writeText("direct")

        assertEquals(listOf("selected/deep/target.txt"), files.listPage(temporary.root, "selected", 0, 100, "TARGET").entries.map { it.path })
        val unfiltered = files.listPage(temporary.root, "selected", 0, 100)
        assertEquals(listOf("selected/deep", "selected/direct.txt"), unfiltered.entries.map { it.path })
        assertEquals(2, unfiltered.totalEntries)
    }

    @Test fun nestedSearchSortsAndPaginatesDuplicateNamesConsistently() {
        listOf("b", "a", "c").forEachIndexed { index, directory ->
            File(temporary.root, directory).mkdir()
            File(temporary.root, "$directory/target.txt").apply {
                writeText("x".repeat(index + 1))
                setLastModified((index + 1) * 2000L)
            }
        }
        val pages = (0..2).map { files.listPage(temporary.root, "", it, 1, "target") }
        assertTrue(pages.all { it.totalEntries == 3 })
        assertEquals(listOf("a/target.txt", "b/target.txt", "c/target.txt"), pages.flatMap { it.entries }.map { it.path })
        assertEquals(listOf("c/target.txt", "a/target.txt", "b/target.txt"), files.listPage(temporary.root, "", 0, 100, "target", WorkspaceFileSort.SIZE).entries.map { it.path })
        assertEquals(listOf("c/target.txt", "a/target.txt", "b/target.txt"), files.listPage(temporary.root, "", 0, 100, "target", WorkspaceFileSort.MODIFIED).entries.map { it.path })
    }

    @Test fun nestedSearchExcludesInternalDirectoriesAndFiles() {
        File(temporary.root, ".l2s.hidden/deep").mkdirs()
        File(temporary.root, ".l2s.hidden/deep/target.txt").writeText("internal")
        File(temporary.root, ".l2s.target.txt").writeText("internal")
        File(temporary.root, "visible").mkdir()
        File(temporary.root, "visible/target.txt").writeText("visible")
        assertEquals(listOf("visible/target.txt"), files.listPage(temporary.root, "", 0, 100, "target").entries.map { it.path })
    }

    @Test fun nestedSearchDoesNotFollowLinksOutsideTheDirectoryOrIntoCycles() {
        val root = temporary.newFolder("workspace")
        val outside = temporary.newFolder("outside")
        File(outside, "target.txt").writeText("outside")
        File(root, "target.txt").writeText("inside")
        try {
            java.nio.file.Files.createSymbolicLink(File(root, "outside").toPath(), outside.toPath())
            java.nio.file.Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
            java.nio.file.Files.createSymbolicLink(File(root, "target-link.txt").toPath(), File(outside, "target.txt").toPath())
        } catch (unsupported: UnsupportedOperationException) {
            org.junit.Assume.assumeNoException(unsupported)
            return
        } catch (denied: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException(denied)
            return
        }
        assertEquals(listOf("target.txt"), files.listPage(root, "", 0, 100, "target").entries.map { it.path })
    }

    @Test fun nestedSearchStopsWhenInterrupted() {
        File(temporary.root, "target.txt").writeText("inside")
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { files.listPage(temporary.root, "", 0, 100, "target") }
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun sortingRetainsFoldersFirstAndUsesActualSizesAndDates() {
        File(temporary.root, "folder").mkdir()
        File(temporary.root, "small.txt").apply { writeText("a"); setLastModified(1000) }
        File(temporary.root, "large.txt").apply { writeText("longer"); setLastModified(2000) }
        assertEquals(listOf("folder", "large.txt", "small.txt"), files.listPage(temporary.root, "", 0, 100, sort = WorkspaceFileSort.SIZE).entries.map { it.name })
        assertEquals(listOf("large.txt", "small.txt"), files.listPage(temporary.root, "", 0, 100, ".txt", WorkspaceFileSort.MODIFIED).entries.map { it.name })
    }

    @Test fun concurrentExternalChangesAndDeletionPreserveTheDiskFile() {
        val file = File(temporary.root, "note.md").apply { writeText("initial") }
        val opened = files.readDocument(temporary.root, "note.md")
        file.writeText("AI update")
        assertThrows(WorkspaceFileConflictException::class.java) { files.saveDocument(temporary.root, "note.md", "my draft", opened.revision) }
        assertEquals("AI update", file.readText())
        val latest = files.readDocument(temporary.root, "note.md")
        val saved = files.saveDocument(temporary.root, "note.md", "merged 中文🙂", latest.revision)
        assertEquals("merged 中文🙂", saved.text)
        assertEquals(saved.revision, files.readDocument(temporary.root, "note.md").revision)
        file.delete()
        assertThrows(WorkspaceFileConflictException::class.java) { files.saveDocument(temporary.root, "note.md", "draft", saved.revision) }
        assertFalse(file.exists())
    }

    @Test fun invalidMovesNeverDeleteTheSourceOrRoot() {
        val directory = File(temporary.root, "folder").apply { mkdir() }
        val file = File(directory, "keep.txt").apply { writeText("keep") }
        assertThrows(IllegalArgumentException::class.java) { files.move(temporary.root, "folder", "folder", true) }
        assertThrows(IllegalArgumentException::class.java) { files.move(temporary.root, "folder", "folder/child", true) }
        assertThrows(IllegalArgumentException::class.java) { files.move(temporary.root, "folder", ".", true) }
        assertEquals("keep", file.readText())
        assertThrows(IllegalArgumentException::class.java) { files.createDirectory(temporary.root, "../outside") }
        assertThrows(IllegalArgumentException::class.java) { files.createDirectory(temporary.root, "folder") }
    }

    @Test fun failedOversizeSaveDoesNotTouchExistingContent() {
        val file = File(temporary.root, "draft.txt").apply { writeText("keep") }
        val initial = files.readDocument(temporary.root, "draft.txt")
        assertThrows(IllegalArgumentException::class.java) { files.saveDocument(temporary.root, "draft.txt", "x".repeat(2 * 1024 * 1024 + 1), initial.revision) }
        assertEquals("keep", file.readText())
        assertEquals(listOf("draft.txt"), temporary.root.list()!!.toList())
    }
}
