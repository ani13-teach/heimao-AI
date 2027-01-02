package me.rerere.rikkahub.data.db.fts

internal data class MessageSearchSnippet(
    val text: String,
    val highlights: List<IntRange>,
)

internal fun parseMessageSearchSnippet(
    markedText: String,
    startMarker: String,
    endMarker: String,
): MessageSearchSnippet {
    val text = StringBuilder()
    val highlights = mutableListOf<IntRange>()
    var offset = 0
    while (offset < markedText.length) {
        val start = markedText.indexOf(startMarker, offset)
        val end = if (start < 0) -1 else markedText.indexOf(endMarker, start + startMarker.length)
        if (end < 0) {
            text.append(markedText, offset, markedText.length)
            break
        }
        text.append(markedText, offset, start)
        val highlightStart = text.length
        text.append(markedText, start + startMarker.length, end)
        if (text.length > highlightStart) highlights += highlightStart until text.length
        offset = end + endMarker.length
    }
    return MessageSearchSnippet(text.toString(), highlights)
}
