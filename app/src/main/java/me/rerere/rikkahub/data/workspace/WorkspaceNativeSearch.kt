package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import com.google.re2j.Pattern

internal const val SEARCH_MAX_RESULTS = 100
internal const val SEARCH_MAX_FILE_BYTES = 10 * 1024 * 1024
private const val SEARCH_MAX_TOTAL_BYTES = 64 * 1024 * 1024
private const val SEARCH_MAX_ENTRIES = 10_000
private const val SEARCH_OUTPUT_CHARS = 24_000

internal data class NativeSearchOptions(
    val query: String,
    val regex: Boolean = false,
    val ignoreCase: Boolean = false,
    val recursive: Boolean = true,
    val excludeDirs: List<String> = emptyList(),
    val extensions: List<String> = emptyList(),
    val limit: Int = 50,
    val contextLines: Int = 2,
    val maxFileBytes: Int = 8 * 1024 * 1024,
) {
    init {
        require(query.isNotEmpty() && query.length <= 1000 && '\n' !in query && '\r' !in query) { "query must contain 1..1000 characters on one line" }
        require(limit in 1..SEARCH_MAX_RESULTS && contextLines in 0..5) { "limit must be 1..100 and contextLines 0..5" }
        require(maxFileBytes in 1..SEARCH_MAX_FILE_BYTES) { "maxFileBytes must be 1..$SEARCH_MAX_FILE_BYTES" }
        require(excludeDirs.size <= 30 && excludeDirs.all { it.isNotBlank() && it !in setOf(".", "..") && it.none { c -> c == '/' || c == '\\' || c == '\u0000' } }) { "excludeDirs must contain up to 30 directory names without path separators" }
        require(extensions.size <= 30 && extensions.all { it.matches(Regex("\\.[\\p{L}\\p{N}_-]{1,20}")) }) { "extensions must contain up to 30 suffixes such as .md or .csv" }
    }
}

private class SearchStopped(val reason: String) : RuntimeException()

