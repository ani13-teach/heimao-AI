package me.rerere.rikkahub.data.repository

import androidx.room.withTransaction
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant

internal class ConversationNodeWriter(
    private val database: AppDatabase,
    private val dao: MessageNodeDAO,
    private val fts: MessageFtsManager,
) {
    private class Snapshot(val nodes: WeakReference<List<MessageNode>>? = null, val owner: String? = null)
    private val last = AtomicReference(Snapshot())

    suspend fun write(prepare: suspend () -> Conversation): Conversation {
        val pending = Snapshot()
        val nested = database.inTransaction()
        val saved = database.withTransaction {
            val previous = last.getAndSet(pending)
            val value = prepare()
            val baseline = previous.nodes?.get()?.takeIf { previous.owner == value.id.toString() }
            applyDelta(value, baseline)
            value
        }
        // A cancelled, rolled-back or superseded transaction must never publish a baseline.
        if (!nested) last.compareAndSet(pending, Snapshot(WeakReference(saved.messageNodes), saved.id.toString()))
        return saved
    }

    fun invalidate() {
        last.set(Snapshot())
    }

    private suspend fun applyDelta(value: Conversation, baseline: List<MessageNode>?) {
        val owner = value.id.toString()
        val layout = dao.layout(owner).associateByTo(HashMap()) { it.id }
        val replaced = mutableListOf<String>()
        val changed = mutableListOf<MessageNode>()
        val inserts = ArrayList<MessageNodeEntity>(BATCH)
        val candidates = ArrayList<MessageNodeEntity>(BATCH)
        suspend fun flush() {
            if (inserts.isNotEmpty()) {
                dao.insertNew(inserts)
                inserts.clear()
            }
            if (candidates.isEmpty()) return
            val stored = dao.loadNodes(owner, candidates.map { it.id }).associateBy { it.id }
            candidates.forEach { row ->
                val old = stored.getValue(row.id)
                if (old.messages != row.messages) {
                    dao.update(row)
                    replaced += row.id
                    changed += value.messageNodes[row.nodeIndex]
                } else if (old != row) {
                    dao.setLayout(owner, row.id, row.nodeIndex, row.selectIndex)
                }
            }
            candidates.clear()
        }
        value.messageNodes.forEachIndexed { index, node ->
            val id = node.id.toString()
            val old = layout.remove(id)
            val previous = old?.let { baseline?.getOrNull(it.position) }
            if (old != null && previous?.id == node.id && previous.messages == node.messages) {
                if (old.position != index || old.selected != node.selectIndex) {
                    dao.setLayout(owner, id, index, node.selectIndex)
                }
            } else {
                val row = MessageNodeEntity(id, owner, index, JsonInstant.encodeToString(node.messages), node.selectIndex)
                if (old == null) {
                    inserts += row
                    changed += node
                } else candidates += row
                if (inserts.size + candidates.size >= BATCH) flush()
            }
        }
        flush()
        layout.keys.chunked(400).forEach { dao.deleteNodes(owner, it) }
        replaced.addAll(layout.keys)
        fts.replaceNodes(value, replaced, changed)
    }

    private companion object {
        const val BATCH = 32
    }
}
