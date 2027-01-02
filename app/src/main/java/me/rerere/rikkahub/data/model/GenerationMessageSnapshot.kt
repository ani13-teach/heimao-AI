package me.rerere.rikkahub.data.model

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.withoutCodemodeTrace
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import kotlin.uuid.Uuid

/** Caller serializes persistence with other conversation saves, never with provider calls. */
internal suspend fun commitGenerationMessages(
    state: MutableStateFlow<Conversation>,
    request: GenerationMessageSnapshot,
    messages: List<UIMessage>,
    persist: (suspend (Conversation) -> Conversation)? = null,
): GenerationMessageSnapshot {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    if (persist == null) {
        while (true) {
            caller.ensureActive()
            val before = state.value
            val updated = request.applyTo(before, messages)
            if (state.compareAndSet(before, updated)) return request.copy(expected = updated, previousOutput = messages)
        }
    }
    return withContext(NonCancellable) {
        while (true) {
            caller.ensureActive()
            val before = state.value
            val updated = request.applyTo(before, messages)
            val saved = persist(updated)
            if (!caller.isActive || !request.matches(state.value)) {
                persist(state.value)
                caller.ensureActive()
                error("Generation source changed during checkpoint persistence")
            }
            if (state.compareAndSet(before, saved)) return@withContext request.copy(expected = saved, previousOutput = messages)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable generation commit")
    }
}

/** Request-local identity map; never infer a node from a callback's list offset. */
internal data class GenerationMessageSnapshot(
    val expected: Conversation,
    val input: List<UIMessage>,
    val responseNodeIds: List<Uuid>,
    private val positions: Map<Uuid, Int>,
    private val initialSize: Int,
    private val previousOutput: List<UIMessage> = input,
) {
    fun matches(current: Conversation): Boolean {
        if (current === expected) return true
        if (current.id != expected.id || current.assistantId != expected.assistantId) return false
        val nodes = current.messageNodes
        val original = expected.messageNodes
        if (nodes === original) return true
        return nodes.size == original.size && nodes.indices.all { i ->
            val a = nodes[i]
            val b = original[i]
            a === b || (a.id == b.id && (a.currentMessage === b.currentMessage ||
                a.currentMessage.sourceIdentity() == b.currentMessage.sourceIdentity()))
        }
    }

    fun finishReasoning(current: Conversation, generatedMessageIds: Set<Uuid>): Conversation {
        if (!matches(current)) return current
        val nodes = current.messageNodes.map { node ->
            val selected = node.currentMessage
            if (selected.id !in generatedMessageIds) return@map node
            node.copy(messages = node.messages.map { message ->
                if (message.id == selected.id) {
                    message.finishReasoning()
                } else message
            })
        }
        return if (nodes == current.messageNodes) current else current.copy(
            messageNodes = nodes,
            updateAt = Instant.now(),
        )
    }

    fun applyTo(current: Conversation, messages: List<UIMessage>): Conversation {
        check(matches(current)) { "Generation source changed" }
        check(messages.size >= input.size) { "Generation input mapping changed" }
        val nodes = current.messageNodes.toMutableList()
        var changed = false
        messages.forEachIndexed { index, message ->
            val original = index < input.size
            check(!original || message.id == input[index].id) { "Generation input mapping changed" }
            val destination = if (original) null else responseNodeIds.getOrNull(index - input.size)
            val position = positions[message.id] ?: (initialSize - responseNodeIds.size + index - input.size)
            val candidate = nodes.getOrNull(position)
            if (candidate?.currentMessage === message) return@forEachIndexed
            val existing = when {
                candidate?.currentMessage?.id == message.id -> position
                else -> nodes.indexOfFirst { node -> node.messages.any { it.id == message.id } }
            }
            if (existing >= 0) {
                val node = nodes[existing]
                val previous = previousOutput.getOrNull(index)?.takeIf { it.id == message.id }
                    ?: expected.messageNodes.getOrNull(existing)?.currentMessage
                val updated = node.mergeResponse(message, previous)
                if (updated === node) return@forEachIndexed
                nodes[existing] = updated
            } else {
                check(!original) { "Generation input message disappeared" }
                if (destination == null) {
                    nodes.add(message.toMessageNode())
                } else {
                    val node = nodes[position]
                    check(node.id == destination) { "Generation response node disappeared" }
                    nodes[position] = node.copy(messages = node.messages + message, selectIndex = node.messages.size)
                }
            }
            changed = true
        }
        return if (changed) current.copy(messageNodes = nodes) else current
    }

    private fun MessageNode.mergeResponse(message: UIMessage, previous: UIMessage?): MessageNode {
        val slot = messages.indexOfFirst { it.id == message.id }
        val old = messages[slot]
        if (message == old) return this
        val merged = if (previous === old) message else message.copy(
            usage = if (message.usage == previous?.usage) old.usage else message.usage,
            translation = if (message.translation == previous?.translation) old.translation else message.translation,
            finishedAt = if (message.finishedAt == previous?.finishedAt) old.finishedAt else message.finishedAt,
        )
        return if (merged == old) this else copy(messages = messages.toMutableList().apply { set(slot, merged) })
    }

    companion object {
        fun capture(conversation: Conversation, range: ClosedRange<Int>? = null): GenerationMessageSnapshot {
            check(conversation.historyStart == 0) { "Generation requires complete history" }
            val start = range?.start ?: 0
            val end = range?.endInclusive?.plus(1) ?: conversation.messageNodes.size
            return GenerationMessageSnapshot(
                expected = conversation,
                initialSize = conversation.messageNodes.size,
                positions = buildMap {
                    conversation.messageNodes.forEachIndexed { index, node ->
                        put(node.currentMessage.id, index)
                    }
                },
                input = conversation.currentMessages.subList(start, end).toList(),
                responseNodeIds = conversation.messageNodes.drop(end).map { it.id },
            )
        }
    }
}

private fun UIMessage.sourceIdentity(): Triple<Uuid, MessageRole, List<UIMessagePart>> =
    Triple(id, role, parts.map { it.sourceIdentity() })

private fun UIMessagePart.sourceIdentity(): UIMessagePart = when (val part = withoutCodemodeTrace()) {
    is UIMessagePart.Reasoning -> part.copy(finishedAt = null)
    is UIMessagePart.Tool -> part.copy(output = part.output.map { it.sourceIdentity() })
    else -> part
}
