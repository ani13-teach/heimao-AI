package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import java.util.UUID
import kotlin.uuid.Uuid

internal data class ContextInsertion(
    val messageId: Uuid,
    val partCount: Int,
    val ordinal: Int,
    val messages: List<UIMessage>,
)

internal fun List<AnchoredMemoryEvent>.asContextInsertions() = map {
    ContextInsertion(it.messageId, it.event.partCount, it.event.ordinal, listOf(it.event.asMessage()))
}

internal fun projectContextInsertions(messages: List<UIMessage>, insertions: List<ContextInsertion>): List<UIMessage> {
    val byMessage = insertions.groupBy { it.messageId }
    return buildList {
        messages.forEach { message ->
            val anchored = byMessage[message.id].orEmpty().sortedWith(compareBy({ it.partCount }, { it.ordinal }))
            if (anchored.isEmpty()) {
                add(message)
                return@forEach
            }
            var start = 0
            var emittedSource = false
            fun segment(end: Int) {
                if (end <= start) return
                val id = if (!emittedSource) message.id else Uuid.parse(UUID.nameUUIDFromBytes(
                    "memory-segment:${message.id}:$start".toByteArray(Charsets.UTF_8),
                ).toString())
                add(message.copy(id = id, parts = message.parts.subList(start, end),
                    memoryContextEvents = emptyList(), promptContextEvents = emptyList()))
                emittedSource = true
                start = end
            }
            anchored.forEach { insertion ->
                check(insertion.partCount in start..message.parts.size) { "Context anchor changed" }
                segment(insertion.partCount)
                addAll(insertion.messages)
            }
            segment(message.parts.size)
        }
    }
}
