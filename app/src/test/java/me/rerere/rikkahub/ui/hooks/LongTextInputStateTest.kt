package me.rerere.rikkahub.ui.hooks

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class LongTextInputStateTest {
    private val longText = "长文本\n".repeat(9000)
    private val document = UIMessagePart.Document("file:///pasted.txt", "pasted_text.txt", "text/plain")

    @Test
    fun largeImeCommitIsInterceptedBeforeLayoutAndAttachedExactlyOnce() = runBlocking {
        val state = ChatInputState()
        state.insert(longText)
        val request = state.longTextInput.pending.value!!
        assertEquals("", state.textContent.text.toString())
        val saved = mutableListOf<String>()

        repeat(2) {
            state.longTextInput.process(request, { saved += it; document }, { error("Unexpected discard") }).getOrThrow()
        }

        assertEquals(listOf(longText), saved)
        assertEquals(listOf(document), state.messageContent)
        assertFalse(state.isEmpty())
        assertFalse(state.longTextInput.isImporting)
    }

    @Test
    fun insertsAttachmentWithoutChangingSurroundingDraft() = runBlocking {
        val state = ChatInputState()
        state.setMessageText("开头结尾")
        state.textContent.edit { selection = TextRange(2) }
        state.insert(longText)
        state.finish()

        assertEquals("开头结尾", state.textContent.text.toString())
        assertEquals(TextRange(2), state.textContent.selection)
        assertEquals(listOf(document), state.messageContent)
    }

    @Test
    fun replacesSelectedTextOnlyAfterSavingAttachment() = runBlocking {
        val state = ChatInputState()
        state.setMessageText("开头旧文字结尾")
        state.textContent.edit { selection = TextRange(5, 2) }
        state.insert(longText)
        assertEquals("开头旧文字结尾", state.textContent.text.toString())
        state.finish()

        assertEquals("开头结尾", state.textContent.text.toString())
        assertEquals(TextRange(2), state.textContent.selection)
    }

    @Test
    fun disabledSettingAndThresholdBoundaryKeepTextInline() {
        val disabled = ChatInputState()
        disabled.insert(longText, enabled = false)
        assertEquals(longText, disabled.textContent.text.toString())
        assertFalse(disabled.longTextInput.isImporting)
        val boundary = ChatInputState()
        boundary.insert("x".repeat(1000))
        assertEquals(1000, boundary.textContent.text.length)
        assertFalse(boundary.longTextInput.isImporting)
        val overBoundary = ChatInputState()
        overBoundary.insert("x".repeat(1001))
        assertTrue(overBoundary.longTextInput.isImporting)
    }

    @Test
    fun typingIntoAnExistingLongDraftDoesNotConvertTheDraft() {
        val state = ChatInputState()
        state.setMessageText(longText)
        state.insert("继续")
        assertEquals(longText + "继续", state.textContent.text.toString())
        assertFalse(state.longTextInput.isImporting)
    }

    @Test
    fun imeResubmittingExistingTextWithOneAddedCharacterDoesNotConvertTheDraft() {
        val state = ChatInputState()
        state.setMessageText(longText)
        val transformation = state.longTextInput.transformation(true, 1000)
        state.textContent.edit {
            replace(0, length, longText + "字")
            with(transformation) { transformInput() }
        }
        assertEquals(longText + "字", state.textContent.text.toString())
        assertFalse(state.longTextInput.isImporting)
    }

    @Test
    fun longReplacementOfAnEquallyLongSelectionStillConverts() {
        val state = ChatInputState()
        state.setMessageText("x".repeat(longText.length))
        state.textContent.edit { selection = TextRange(0, length) }
        state.insert(longText)
        assertTrue(state.longTextInput.isImporting)
    }

    @Test
    fun imeReplacingShortComposingTextConvertsTheFullInsertedText() {
        val state = ChatInputState()
        state.setMessageText("拼音")
        val transformation = state.longTextInput.transformation(true, 1000)
        state.textContent.edit {
            replace(0, length, "x".repeat(1001))
            with(transformation) { transformInput() }
        }
        assertTrue(state.longTextInput.isImporting)
        assertEquals("拼音", state.textContent.text.toString())
    }

    @Test
    fun writeFailureRestoresCompleteTextAndSelectionWithoutAnAttachment() = runBlocking {
        val state = ChatInputState()
        state.setMessageText("前旧后")
        state.textContent.edit { selection = TextRange(1, 2) }
        state.insert(longText)
        val result = state.longTextInput.process(
            state.longTextInput.pending.value!!,
            { throw IllegalStateException("disk full") },
            { error("Nothing was saved") },
        )
        assertTrue(result.isFailure)
        assertEquals("前${longText}后", state.textContent.text.toString())
        assertEquals(TextRange(1 + longText.length), state.textContent.selection)
        assertTrue(state.messageContent.isEmpty())
        assertFalse(state.longTextInput.isImporting)
    }

    @Test
    fun resetWhileWritingDiscardsNewFileWithoutResurrectingOldDraft() = runBlocking {
        val state = ChatInputState()
        state.insert(longText)
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val discarded = mutableListOf<UIMessagePart.Document>()
        val processing = async {
            state.longTextInput.process(
                state.longTextInput.pending.value!!,
                { started.complete(Unit); proceed.await(); document },
                { discarded += it },
            )
        }
        started.await()
        state.clearInput()
        state.setMessageText("新草稿")
        proceed.complete(Unit)
        processing.await().getOrThrow()

        assertEquals("新草稿", state.textContent.text.toString())
        assertTrue(state.messageContent.isEmpty())
        assertEquals(listOf(document), discarded)
    }

    @Test
    fun interruptedUiCollectorStillFinishesAcceptedImport() = runBlocking {
        val state = ChatInputState()
        state.insert(longText)
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val processing = async {
            state.longTextInput.process(
                state.longTextInput.pending.value!!,
                { started.complete(Unit); proceed.await(); document },
                { error("Unexpected discard") },
            )
        }
        started.await()
        processing.cancel()
        proceed.complete(Unit)
        processing.join()
        assertEquals(listOf(document), state.messageContent)
        assertFalse(state.longTextInput.isImporting)
    }

    @Test
    fun reattachingCollectorDuringSaveDoesNotWriteTwice() = runBlocking {
        val state = ChatInputState()
        state.insert(longText)
        val request = state.longTextInput.pending.value!!
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var saves = 0
        val first = async {
            state.longTextInput.process(request, {
                saves++
                started.complete(Unit)
                proceed.await()
                document
            }, {})
        }
        started.await()
        state.longTextInput.process(request, { saves++; document }, {}).getOrThrow()
        proceed.complete(Unit)
        first.await().getOrThrow()
        assertEquals(1, saves)
        assertEquals(listOf(document), state.messageContent)
    }

    @Test
    fun batchedInsertionsPreserveOtherEditsAndRollbackFilesOnPartialFailure() = runBlocking {
        val state = ChatInputState()
        state.setMessageText("中")
        val transformation = state.longTextInput.transformation(true, 1000)
        state.textContent.edit {
            replace(0, 0, longText)
            replace(length, length, longText)
            selection = TextRange(length)
            with(transformation) { transformInput() }
        }
        val discarded = mutableListOf<UIMessagePart.Document>()
        var writes = 0
        val result = state.longTextInput.process(state.longTextInput.pending.value!!, {
            if (++writes == 2) error("disk full")
            document
        }, { discarded += it })

        assertTrue(result.isFailure)
        assertEquals(longText + "中" + longText, state.textContent.text.toString())
        assertEquals(listOf(document), discarded)
        assertTrue(state.messageContent.isEmpty())
    }

    private fun ChatInputState.insert(text: String, enabled: Boolean = true) {
        val transformation: InputTransformation = longTextInput.transformation(enabled, 1000)
        textContent.edit {
            val start = selection.min
            replace(start, selection.max, text)
            selection = TextRange(start + text.length)
            with(transformation) { transformInput() }
        }
    }

    private suspend fun ChatInputState.finish() {
        longTextInput.process(longTextInput.pending.value!!, { document }, { error("Unexpected discard") }).getOrThrow()
    }
}
