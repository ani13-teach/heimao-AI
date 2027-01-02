package me.rerere.ai.provider

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning

/** Interrupted reasoning remains visible but cannot be replayed as a signed protocol block. */
internal fun UIMessagePart.isInterruptedReasoning(): Boolean =
    this is UIMessagePart.Reasoning && metadata?.get("retry_interrupted") == JsonPrimitive(true)

internal data class RetryContinuation(
    val responseMessages: List<UIMessage>,
    val requestSuffix: List<UIMessage>,
)

/** Only retain received text; incomplete tool arguments and media cannot be replayed safely. */
internal fun prepareRetryContinuation(
    original: List<UIMessage>,
    partial: List<UIMessage>,
): RetryContinuation? {
    val last = partial.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return null
    val originalLast = original.lastOrNull()?.takeIf { it.id == last.id }
    val originalParts = originalLast?.parts.orEmpty()
    val received = last.parts.drop(originalParts.size).filter {
        (it is UIMessagePart.Text && it.text.isNotEmpty()) ||
            (it is UIMessagePart.Reasoning && it.reasoning.isNotEmpty())
    }
    if (received.isEmpty()) return null

    val answer = received.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    val reasoning = received.filterIsInstance<UIMessagePart.Reasoning>().joinToString("\n") { it.reasoning }
    val instruction = buildString {
        append("The previous response was interrupted unexpectedly. Continue the same task from the exact point where it stopped. ")
        append("Do not repeat the received answer, restart it, or add an introduction about continuing. ")
        append("Preserve the language and formatting, including any unfinished sentence or code block. ")
        append("Return only the remaining output. Any incomplete tool call was discarded; generate it again if still needed.")
        if (reasoning.isNotBlank()) {
            append("\nUse the following received reasoning as context to continue the task:\n")
            append(reasoning)
        }
    }
    val suffix = buildList {
        if (answer.isNotEmpty()) add(UIMessage.assistant(answer).copy(isSynthetic = true))
        add(UIMessage.user(instruction).copy(isSynthetic = true))
    }
    val retainedParts = received.map { part ->
        if (part is UIMessagePart.Reasoning) {
            part.copy(metadata = JsonObject(mapOf("retry_interrupted" to JsonPrimitive(true))))
        } else if (part is UIMessagePart.Text) part.copy(metadata = null) else part
    }
    val retained = last.copy(parts = originalParts + retainedParts, finishedAt = null).finishReasoning()
    return RetryContinuation(partial.dropLast(1) + retained, suffix)
}
