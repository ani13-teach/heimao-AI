package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import java.io.Reader

internal fun processNativeText(reader: Reader, path: String, params: JsonObject): NativeFileResult {
    val action = params.nativeString("action")
    require(action in setOf("search", "replace", "deduplicate")) { "action must be search, replace or deduplicate" }
    val source = nativeReadText(reader, 8 * 1024 * 1024)
    val ignoreCase = params.nativeBoolean("ignoreCase")
    val query = if (action == "deduplicate") "" else params.nativeString("query").also {
        require(it.isNotEmpty()) { "query must not be empty" }
        if (action == "search") require(it.none { c -> c == '\r' || c == '\n' }) { "Search query must fit on one line" }
    }
    val lines = source.lineSequence().let { sequence ->
        if (source.isEmpty()) emptySequence() else if (source.endsWith('\n') || source.endsWith('\r')) sequence.dropLastLine() else sequence
    }
    if (action == "search") {
        val limit = params.nativeInt("limit", 20, 0..100)
        val matches = mutableListOf<JsonElement>()
        var lineCount = 0
        var matchingLines = 0
        var occurrences = 0L
        var sampleChars = 0
        var truncated = false
        lines.forEach { line ->
            nativeCheck()
            lineCount++
            var start = line.indexOf(query, ignoreCase = ignoreCase)
            if (start >= 0) {
                matchingLines++
                if (matchingLines <= limit) {
                    val from = (start - 80).coerceAtLeast(0)
                    val excerpt = line.substring(from, (from + 400).coerceAtMost(line.length))
                    val match = buildJsonObject {
                        put("line", lineCount); put("column", start + 1); put("text", excerpt)
                        put("excerptStartColumn", from + 1); put("textTruncated", from > 0 || excerpt.length < line.length)
                    }
                    val size = match.toString().length
                    if (sampleChars + size <= NATIVE_SAMPLE_CHARS) { matches += match; sampleChars += size } else truncated = true
                }
            }
            while (start >= 0) {
                nativeCheck()
                occurrences++
                start = line.indexOf(query, start + query.length, ignoreCase)
            }
        }
        return NativeFileResult(buildJsonObject {
            put("path", path); put("lineCount", lineCount); put("matchingLines", matchingLines)
            put("occurrences", occurrences); put("matches", JsonArray(matches))
            put("previewTruncated", truncated || matchingLines > matches.size)
        })
    }
    val output = StringBuilder()
    fun append(value: String) {
        require(output.length.toLong() + value.length <= NATIVE_MAX_OUTPUT_BYTES) { "Result exceeds 2 MiB; use workspace_python" }
        output.append(value)
    }
    val data = if (action == "replace") {
        val replacement = params.nativeString("replacement")
        var start = 0
        var count = 0
        while (true) {
            nativeCheck()
            val next = source.indexOf(query, start, ignoreCase)
            if (next < 0) { append(source.substring(start)); break }
            append(source.substring(start, next))
            append(replacement)
            count++
            start = next + query.length
        }
        buildJsonObject { put("replacements", count) }
    } else {
        require(!ignoreCase) { "deduplicate compares exact lines; ignoreCase must be false" }
        val seen = linkedSetOf<String>()
        val newline = Regex("\r\n|\r|\n").find(source)?.value ?: "\n"
        var count = 0
        lines.forEach { line ->
            nativeCheck()
            count++
            require(count <= NATIVE_MAX_RECORDS) { "Text exceeds 100000 lines; use workspace_python" }
            if (seen.add(line)) {
                if (seen.size > 1) append(newline)
                append(line)
            }
        }
        if (seen.isNotEmpty() && (source.endsWith('\n') || source.endsWith('\r'))) append(newline)
        buildJsonObject { put("inputLineCount", count); put("lineCount", seen.size); put("removedLines", count - seen.size) }
    }
    val text = output.toString()
    require(text.toByteArray(Charsets.UTF_8).size <= NATIVE_MAX_OUTPUT_BYTES) { "Result exceeds 2 MiB; use workspace_python" }
    return NativeFileResult(data, text)
}

private fun Sequence<String>.dropLastLine(): Sequence<String> = sequence {
    val iterator = this@dropLastLine.iterator()
    if (iterator.hasNext()) {
        var previous = iterator.next()
        while (iterator.hasNext()) { yield(previous); previous = iterator.next() }
    }
}
