package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceFileConflictException
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceTextDocument

internal data class WorkspaceEditorState(
    val text: String = "", val original: WorkspaceTextDocument? = null,
    val loading: Boolean = true, val saving: Boolean = false, val error: String? = null,
    val conflict: WorkspaceTextDocument? = null, val conflictMissing: Boolean = false,
    val paged: Boolean = false, val pageOffset: Long = 0, val nextOffset: Long = 0,
    val previousOffsets: List<Long> = emptyList(), val hasMore: Boolean = false,
    val saved: Boolean = false,
) {
    val dirty: Boolean get() = original != null && text != original.text
}

internal class WorkspaceEditorVM(
    private val repository: WorkspaceRepository,
    private val id: String,
    private val area: WorkspaceStorageArea,
    private val path: String,
) : ViewModel() {
    private val _state = MutableStateFlow(WorkspaceEditorState())
    val state = _state.asStateFlow()
    init { load() }

    fun edit(text: String) { _state.update { it.copy(text = text, saved = false) } }
    fun reportError(message: String) { _state.update { it.copy(error = message) } }
    fun clearError() { _state.update { it.copy(error = null) } }
    fun dismissConflict() { _state.update { it.copy(conflict = null, conflictMissing = false) } }
    fun load() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val size = repository.fileSize(id, area, path)
                if (size > 512L * 1024 || area != WorkspaceStorageArea.FILES) {
                    val page = repository.readTextPage(id, path, 0, 12000, area)
                    _state.value = WorkspaceEditorState(text = page.text, loading = false, paged = true, nextOffset = page.nextOffset, hasMore = page.hasMore)
                } else {
                    val document = repository.readDocument(id, path)
                    _state.value = WorkspaceEditorState(text = document.text, original = document, loading = false)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { _state.update { it.copy(loading = false, error = error.message ?: "读取失败") } }
        }
    }
    fun changePage(forward: Boolean) {
        val current = state.value
        if (current.loading || (forward && !current.hasMore) || (!forward && current.previousOffsets.isEmpty())) return
        val offset = if (forward) current.nextOffset else current.previousOffsets.last()
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val page = repository.readTextPage(id, path, offset, 12000, area)
                _state.update { it.copy(text = page.text, pageOffset = offset, nextOffset = page.nextOffset, hasMore = page.hasMore,
                    previousOffsets = if (forward) current.previousOffsets + current.pageOffset else current.previousOffsets.dropLast(1), loading = false) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { _state.update { it.copy(loading = false, error = error.message ?: "读取失败") } }
        }
    }
    fun save(onSaved: () -> Unit = {}) {
        val current = state.value
        if (current.saving || !current.dirty || current.original == null || current.paged) return
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            try {
                val saved = repository.saveDocument(id, path, current.text, current.original.revision)
                _state.update { it.copy(original = saved, saving = false, saved = true, conflict = null) }
                onSaved()
            } catch (error: CancellationException) { throw error }
            catch (_: WorkspaceFileConflictException) {
                try {
                    val external = repository.readDocument(id, path)
                    _state.update { it.copy(saving = false, conflict = external) }
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { _state.update { it.copy(saving = false, conflictMissing = true) } }
            } catch (error: Exception) { _state.update { it.copy(saving = false, error = error.message ?: "保存失败") } }
        }
    }
    fun acceptExternal() {
        val external = state.value.conflict ?: return
        _state.update { it.copy(text = external.text, original = external, conflict = null, saved = false) }
    }
    // After comparison, a subsequent save still checks the newly acknowledged disk revision.
    fun keepDraftAfterComparison() {
        val external = state.value.conflict ?: return
        _state.update { it.copy(original = external, conflict = null) }
    }
}

internal fun parseWorkspaceCsv(text: String, delimiter: Char = ','): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var index = 0
    while (index < text.length) {
        val c = text[index]
        when {
            c == '"' && quoted && index + 1 < text.length && text[index + 1] == '"' -> { field.append('"'); index++ }
            c == '"' -> quoted = !quoted
            c == delimiter && !quoted -> { row.add(field.toString()); field.clear() }
            (c == '\n' || c == '\r') && !quoted -> {
                row.add(field.toString()); field.clear(); rows.add(row); row = mutableListOf()
                if (c == '\r' && index + 1 < text.length && text[index + 1] == '\n') index++
            }
            else -> field.append(c)
        }
        index++
    }
    if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
    return rows
}
