package me.rerere.rikkahub.data.ai

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.PromptContextEntry
import me.rerere.ai.ui.PromptContextEvent
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

private const val BOTTOM = "bottom-injection"
private const val REFERENCES = "references"
private val EMPTY_ID = Uuid.parse("00000000-0000-0000-0000-000000000000")

internal data class AnchoredPromptEvent(val messageId: Uuid, val event: PromptContextEvent)

internal fun PromptContextEntry.asMessage() = UIMessage(
    id = id, role = role, parts = listOf(UIMessagePart.Text(text)),
    createdAt = LocalDateTime(1970, 1, 1, 0, 0), isSynthetic = true,
)

internal fun List<UIMessage>.asPromptEntries() = map { PromptContextEntry(role = it.role, text = it.toText()) }

internal fun List<PromptContextEntry>.contentKey() = contextSourceHash(map {
    UIMessage(id = EMPTY_ID, role = it.role, parts = listOf(UIMessagePart.Text(it.text)))
})

private fun eventSourceHash(messages: List<UIMessage>, index: Int, event: PromptContextEvent): String {
    val count = event.afterPartCount
    return if (count != null) {
        contextSourceHash(messages.take(index) + messages[index].copy(parts = messages[index].parts.take(count)))
    } else {
        val end = maxOf(index, event.entries.maxOfOrNull { entry -> messages.indexOfFirst { it.id == entry.beforeMessageId } } ?: index)
        contextSourceHash(messages.take(end + 1))
    }
}

internal data class PromptContextTimeline(
    val messages: List<UIMessage>,
    val events: List<AnchoredPromptEvent>,
    val pendingEntryIds: Set<Uuid> = emptySet(),
    val originalEventIds: Set<Uuid> = events.map { it.event.id }.toSet(),
) {
    val immutableMessages: Map<Uuid, UIMessage>
        get() = events.flatMap { it.event.entries }.filterNot { it.id in pendingEntryIds }
            .associate { it.id to it.asMessage() }

    fun appendState(
        kind: String,
        entries: List<PromptContextEntry>,
        contentKey: String,
        scope: String,
        contextKey: String,
        pending: Boolean = false,
    ): Pair<PromptContextTimeline, AnchoredPromptEvent> {
        val user = messages.latestRealUserIndex()
        check(user >= 0) { "Prompt context requires a source user message" }
        val index = if (originalEventIds.isNotEmpty() && messages.lastIndex > user) messages.lastIndex else user
        val source = messages[index]
        val observed = source.promptContextEvents.any { it.id in originalEventIds }
        val after = if ((index > user || observed) && entries.none { it.beforeMessageId != null }) source.parts.size else null
        val event = PromptContextEvent(
            scope, contextKey, kind, "", contentKey, entries,
            afterPartCount = after, ordinal = source.promptContextEvents.size + source.memoryContextEvents.size,
        ).let { it.copy(sourceHash = eventSourceHash(messages, index, it)) }
        val anchored = AnchoredPromptEvent(source.id, event)
        return copy(
            messages = messages.mapIndexed { i, message -> if (i != index) message else
                message.copy(promptContextEvents = message.promptContextEvents + event) },
            events = events + anchored,
            pendingEntryIds = pendingEntryIds + if (pending) entries.map { it.id } else emptyList(),
        ) to anchored
    }

    fun capture(transformed: List<UIMessage>): PromptContextTimeline {
        if (pendingEntryIds.isEmpty()) return this
        val rendered = transformed.filter { it.id in pendingEntryIds }.groupBy { it.id }
        check(pendingEntryIds.all { rendered[it]?.size == 1 }) { "Prompt context snapshot was lost or duplicated" }
        val captured = events.map { anchored ->
            anchored.copy(event = anchored.event.copy(entries = anchored.event.entries.map { entry ->
                rendered[entry.id]?.single()?.let { entry.copy(role = it.role, text = it.toText()) } ?: entry
            }))
        }
        val replacements = captured.associate { it.event.id to it.event }
        return copy(messages = messages.map { message ->
            message.copy(promptContextEvents = message.promptContextEvents.map { replacements[it.id] ?: it })
        }, events = captured, pendingEntryIds = emptySet())
    }
}

