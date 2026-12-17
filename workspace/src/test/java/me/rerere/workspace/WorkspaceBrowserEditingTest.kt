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
