package me.rerere.rikkahub.data.ai

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.ui.MemoryContextEntry
import me.rerere.ai.ui.MemoryContextEvent
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.AssistantMemory
import kotlin.uuid.Uuid

internal data class AnchoredMemoryEvent(val messageId: Uuid, val event: MemoryContextEvent)

internal data class MemoryTimeline(
    val messages: List<UIMessage>,
    val base: MemoryContextEvent,
    val patches: List<AnchoredMemoryEvent>,
) {
    val immutableMessages: Map<Uuid, UIMessage>
        get() = patches.associate { it.event.id to it.event.asMessage() }
}

private fun MemoryContextEntry.asMemory() = AssistantMemory(id = id, content = content)

private fun memorySourceHash(messages: List<UIMessage>, index: Int, partCount: Int): String =
    contextSourceHash(messages.take(index) + messages[index].copy(parts = messages[index].parts.take(partCount)))

/** Candidate metadata is committed with the originals before sending the provider request. */
internal fun prepareMemoryTimeline(
    messages: List<UIMessage>,
    memories: List<AssistantMemory>,
    scope: String,
    contextKey: String = "",
): MemoryTimeline {
    require(messages.isNotEmpty()) { "Memory context requires a source message" }
    val valid = messages.flatMapIndexed { index, message ->
        message.memoryContextEvents.filter { event ->
            event.scope == scope && event.contextKey == contextKey &&
                event.partCount in 0..message.parts.size &&
                event.sourceHash == memorySourceHash(messages, index, event.partCount)
        }.map { AnchoredMemoryEvent(message.id, it) }
    }
    val baseIndex = valid.indexOfLast { it.event.base != null }
    val current = memories.map { MemoryContextEntry(it.id, it.content) }.sortedBy { it.id }
    if (baseIndex < 0) {
        val index = messages.latestRealUserIndex().takeIf { it >= 0 } ?: messages.lastIndex
        val event = MemoryContextEvent(
            scope = scope, contextKey = contextKey, partCount = messages[index].parts.size,
            sourceHash = memorySourceHash(messages, index, messages[index].parts.size),
            text = buildMemoryBasePrompt(current.map { it.asMemory() }), base = current,
            ordinal = messages[index].memoryContextEvents.size + messages[index].promptContextEvents.size,
        )
        return MemoryTimeline(messages.withMemoryEvent(index, event), event, emptyList())
    }
    val base = valid[baseIndex].event
    val patches = valid.drop(baseIndex + 1).filter { it.event.base == null }
    val projection = requireNotNull(base.base).associateBy { it.id }.toMutableMap()
    patches.forEach { (_, patch) ->
        patch.deleted.forEach(projection::remove)
        patch.upsert.forEach { projection[it.id] = it }
    }
    val upsert = current.filter { projection[it.id] != it }
    val deleted = (projection.keys - current.map { it.id }.toSet()).sorted()
    if (upsert.isEmpty() && deleted.isEmpty()) return MemoryTimeline(messages, base, patches)

    val index = messages.lastIndex
    val event = MemoryContextEvent(
        scope = scope, contextKey = contextKey, partCount = messages[index].parts.size,
        sourceHash = memorySourceHash(messages, index, messages[index].parts.size),
        text = buildMemoryPatchPrompt(upsert.map { it.asMemory() }, deleted), upsert = upsert, deleted = deleted,
        ordinal = messages[index].memoryContextEvents.size + messages[index].promptContextEvents.size,
    )
    return MemoryTimeline(
        messages.withMemoryEvent(index, event), base, patches + AnchoredMemoryEvent(messages[index].id, event),
    )
}

private fun List<UIMessage>.withMemoryEvent(index: Int, event: MemoryContextEvent): List<UIMessage> =
    mapIndexed { i, message ->
        if (i == index) message.copy(memoryContextEvents = message.memoryContextEvents + event) else message
    }

internal fun MemoryContextEvent.asMessage() = UIMessage.user(text).copy(
    id = id, createdAt = LocalDateTime(1970, 1, 1, 0, 0), isSynthetic = true,
)

/** Split only request copies at recorded boundaries; the stored chat messages remain whole. */
internal fun projectMemoryTimeline(messages: List<UIMessage>, timeline: MemoryTimeline): List<UIMessage> =
    projectContextInsertions(messages, timeline.patches.asContextInsertions())
