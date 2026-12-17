package me.rerere.rikkahub.ui.hooks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.compose.koinInject

@Composable
internal fun <T, K> rememberReorderableList(
    items: List<T>,
    keyOf: (T) -> K,
    onReorder: suspend (List<K>) -> Unit,
): ReorderableListState<T, K> {
    val state = remember { ReorderableListState(items, keyOf) }
    val saveMutex = remember { Mutex() }
    val latestSave = rememberUpdatedState(onReorder)
    val scope = koinInject<AppScope>()
    val toaster = LocalToaster.current
    val failureMessage = stringResource(R.string.reorder_save_failed)

    state.updateItems(items)
    state.onReorder = { request ->
        val save = latestSave.value
        // Finish queued settings writes even if navigation removes this list from composition.
        scope.launch {
            saveMutex.withLock {
                try {
                    save(request.order)
                    state.saved(request)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    state.failed(request)
                    toaster.show(failureMessage, type = ToastType.Error)
                }
            }
        }
    }
    return state
}
