package me.rerere.rikkahub.ui.hooks

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart

class LongTextInputState(
    private val textField: TextFieldState,
    private val attach: (List<UIMessagePart.Document>) -> Unit,
) {
    private val mutablePending = MutableStateFlow<LongTextImport?>(null)
    val pending = mutablePending.asStateFlow()
    private val processing = mutableSetOf<LongTextImport>()
    val isImporting: Boolean get() = mutablePending.value != null

    fun reset() {
        mutablePending.value = null
    }

    fun transformation(enabled: Boolean, threshold: Int): InputTransformation = InputTransformation {
        if (isImporting) {
            revertAllChanges()
            return@InputTransformation
        }
        if (!enabled) return@InputTransformation
        val ranges = (0 until changes.changeCount).mapNotNull { index ->
            val range = changes.getRange(index)
            val original = changes.getOriginalRange(index)
            val replacesSelection = original.min == originalSelection.min &&
                original.max == originalSelection.max
            range.takeIf {
                it.length > threshold && (
                    original.length <= threshold || replacesSelection || it.length - original.length > threshold
                )
            }
        }
        if (ranges.isEmpty()) return@InputTransformation
        mutablePending.value = LongTextImport(
            originalText = originalText.toString(),
            proposedText = toString(),
            selection = selection,
            ranges = ranges,
        )
        revertAllChanges()
    }

    suspend fun process(
        request: LongTextImport,
        createFile: suspend (String) -> UIMessagePart.Document,
        discardFiles: suspend (List<UIMessagePart.Document>) -> Unit,
    ): Result<Unit> = withContext(NonCancellable) {
        if (mutablePending.value !== request || !processing.add(request)) {
            return@withContext Result.success(Unit)
        }
        val documents = mutableListOf<UIMessagePart.Document>()
        try {
            request.ranges.forEach { range ->
                documents += createFile(request.proposedText.substring(range.min, range.max))
            }
            if (mutablePending.value === request) {
                applyText(request, request.retainedText(), request.retainedSelection())
                attach(documents)
                mutablePending.value = null
            } else {
                discardFiles(documents)
            }
            Result.success(Unit)
        } catch (error: Exception) {
            if (mutablePending.value === request) {
                applyText(request, request.proposedText, request.selection)
                mutablePending.value = null
            }
            if (documents.isNotEmpty()) {
                runCatching { discardFiles(documents) }.onFailure(error::addSuppressed)
            }
            Result.failure(error)
        } finally {
            processing.remove(request)
        }
    }

    private fun applyText(request: LongTextImport, text: String, selection: TextRange) {
        textField.edit {
            if (asCharSequence().toString() == request.originalText) {
                replace(0, length, text)
                this.selection = selection
            } else if (text == request.proposedText) {
                val insertionEnd = this.selection.max
                val inserted = request.ranges.joinToString("\n\n") {
                    request.proposedText.substring(it.min, it.max)
                }
                replace(insertionEnd, insertionEnd, inserted)
                this.selection = TextRange(insertionEnd + inserted.length)
            }
        }
    }
}

class LongTextImport internal constructor(
    internal val originalText: String,
    internal val proposedText: String,
    internal val selection: TextRange,
    internal val ranges: List<TextRange>,
) {
    internal fun retainedText(): String = StringBuilder(proposedText).apply {
        ranges.sortedByDescending { it.min }.forEach { delete(it.min, it.max) }
    }.toString()

    internal fun retainedSelection(): TextRange {
        fun offset(position: Int): Int = position - ranges.sumOf {
            (position - it.min).coerceIn(0, it.length)
        }
        return TextRange(offset(selection.start), offset(selection.end))
    }
}
