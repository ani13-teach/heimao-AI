package me.rerere.rikkahub.ui.pages.extensions.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceSelectionTest {
    @Test fun selectingParentReplacesSelectedDescendantsButKeepsSiblings() {
        assertEquals(
            setOf("folder", "folder-other/file.txt", "other.txt"),
            toggleWorkspaceSelection(setOf("folder/deep/file.txt", "folder/child.txt", "folder-other/file.txt", "other.txt"), "folder"),
        )
    }

    @Test fun selectingDescendantReplacesSelectedParent() {
        assertEquals(
            setOf("folder/deep/file.txt", "other.txt"),
            toggleWorkspaceSelection(setOf("folder", "other.txt"), "folder/deep/file.txt"),
        )
    }

    @Test fun selectingSamePathAgainDeselectsIt() {
        assertEquals(setOf("other.txt"), toggleWorkspaceSelection(setOf("folder/file.txt", "other.txt"), "folder/file.txt"))
    }

    @Test fun sameNamesInDifferentDirectoriesCanBeSelectedTogether() {
        assertEquals(
            setOf("a/report.txt", "b/report.txt"),
            toggleWorkspaceSelection(setOf("a/report.txt"), "b/report.txt"),
        )
    }
}