internal fun preparePromptContextTimeline(
    messages: List<UIMessage>,
    bottomInjections: List<UIMessage>,
    references: List<UIMessage>,
    scope: String,
    contextKey: String = "",
    depthInjections: Map<Int, List<PromptContextEntry>> = emptyMap(),
): PromptContextTimeline {
    val events = messages.flatMapIndexed { index, message ->
        message.promptContextEvents.filter { event ->
            !message.isSynthetic && event.scope == scope && event.contextKey == contextKey &&
                (event.afterPartCount == null || event.afterPartCount in 0..message.parts.size) &&
                event.entries.all { entry -> entry.beforeMessageId == null || messages.any { it.id == entry.beforeMessageId } } &&
                event.sourceHash == eventSourceHash(messages, index, event)
        }.map { AnchoredPromptEvent(message.id, it) }
    }
    var result = PromptContextTimeline(messages, events)
    if (messages.latestRealUserIndex() < 0) return result
    fun append(kind: String, entries: List<PromptContextEntry>, key: String, pending: Boolean = true) {
        result = result.appendState(kind, entries, key, scope, contextKey, pending).first
    }

    val bottom = bottomInjections.asPromptEntries()
    val priorBottom = events.lastOrNull { it.event.kind == BOTTOM }
    if ((bottom.isNotEmpty() || priorBottom != null) && priorBottom?.event?.contentKey != bottom.contentKey()) {
        val entries = when {
            bottom.isEmpty() -> listOf(PromptContextEntry(role = MessageRole.USER,
                text = "The previously injected bottom-of-chat instructions are no longer active."))
            priorBottom == null -> bottom
            else -> bottom.mapIndexed { i, entry -> if (i != 0) entry else entry.copy(text =
                "The following injected instructions replace all earlier bottom-of-chat injections.\n\n" + entry.text) }
        }
        append(BOTTOM, entries, bottom.contentKey())
    }

    val priorDepths = events.filter { it.event.kind.startsWith("depth-injection:") }
    val depths = depthInjections.keys + priorDepths.map { it.event.kind.substringAfter(":").toInt() }
    for (depth in depths.sortedDescending()) {
        val kind = "depth-injection:$depth"
        val entries = depthInjections[depth].orEmpty()
        val prior = priorDepths.lastOrNull { it.event.kind == kind }
        if ((entries.isNotEmpty() || prior != null) && prior?.event?.contentKey != entries.contentKey()) {
            val update = when {
                entries.isEmpty() -> listOf(PromptContextEntry(role = MessageRole.USER,
                    text = "The previously injected depth-$depth instructions are no longer active."))
                priorDepths.isEmpty() && result.originalEventIds.isEmpty() -> entries
                else -> entries.mapIndexed { i, entry -> entry.copy(beforeMessageId = null, text =
                    if (i == 0) "The following injected instructions replace earlier depth-$depth injections.\n\n" + entry.text else entry.text) }
            }
            append(kind, update, entries.contentKey())
        }
    }

    val selected = references.asPromptEntries()
    val priorReference = events.lastOrNull { it.event.kind == REFERENCES }
    if ((selected.isNotEmpty() || priorReference != null) && priorReference?.event?.contentKey != selected.contentKey()) {
        val entries = when {
            selected.isEmpty() -> listOf(PromptContextEntry(role = MessageRole.USER,
                text = "The selected historical conversation references have been cleared. Earlier reference blocks are no longer selected evidence."))
            priorReference == null -> selected
            else -> selected.mapIndexed { i, entry -> if (i != 0) entry else entry.copy(text =
                "The reference selection below replaces all earlier selected historical conversation data. Use only this selection as reference.\n\n" + entry.text) }
        }
        append(REFERENCES, entries, selected.contentKey(), pending = false)
    }
    return result
}

internal fun projectPromptContextTimeline(
    messages: List<UIMessage>,
    timeline: PromptContextTimeline,
    memory: MemoryTimeline? = null,
): List<UIMessage> {
    val prompt = timeline.events.filter { it.event.kind != SYSTEM_CONTEXT_BASE }.flatMap { anchored ->
        anchored.event.entries.map { entry -> ContextInsertion(
            entry.beforeMessageId ?: anchored.messageId, anchored.event.afterPartCount ?: 0,
            anchored.event.ordinal, listOf(entry.asMessage()),
        ) }
    }
    return projectContextInsertions(messages, memory?.patches.orEmpty().asContextInsertions() + prompt)
}
