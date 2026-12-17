package me.rerere.rikkahub.ui.hooks

import me.rerere.rikkahub.utils.reorderedByKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReorderableListStateTest {
    private data class Item(val id: String, val name: String = id)

    private val initial = listOf(Item("A"), Item("B"), Item("C"), Item("D"))

    @Test
    fun `top swap is visible before persistence starts`() {
        val state = state()
        state.onReorder = { request ->
            assertEquals(listOf("B", "A", "C", "D"), state.ids())
            assertEquals(state.ids(), request.order)
        }

        state.move("B", "A")

        assertEquals(listOf("B", "A", "C", "D"), state.ids())
    }

    @Test
    fun `top swap works in the opposite direction`() {
        val state = state()
        state.move("A", "B")
        assertEquals(listOf("B", "A", "C", "D"), state.ids())
    }

    @Test
    fun `consecutive moves use local order while saves are pending`() {
        val state = state()
        state.move("B", "A")
        state.move("C", "A")
        state.move("D", "A")
        assertEquals(listOf("B", "C", "D", "A"), state.ids())
    }

    @Test
    fun `old settings and intermediate saves cannot undo a newer move`() {
        val state = state()
        val requests = mutableListOf<ReorderRequest<String>>()
        state.onReorder = requests::add
        state.move("B", "A")
        state.move("C", "B")

        state.updateItems(initial)
        state.saved(requests[0])
        state.updateItems(initial.reorderedByKeys(requests[0].order) { it.id })
        assertEquals(listOf("C", "B", "A", "D"), state.ids())

        state.saved(requests[1])
        state.updateItems(initial.reorderedByKeys(requests[1].order) { it.id })
        assertEquals(listOf("C", "B", "A", "D"), state.ids())

        // Once the latest write is observed, later external order changes must be accepted.
        state.updateItems(initial.reversed())
        assertEquals(listOf("D", "C", "B", "A"), state.ids())
    }

    @Test
    fun `dragging back to original order still ignores intermediate save echoes`() {
        val state = state()
        val requests = mutableListOf<ReorderRequest<String>>()
        state.onReorder = requests::add
        state.move("B", "A")
        state.move("A", "B")
        state.updateItems(initial)
        state.saved(requests[0])
        state.updateItems(initial.reorderedByKeys(requests[0].order) { it.id })
        assertEquals(initial.map { it.id }, state.ids())

        state.updateItems(initial)
        state.saved(requests[1])
        state.updateItems(initial.reversed())
        assertEquals(listOf("D", "C", "B", "A"), state.ids())
    }

    @Test
    fun `pending order preserves concurrent item edits additions and removals`() {
        val state = state()
        state.move("C", "A")
        state.updateItems(listOf(Item("X"), Item("A", "edited"), Item("C"), Item("D")))

        assertEquals(listOf("X", "C", "A", "D"), state.ids())
        assertEquals("edited", state.items.first { it.id == "A" }.name)
    }

    @Test
    fun `failure of an earlier save does not roll back a later move`() {
        val state = state()
        val requests = mutableListOf<ReorderRequest<String>>()
        state.onReorder = requests::add
        state.move("B", "A")
        state.move("C", "B")
        state.failed(requests[0])
        assertEquals(listOf("C", "B", "A", "D"), state.ids())
    }

    @Test
    fun `failure of latest save restores latest persisted order`() {
        val state = state()
        val requests = mutableListOf<ReorderRequest<String>>()
        state.onReorder = requests::add
        state.move("B", "A")
        state.saved(requests[0])
        state.updateItems(initial.reorderedByKeys(requests[0].order) { it.id })
        state.move("C", "B")
        state.failed(requests[1])
        assertEquals(listOf("B", "A", "C", "D"), state.ids())
    }

    @Test
    fun `unknown keys headers and same-item moves do not save`() {
        val state = state()
        val requests = mutableListOf<ReorderRequest<String>>()
        state.onReorder = requests::add
        state.move("A", "header")
        state.move("missing", "B")
        state.move("A", "A")
        assertTrue(requests.isEmpty())
        assertEquals(initial.map { it.id }, state.ids())
    }

    @Test
    fun `stable keys handle filtered lists and section prefixes`() {
        val state = ReorderableListState(listOf("hidden", "A", "B", "C")) { "favorite:$it" }
        state.move("favorite:B", "favorite:A")
        assertEquals(listOf("hidden", "B", "A", "C"), state.items)
    }

    @Test
    fun `persisting a subset preserves unrequested slots and latest values`() {
        val items = listOf(Item("X"), Item("A", "new name"), Item("hidden"), Item("C"))
        val ordered = items.reorderedByKeys(listOf("C", "deleted", "A", "C")) { it.id }
        assertEquals(listOf("X", "C", "hidden", "A"), ordered.map { it.id })
        assertEquals("new name", ordered.last().name)
    }

    @Test
    fun `empty order leaves current items intact`() {
        assertEquals(initial, initial.reorderedByKeys(emptyList<String>()) { it.id })
    }

    private fun state() = ReorderableListState(initial) { it.id }

    private fun ReorderableListState<Item, String>.ids() = items.map { it.id }
}
