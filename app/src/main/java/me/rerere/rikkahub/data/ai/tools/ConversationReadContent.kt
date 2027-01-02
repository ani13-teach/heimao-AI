package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.summary.visibleSummaryText
import kotlin.uuid.Uuid

private const val MAX_READ_CONTEXT_CHARACTERS = 12_000
private const val MAX_READ_MESSAGE_CHARACTERS = 4_000

private data class ConversationReadExcerpt(
    val text: String,
    val offset: Int,
    val totalCharacters: Int,
) {
    val endOffset get() = offset + text.length
}

internal fun buildConversationReadContent(
    messages: List<UIMessage>,
    hitId: Uuid,
    matchText: String? = null,
    offset: Int? = null,
): JsonArray {
    val hitIndex = messages.indexOfFirst { it.id == hitId }
    require(hitIndex >= 0) { "Conversation message not found" }
    val texts = messages.map { message ->
        if (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT) {
            message.visibleSummaryText()
        } else ""
    }
    val hitText = texts[hitIndex]
    require(hitText.isNotBlank()) { "The hit has no visible user or assistant text" }
    val hitOffset = conversationHitOffset(hitText, matchText, offset)
    val excerpts = mutableMapOf(hitIndex to hitText.excerpt(hitOffset, MAX_READ_MESSAGE_CHARACTERS))
    var remaining = MAX_READ_CONTEXT_CHARACTERS - excerpts.getValue(hitIndex).text.length
    for (distance in 1 until messages.size) {
        for (index in listOf(hitIndex - distance, hitIndex + distance)) {
            if (index !in messages.indices || texts[index].isBlank() || remaining <= 0) continue
            val length = minOf(MAX_READ_MESSAGE_CHARACTERS, remaining)
            val start = if (index < hitIndex) (texts[index].length - length).coerceAtLeast(0) else 0
            val excerpt = texts[index].excerpt(start, length)
            if (excerpt.text.isEmpty()) continue
            excerpts[index] = excerpt
            remaining -= excerpt.text.length
        }
    }
    return buildJsonArray {
        excerpts.toSortedMap().forEach { (index, excerpt) ->
            add(buildJsonObject {
                put("message_id", messages[index].id.toString())
                put("role", messages[index].role.name.lowercase())
                put("text", excerpt.text)
                put("offset", excerpt.offset)
                put("total_characters", excerpt.totalCharacters)
                put("truncated", excerpt.offset > 0 || excerpt.endOffset < excerpt.totalCharacters)
                if (index == hitIndex) {
                    if (excerpt.endOffset < excerpt.totalCharacters) put("next_offset", excerpt.endOffset)
                    if (excerpts.size < texts.count { it.isNotBlank() }) put("context_truncated", true)
                }
            })
        }
    }
}

private fun conversationHitOffset(text: String, matchText: String?, offset: Int?): Int {
    if (offset != null) {
        require(offset in 0 until text.length) { "offset must be within the hit message" }
        return offset
    }
    if (matchText.isNullOrBlank()) return 0
    require(matchText.length <= MAX_READ_MESSAGE_CHARACTERS) { "match_text is too long" }
    val matchIndex = text.indexOf(matchText, ignoreCase = true)
    require(matchIndex >= 0) { "match_text was not found in the hit message; search again or use offset" }
    val leadingContext = (MAX_READ_MESSAGE_CHARACTERS - matchText.length) / 2
    return (matchIndex - leadingContext).coerceIn(0, (text.length - MAX_READ_MESSAGE_CHARACTERS).coerceAtLeast(0))
}

private fun String.excerpt(offset: Int, length: Int): ConversationReadExcerpt {
    var start = offset
    if (start > 0 && this[start].isLowSurrogate() && this[start - 1].isHighSurrogate()) start--
    var end = (start + length).coerceAtMost(this.length)
    if (end < this.length && end > start && this[end - 1].isHighSurrogate() && this[end].isLowSurrogate()) end--
    return ConversationReadExcerpt(substring(start, end), start, this.length)
}
