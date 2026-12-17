package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import me.rerere.workspace.*
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspaceNativeSearchTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun manager() = WorkspaceManager(temporary.newFolder(), shellRunner = object : WorkspaceShellRunner {
        override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult = error("Search must not execute shell or Python")
    }, portableRuntime = true).apply { ensureWorkspaceFiles("search") }
    private fun write(manager: WorkspaceManager, path: String, text: String) = File(manager.filesDir("search"), path).apply {
        requireNotNull(parentFile).mkdirs(); writeText(text)
    }
    private fun search(manager: WorkspaceManager, options: NativeSearchOptions, path: String = "") = executeNativeSearch(manager, "search", path, options)
    private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
    private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean
    private fun JsonObject.hits() = getValue("matches").jsonArray.map { it.jsonObject }
    private fun JsonObject.paths() = hits().map { it.getValue("path").jsonPrimitive.content }.toSet()

    @Test fun `default traversal includes hidden and backup directories and optional exclusions are explicit`() {
        val manager = manager()
        val paths = listOf("current.md", ".git/old.md", ".tmp/old.md", "memory_backup/old.md", "nested/.tmp/old.md")
        paths.forEach { write(manager, it, "71.65%") }
        val all = search(manager, NativeSearchOptions("71.65%"))
        assertEquals(paths.map { "/workspace/$it" }.toSet(), all.paths())
        assertTrue(all.bool("coverageComplete"))
        val filtered = search(manager, NativeSearchOptions("71.65%", excludeDirs = listOf(".git", ".tmp", "memory_backup")))
        assertEquals(setOf("/workspace/current.md"), filtered.paths())
        assertEquals(4, filtered.getValue("skippedCounts").jsonObject.int("excluded_directory"))
        assertEquals(4, filtered.int("skippedDirectoriesCount")); assertEquals(0, filtered.int("skippedFilesCount"))
        assertTrue(filtered.bool("countsComplete"))
        assertEquals(0, search(manager, NativeSearchOptions("71.65%", excludeDirs = listOf(".tmp")), ".tmp/old.md").int("matchedLines"))
    }

    @Test fun `literal is the default and regex and Unicode case handling are opt in`() {
        val manager = manager()
        write(manager, "口径.md", "71.65%\n71x65%\n3σ=100nm (690)\nAlpha\nalpha\n2337\n")
        assertEquals(1, search(manager, NativeSearchOptions("71.65%")).int("matchedLines"))
        assertEquals(1, search(manager, NativeSearchOptions("3σ=100nm (690)")).int("matchedLines"))
        assertEquals(2, search(manager, NativeSearchOptions("71.65%", regex = true)).int("matchedLines"))
        assertEquals(1, search(manager, NativeSearchOptions("Alpha")).int("matchedLines"))
        assertEquals(2, search(manager, NativeSearchOptions("Alpha", ignoreCase = true)).int("matchedLines"))
        assertEquals(1, search(manager, NativeSearchOptions("Σ", ignoreCase = true)).int("matchedLines"))
        assertEquals(1, search(manager, NativeSearchOptions("Σ", regex = true, ignoreCase = true)).int("matchedLines"))
        assertEquals(2, search(manager, NativeSearchOptions("690|2337", regex = true)).int("matchedLines"))
        assertThrows(com.google.re2j.PatternSyntaxException::class.java) { search(manager, NativeSearchOptions("[", regex = true)) }
        assertThrows(com.google.re2j.PatternSyntaxException::class.java) { search(manager, NativeSearchOptions("(?<=a)b", regex = true)) }
        assertThrows(com.google.re2j.PatternSyntaxException::class.java) { search(manager, NativeSearchOptions("(a)\\1", regex = true)) }
    }

    @Test fun `extension filtering recursive switch single file and subtree search preserve scope`() {
        val manager = manager()
        listOf("a.MD", "b.csv", "c.json", "d.txt", "nested/e.md").forEach { write(manager, it, "hit") }
        assertEquals(4, search(manager, NativeSearchOptions("hit", extensions = listOf(".md", ".csv", ".json"))).int("matchedLines"))
        assertEquals(4, search(manager, NativeSearchOptions("hit", recursive = false)).int("matchedLines"))
        assertEquals(setOf("/workspace/nested/e.md"), search(manager, NativeSearchOptions("hit"), "nested").paths())
        assertEquals(setOf("/workspace/a.MD"), search(manager, NativeSearchOptions("hit"), "a.MD").paths())
    }

    @Test fun `context line numbers CRLF BOM and long matching lines are bounded and readable`() {
        val manager = manager()
        val source = "\uFEFFbefore\r\n" + "x".repeat(700) + "needle" + "y".repeat(700) + "\r\nafter\r\n"
        val file = write(manager, "long.md", source)
        val result = search(manager, NativeSearchOptions("needle"))
        val hit = result.hits().single()
        assertEquals(2, hit.int("line")); assertEquals(701, hit.int("column"))
        val context = result.getValue("contextBlocks").jsonArray[hit.int("contextBlock")].jsonObject.getValue("lines").jsonArray
        val match = context.single { it.jsonObject.int("line") == 2 }.jsonObject
        assertTrue(match.getValue("text").jsonPrimitive.content.contains("needle"))
        assertTrue(match.getValue("text").jsonPrimitive.content.length <= 500)
        assertTrue(match.bool("truncated"))
        assertEquals("before", context.first().jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("after", context[2].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(source, file.readText())
    }

    @Test fun `result and serialized output caps retain complete counts when traversal completes`() {
        val manager = manager()
        write(manager, "many.txt", "hit hit\n".repeat(120))
        val limited = search(manager, NativeSearchOptions("hit", limit = 3, contextLines = 0))
        assertEquals(3, limited.int("returnedMatches")); assertEquals(120, limited.int("matchedLines"))
        assertTrue(limited.bool("truncated")); assertTrue(limited.bool("countsComplete"))
        assertEquals(1, limited.int("scannedFiles"))
        write(manager, "wide.txt", ("hit" + "x".repeat(2000) + "\n").repeat(100))
        val wide = search(manager, NativeSearchOptions("hit", limit = 100, contextLines = 5), "wide.txt")
        assertTrue(wide.bool("truncated")); assertEquals(100, wide.int("matchedLines"))
        assertTrue(wide.getValue("matches").toString().length + wide.getValue("contextBlocks").toString().length <= 24_000)
    }

    @Test fun `overlapping contexts merge into blocks without repeating source lines`() {
        val manager = manager()
        write(manager, "adjacent.md", "before\nhit one\nhit two\nafter\nfar\nfar\nfar\nfar\nfar\nhit three\nend")
        val result = search(manager, NativeSearchOptions("hit", contextLines = 1))
        val blocks = result.getValue("contextBlocks").jsonArray.map { it.jsonObject }
        assertEquals(3, result.int("returnedMatches")); assertEquals(2, blocks.size)
        assertEquals(listOf(0, 0, 1), result.hits().map { it.int("contextBlock") })
        assertEquals(1, blocks[0].int("startLine")); assertEquals(4, blocks[0].int("endLine"))
        val lineNumbers = blocks.flatMap { it.getValue("lines").jsonArray.map { row -> row.jsonObject.int("line") } }
        assertEquals(lineNumbers.distinct(), lineNumbers)
    }

    @Test fun `dense line breaks and zero width regex retain correct line and column boundaries`() {
        val manager = manager()
        write(manager, "dense.txt", "\n".repeat(100_000) + "needle\rnext\r\nend")
        val result = search(manager, NativeSearchOptions("needle", contextLines = 1))
        assertEquals(100_001, result.hits().single().int("line"))
        assertTrue(result.bool("scanComplete"))
        val rows = result.getValue("contextBlocks").jsonArray.single().jsonObject.getValue("lines").jsonArray
        assertEquals(listOf("", "needle", "next"), rows.map { it.jsonObject.getValue("text").jsonPrimitive.content })
        write(manager, "end.txt", "🙂")
        val ending = search(manager, NativeSearchOptions("$", regex = true), "end.txt")
        assertEquals(3, ending.hits().single().int("column"))
        write(manager, "empty.txt", "")
        assertEquals(0, search(manager, NativeSearchOptions("^", regex = true), "empty.txt").int("matchedLines"))
        write(manager, "newline.txt", "one\r\ntwo\n")
        assertEquals(2, search(manager, NativeSearchOptions("$", regex = true), "newline.txt").int("matchedLines"))
    }

    @Test fun `binary invalid UTF8 and oversized files are reported and never counted as searched`() {
        val manager = manager()
        write(manager, "good.txt", "hit")
        write(manager, "binary.dat", "hit\u0000")
        write(manager, "invalid.dat", "").writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
        write(manager, "large.txt", "hit".repeat(10))
        val result = search(manager, NativeSearchOptions("hit", maxFileBytes = 10))
        assertEquals(setOf("/workspace/good.txt"), result.paths())
        val skips = result.getValue("skippedCounts").jsonObject
        assertEquals(1, skips.int("binary")); assertEquals(1, skips.int("invalid_utf8")); assertEquals(1, skips.int("file_too_large"))
        assertEquals(1, result.int("scannedFiles")); assertEquals(3, result.int("skippedFilesCount"))
        assertEquals(4, result.int("examinedFilesCount")); assertTrue(result.bool("scanComplete"))
        assertFalse(result.bool("countsComplete")); assertFalse(result.bool("coverageComplete"))
    }

    @Test fun `total read budget reports incomplete traversal and actual scanned file count`() {
        val manager = manager()
        val content = "hit" + "x".repeat(8 * 1024 * 1024 - 3)
        repeat(9) { write(manager, "file$it.txt", content) }
        val result = search(manager, NativeSearchOptions("hit", contextLines = 0))
        assertFalse(result.bool("scanComplete")); assertFalse(result.bool("countsComplete")); assertTrue(result.bool("truncated"))
        assertEquals("total_bytes_limit", result.getValue("stopReason").jsonPrimitive.content)
        assertEquals(8, result.int("scannedFiles")); assertEquals(8, result.int("matchedFiles"))
        assertEquals(64 * 1024 * 1024, result.int("bytesRead"))
    }

    @Test fun `invalid options missing paths and escapes fail before traversal`() {
        val manager = manager()
        listOf("../outside", "missing").forEach { path ->
            assertThrows(IllegalArgumentException::class.java) { search(manager, NativeSearchOptions("hit"), path) }
        }
        listOf<() -> Unit>(
            { NativeSearchOptions("") }, { NativeSearchOptions("a\nb") }, { NativeSearchOptions("hit", limit = 101) },
            { NativeSearchOptions("hit", contextLines = 6) }, { NativeSearchOptions("hit", extensions = listOf("md")) },
            { NativeSearchOptions("hit", excludeDirs = listOf("../outside")) }, { NativeSearchOptions("hit", maxFileBytes = SEARCH_MAX_FILE_BYTES + 1) },
        ).forEach { operation -> assertThrows(IllegalArgumentException::class.java) { operation() } }
    }

    @Test fun `symbolic links are skipped and outside link roots are rejected when supported`() {
        val manager = manager()
        write(manager, "good.txt", "hit")
        val outside = temporary.newFolder().apply { File(this, "private.txt").writeText("hit private") }
        try { Files.createSymbolicLink(File(manager.filesDir("search"), "escape").toPath(), outside.toPath()) }
        catch (unsupported: UnsupportedOperationException) { assumeNoException(unsupported); return }
        catch (denied: java.nio.file.FileSystemException) { assumeNoException(denied); return }
        val result = search(manager, NativeSearchOptions("hit"))
        assertEquals(setOf("/workspace/good.txt"), result.paths())
        assertEquals(1, result.getValue("skippedCounts").jsonObject.int("symbolic_link"))
        assertThrows(IllegalArgumentException::class.java) { search(manager, NativeSearchOptions("hit"), "escape") }
    }

    @Test(timeout = 15_000) fun `cancellation propagates and nested repetition regex finishes without backtracking`() {
        val manager = manager()
        write(manager, "long.txt", "a".repeat(30_000))
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { search(manager, NativeSearchOptions("hit")) }
        } finally { Thread.interrupted() }
        val result = search(manager, NativeSearchOptions("(a+)+b", regex = true))
        assertEquals(0, result.int("matchedLines"))
        assertTrue(result.bool("scanComplete")); assertTrue(result.bool("countsComplete")); assertFalse(result.bool("truncated"))
    }
}
