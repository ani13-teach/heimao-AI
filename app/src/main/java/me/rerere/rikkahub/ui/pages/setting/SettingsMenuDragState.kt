package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal class SettingsMenuDragState(
    private val listState: LazyListState,
    private val onMove: (String, String) -> Unit,
) {
    var draggedId by mutableStateOf<String?>(null)
        private set
    private var desiredTop by mutableFloatStateOf(0f)
    private var pointerY by mutableFloatStateOf(0f)

    fun start(id: String) {
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        desiredTop = item.offset.toFloat()
        pointerY = item.offset + item.size / 2f + listState.layoutInfo.beforeContentPadding
        draggedId = id
    }

    fun dragBy(delta: Float) {
        if (draggedId == null) return
        desiredTop += delta
        pointerY += delta
        moveToTarget()
    }

    fun stop() {
        draggedId = null
    }

    fun offset(id: String): Float {
        if (draggedId != id) return 0f
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return 0f
        return desiredTop - item.offset
    }

    suspend fun scrollAtEdge(edgeSize: Float, elapsedSeconds: Float) {
        if (draggedId == null) return
        val height = listState.layoutInfo.viewportSize.height
        val speed = when {
            pointerY < edgeSize -> -((edgeSize - pointerY) / edgeSize).coerceIn(0f, 1f)
            pointerY > height - edgeSize -> ((pointerY - height + edgeSize) / edgeSize).coerceIn(0f, 1f)
            else -> 0f
        }
        if (speed != 0f) {
            listState.scrollBy(speed * edgeSize * 8f * elapsedSeconds)
            moveToTarget()
        }
    }

    private fun moveToTarget() {
        val id = draggedId ?: return
        val layout = listState.layoutInfo
        val dragged = layout.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        val center = desiredTop + dragged.size / 2f
        val visible = layout.visibleItemsInfo
        val target = visible.firstOrNull { center >= it.offset && center < it.offset + it.size }
            ?: when {
                pointerY >= layout.viewportSize.height -> visible.lastOrNull()
                pointerY <= 0f -> visible.firstOrNull()
                else -> null
            } ?: return
        if (target.key == id) return
        // Keep the viewport anchored by index when its first item changes position.
        listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        onMove(id, target.key as String)
    }
}

@Composable
internal fun rememberSettingsMenuDragState(
    listState: LazyListState,
    onMove: (String, String) -> Unit,
): SettingsMenuDragState {
    val latestMove = rememberUpdatedState(onMove)
    val state = remember(listState) { SettingsMenuDragState(listState) { from, to -> latestMove.value(from, to) } }
    val edgeSize = with(LocalDensity.current) { 48.dp.toPx() }
    LaunchedEffect(state.draggedId, edgeSize) {
        while (state.draggedId != null) {
            delay(16)
            state.scrollAtEdge(edgeSize, 0.016f)
        }
    }
    return state
}
