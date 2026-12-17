package me.rerere.rikkahub.ui.hooks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.rerere.rikkahub.utils.reorderedByKeys

internal data class ReorderRequest<K>(val revision: Long, val order: List<K>)

internal class ReorderableListState<T, K>(
    initialItems: List<T>,
    private val keyOf: (T) -> K,
) {
    private var sourceItems by mutableStateOf(initialItems)
    private var pendingOrder by mutableStateOf<List<K>?>(null)
    private var pendingSaves by mutableStateOf(emptySet<Long>())
    private var revision = 0L
    private var savedRevision = 0L

    var onReorder: (ReorderRequest<K>) -> Unit = {}

    val items: List<T>
        get() = pendingOrder?.let { sourceItems.reorderedByKeys(it, keyOf) } ?: sourceItems

    fun updateItems(items: List<T>) {
        sourceItems = items
        acknowledgeOrder()
    }

    fun move(fromKey: Any, toKey: Any) {
        val currentItems = items
        val from = currentItems.indexOfFirst { keyOf(it) == fromKey }
        val to = currentItems.indexOfFirst { keyOf(it) == toKey }
        if (from < 0 || to < 0 || from == to) return

        val order = currentItems.map(keyOf).toMutableList().apply { add(to, removeAt(from)) }
        val request = ReorderRequest(++revision, order)
        // The sorting component must see the new order before its onMove callback returns.
        pendingOrder = order
        pendingSaves = pendingSaves + request.revision
        onReorder(request)
    }

    fun saved(request: ReorderRequest<K>) {
        pendingSaves = pendingSaves - request.revision
        savedRevision = maxOf(savedRevision, request.revision)
        acknowledgeOrder()
    }

    fun failed(request: ReorderRequest<K>) {
        pendingSaves = pendingSaves - request.revision
        if (request.revision == revision) pendingOrder = null
    }

    private fun acknowledgeOrder() {
        // Earlier writes can echo while a later drag is still being saved, including a drag
        // back to the original order. Keep the local order until the last write is acknowledged.
        if (pendingSaves.isEmpty() && savedRevision == revision &&
            items.map(keyOf) == sourceItems.map(keyOf)
        ) {
            pendingOrder = null
        }
    }
}
