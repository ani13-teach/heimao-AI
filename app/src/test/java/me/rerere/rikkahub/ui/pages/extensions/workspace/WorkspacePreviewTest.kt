package me.rerere.rikkahub.ui.pages.extensions.workspace

import org.junit.Assert.*
import org.junit.Test
import me.rerere.workspace.WorkspaceTextDocument

class WorkspacePreviewTest {
    @Test fun csvPreservesQuotedCommasMultilineCellsEscapedQuotesAndEmptyCells() {
        assertEquals(
            listOf(listOf("name", "detail", "empty"), listOf("中文", "line1\nline2, \"quoted\"", "")),
            parseWorkspaceCsv("name,detail,empty\r\n中文,\"line1\nline2, \"\"quoted\"\"\",\r\n"),
        )
        assertEquals(listOf(listOf("a", "b"), listOf("1", "2")), parseWorkspaceCsv("a\tb\n1\t2", '\t'))
    }

    @Test fun outputLinksRejectOutsidePathsAndTraversal() {
        assertEquals(".tmp/run/stdout.txt", workspaceResultPath("/workspace/.tmp/run/stdout.txt"))
        assertEquals("result.csv", workspaceResultPath("result.csv"))
        assertNull(workspaceResultPath("/data/private/log.txt"))
        assertNull(workspaceResultPath("/workspace/../private"))
        assertNull(workspaceResultPath("../private"))
    }

    @Test fun editorKeepsDraftDirtyAfterAcknowledgingChangedDiskVersion() {
        val disk = WorkspaceTextDocument("external edit", "new-revision")
        val current = WorkspaceEditorState(text = "my draft", original = WorkspaceTextDocument("initial", "old-revision"), conflict = disk)
        assertTrue(current.dirty)
        val compared = current.copy(original = disk, conflict = null)
        assertTrue(compared.dirty)
        assertEquals("my draft", compared.text)
        assertFalse(compared.copy(text = disk.text).dirty)
    }
}
