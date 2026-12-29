package me.rerere.rikkahub.ui.hooks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputStateTest {
    private val prompt = "请处理工作区中的文件或目录 /workspace/video.mp4\n用抽帧处理。"
    private val video = UIMessagePart.Video("file:///chat/video.mp4")

    @Test
    fun navigationFillsTextAndAttachmentsOnFirstEntry() = runBlocking {
        val state = ChatInputState()

        state.initializeFromNavigation(prompt) { listOf(video) }

        assertEquals(prompt, state.textContent.text.toString())
        assertEquals(listOf(video), state.messageContent)
    }

    @Test
    fun returningAfterSendDoesNotRestoreConsumedInputOrImportFilesAgain() = runBlocking {
        val state = ChatInputState()
        var imports = 0
        val importFiles: suspend () -> List<UIMessagePart> = { imports++; listOf(video) }
        state.initializeFromNavigation(prompt, importFiles)
        state.clearInput()

        repeat(3) { state.initializeFromNavigation(prompt, importFiles) }

        assertTrue(state.isEmpty())
        assertTrue(state.messageContent.isEmpty())
        assertEquals(1, imports)
    }

    @Test
    fun returningPreservesEditedDraftAndRemovedAttachments() = runBlocking {
        val state = ChatInputState()
        state.initializeFromNavigation(prompt) { listOf(video) }
        state.setMessageText("继续解释刚才的问题")
        state.messageContent = emptyList()

        state.initializeFromNavigation(prompt) { error("Must not import attachments again") }

        assertEquals("继续解释刚才的问题", state.textContent.text.toString())
        assertTrue(state.messageContent.isEmpty())
    }

    @Test
    fun returningToPlainChatPreservesNewDraft() = runBlocking {
        val state = ChatInputState()
        state.initializeFromNavigation(null) { emptyList() }
        state.setMessageText("新的草稿")
        state.messageContent = listOf(video)

        state.initializeFromNavigation(null) { error("Input already initialized") }

        assertEquals("新的草稿", state.textContent.text.toString())
        assertEquals(listOf(video), state.messageContent)
    }

    @Test
    fun interruptedImportCanInitializeAgainWithoutPartiallyReplacingDraft() = runBlocking {
        val state = ChatInputState()
        state.setMessageText("保留草稿")
        assertThrows(CancellationException::class.java) {
            runBlocking {
                state.initializeFromNavigation(prompt) { throw CancellationException() }
            }
        }
        assertEquals("保留草稿", state.textContent.text.toString())

        state.initializeFromNavigation(prompt) { listOf(video) }

        assertEquals(prompt, state.textContent.text.toString())
        assertEquals(listOf(video), state.messageContent)
    }

    @Test
    fun newNavigationCanFillTheSamePromptAgain() = runBlocking {
        val previous = ChatInputState()
        previous.initializeFromNavigation(prompt) { emptyList() }
        previous.clearInput()
        val next = ChatInputState()

        next.initializeFromNavigation(prompt) { listOf(video) }

        assertTrue(previous.isEmpty())
        assertEquals(prompt, next.textContent.text.toString())
        assertEquals(listOf(video), next.messageContent)
    }
}