// RE2/J reads this sequence directly on Android and JVM, preserving cancellation and work limits.
private class SearchBudget {
    private val deadline = System.nanoTime() + 10_000_000_000L
    private var accesses = 0L
    fun check() {
        nativeCheck()
        if (System.nanoTime() >= deadline) throw SearchStopped("time_limit")
    }
    fun sequence(text: CharSequence): CharSequence = object : CharSequence {
        override val length: Int get() = text.length
        override fun get(index: Int): Char {
            if (++accesses % 1024L == 0L) check()
            if (accesses > 50_000_000L) throw SearchStopped("regex_work_limit")
            return text[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = sequence(text.subSequence(startIndex, endIndex))
        override fun toString(): String = text.toString()
    }
}

private class SearchLines(private val text: String, budget: SearchBudget) {
    private val starts: IntArray
    val lastIndex: Int get() = starts.lastIndex
    init {
        var count = 1
        for (i in text.indices) {
            if (i % 4096 == 0) budget.check()
            if (text[i] == '\n' || (text[i] == '\r' && text.getOrNull(i + 1) != '\n')) count++
        }
        if (text.isEmpty() || text.last() == '\n' || text.last() == '\r') count--
        starts = IntArray(count)
        var next = 1
        for (i in text.indices) {
            if (i % 4096 == 0) budget.check()
            if ((text[i] == '\n' || (text[i] == '\r' && text.getOrNull(i + 1) != '\n')) && next < starts.size) starts[next++] = i + 1
        }
    }
    operator fun get(index: Int): String {
        val start = starts[index]
        var end = if (index == lastIndex) text.length else starts[index + 1]
        if (end > start && text[end - 1] == '\n') end--
        if (end > start && text[end - 1] == '\r') end--
        return text.substring(start, end)
    }
}

internal fun executeNativeSearch(manager: WorkspaceManager, root: String, path: String, options: NativeSearchOptions): JsonObject {
    val workspace = manager.filesDir(root).canonicalFile
    val start = manager.browserDirectory(root, WorkspaceStorageArea.FILES, path)
    require(start.exists() && (start.isDirectory || start.isFile)) { "Search path must name an existing file or directory" }
    val pattern = if (options.regex) Pattern.compile(options.query,
        if (options.ignoreCase) Pattern.CASE_INSENSITIVE else 0) else null
    val budget = SearchBudget()
    val matches = mutableListOf<JsonObject>()
    val contextBlocks = mutableListOf<JsonObject>()
    val skipped = mutableListOf<JsonObject>()
    val skipCounts = linkedMapOf<String, Int>()
    var scannedFiles = 0
    var skippedFilesCount = 0
    var skippedDirectoriesCount = 0
    var examinedFilesCount = 0
    var matchedFiles = 0
    var matchedLines = 0
    var visitedEntries = 0
    var bytesRead = 0L
    var outputChars = 4
    var skippedChars = 0
    var truncated = false
    var scanComplete = true
    var stopReason: String? = null

    fun relative(file: File) = file.relativeTo(workspace).invariantSeparatorsPath
    fun skip(file: File, reason: String) {
        skipCounts[reason] = (skipCounts[reason] ?: 0) + 1
        if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) skippedDirectoriesCount++ else skippedFilesCount++
        val entry = buildJsonObject { put("path", "/workspace/${relative(file)}"); put("reason", reason) }
        val chars = entry.toString().length
        if (skipped.size < 20 && skippedChars + chars <= NATIVE_SAMPLE_CHARS) { skipped += entry; skippedChars += chars }
    }
    fun safe(file: File): Boolean {
        val canonical = file.canonicalFile
        return canonical == workspace || canonical.toPath().startsWith(workspace.toPath())
    }
    fun excerpt(line: String, focus: Int = 0): JsonObject {
        var from = (focus - 150).coerceAtLeast(0).coerceAtMost(line.length)
        if (from in 1 until line.length && line[from].isLowSurrogate()) from--
        var to = (from + 500).coerceAtMost(line.length)
        if (to < line.length && to > from && line[to - 1].isHighSurrogate()) to--
        return buildJsonObject {
            put("text", line.substring(from, to)); put("startColumn", from + 1)
            put("truncated", from > 0 || to < line.length)
        }
    }
    fun scan(file: File) {
        if (options.extensions.isNotEmpty() && options.extensions.none { file.name.endsWith(it, ignoreCase = true) }) return
        examinedFilesCount++
        val size = file.length()
        if (size > options.maxFileBytes) { skip(file, "file_too_large"); return }
        if (bytesRead + size > SEARCH_MAX_TOTAL_BYTES) throw SearchStopped("total_bytes_limit")
        try {
            val bytes = file.inputStream().use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    budget.check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytesRead += count
                    if (bytesRead > SEARCH_MAX_TOTAL_BYTES) throw SearchStopped("total_bytes_limit")
                    if (output.size() + count > options.maxFileBytes) { skip(file, "file_too_large"); return }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            if (bytes.any { it == 0.toByte() }) { skip(file, "binary"); return }
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
            if (text.any { it.code < 32 && it !in "\t\r\n\u000C" }) { skip(file, "binary"); return }
            val lines = SearchLines(text, budget)
            scannedFiles++
            var fileMatched = false
            var blockIndex: Int? = null
            val returnedColumns = mutableMapOf<Int, Int>()
            for (index in 0..lines.lastIndex) {
                budget.check()
                val line = lines[index]
                val column = if (pattern != null) {
                    val matcher = pattern.matcher(budget.sequence(line))
                    if (matcher.find()) matcher.start() else -1
                } else line.indexOf(options.query, ignoreCase = options.ignoreCase)
                if (column < 0) continue
                if (!fileMatched) { fileMatched = true; matchedFiles++ }
                matchedLines++
                if (matches.size >= options.limit) { truncated = true; continue }
                val from = (index - options.contextLines).coerceAtLeast(0)
                val to = (index + options.contextLines).coerceAtMost(lines.lastIndex)
                val previous = blockIndex?.let { contextBlocks[it] }
                val merge = previous != null && from + 1 <= previous.getValue("endLine").jsonPrimitive.int + 1
                val first = if (merge) previous.getValue("startLine").jsonPrimitive.int - 1 else from
                val last = if (merge) maxOf(to, previous.getValue("endLine").jsonPrimitive.int - 1) else to
                val targetBlock = if (merge) requireNotNull(blockIndex) else contextBlocks.size
                val hit = buildJsonObject {
                    put("path", "/workspace/${relative(file)}"); put("line", index + 1); put("column", column + 1)
                    put("contextBlock", targetBlock)
                }
                val block = buildJsonObject {
                    put("path", "/workspace/${relative(file)}"); put("startLine", first + 1); put("endLine", last + 1)
                    put("lines", buildJsonArray {
                        for (i in first..last) add(buildJsonObject {
                            put("line", i + 1)
                            val focus = if (i == index) column else returnedColumns[i] ?: 0
                            excerpt(lines[i], focus).forEach { (key, value) -> put(key, value) }
                        })
                    })
                }
                val nextChars = outputChars + hit.toString().length + block.toString().length -
                    (if (merge) previous.toString().length else 0) +
                    (if (matches.isEmpty()) 0 else 1) + (if (!merge && contextBlocks.isNotEmpty()) 1 else 0)
                if (nextChars <= SEARCH_OUTPUT_CHARS) {
                    matches += hit
                    if (merge) contextBlocks[targetBlock] = block else contextBlocks += block
                    blockIndex = targetBlock
                    returnedColumns[index] = column
                    outputChars = nextChars
                } else truncated = true
            }
        } catch (error: java.nio.charset.CharacterCodingException) { skip(file, "invalid_utf8") }
        catch (error: IOException) { skip(file, "unreadable") }
    }
    fun visit(file: File, depth: Int) {
        budget.check()
        if (++visitedEntries > SEARCH_MAX_ENTRIES) throw SearchStopped("entry_limit")
        if (Files.isSymbolicLink(file.toPath())) { skip(file, "symbolic_link"); return }
        if (!safe(file)) { skip(file, "outside_workspace"); return }
        if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) {
            if (relative(file).split('/').any { it in options.excludeDirs }) {
                skip(file, "excluded_directory"); return
            }
            if (!options.recursive && depth > 0) { skip(file, "non_recursive_directory"); return }
            try {
                Files.newDirectoryStream(file.toPath()).use { entries ->
                    for (child in entries) visit(child.toFile(), depth + 1)
                }
            } catch (error: IOException) { skip(file, "unreadable_directory") }
            catch (error: java.nio.file.DirectoryIteratorException) { skip(file, "unreadable_directory") }
        } else if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
            if (relative(file).split('/').dropLast(1).any { it in options.excludeDirs }) skip(file, "excluded_directory")
            else scan(file)
        }
    }
    try { visit(start, 0) }
    catch (stopped: SearchStopped) { scanComplete = false; stopReason = stopped.reason }
    catch (error: StackOverflowError) { scanComplete = false; stopReason = "complexity_limit" }
    return buildJsonObject {
        put("execution", "native"); put("path", if (path.isEmpty()) "/workspace" else "/workspace/$path")
        put("matches", JsonArray(matches)); put("returnedMatches", matches.size)
        put("contextBlocks", JsonArray(contextBlocks))
        put("matchedLines", matchedLines); put("matchedFiles", matchedFiles); put("scannedFiles", scannedFiles)
        put("examinedFilesCount", examinedFilesCount)
        put("skippedFilesCount", skippedFilesCount); put("skippedDirectoriesCount", skippedDirectoriesCount)
        val coverageComplete = scanComplete && skipCounts.keys.none { it !in setOf("excluded_directory", "non_recursive_directory") }
        put("countsComplete", coverageComplete); put("scanComplete", scanComplete)
        put("coverageComplete", coverageComplete)
        put("truncated", truncated || !scanComplete)
        stopReason?.let { put("stopReason", it) }
        put("skipped", JsonArray(skipped)); put("skippedCounts", buildJsonObject { skipCounts.forEach { (reason, count) -> put(reason, count) } })
        put("skippedListTruncated", skipCounts.values.sum() > skipped.size)
        put("bytesRead", bytesRead)
    }
}
