package me.rerere.workspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceRuntimeFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fileSystem = WorkspaceFileSystem()

    @Test fun readsLargeUtf8FilesAcrossPagesWithoutLosingCharacters() {
        val root = temporary.root
        val original = "中文🙂\n".repeat(50000)
        File(root, "large.txt").writeText(original)
        val text = StringBuilder()
        var offset = 0L
        do {
            val page = fileSystem.readTextPage(root, "large.txt", offset, 11999)
            assertFalse(page.text.lastOrNull()?.isHighSurrogate() == true)
            text.append(page.text)
            assertEquals(offset + page.text.length, page.nextOffset)
            offset = page.nextOffset
        } while (page.hasMore)
        assertEquals(original, text.toString())
        assertEquals("", fileSystem.readTextPage(root, "large.txt", Long.MAX_VALUE, 100).text)
        assertEquals("", fileSystem.readTextPage(root, "empty.txt".also { File(root, it).createNewFile() }, 0, 100).text)
    }

    @Test fun directoryPagesIncludeEveryEntryBeyondOldListingLimit() {
        val root = temporary.root
        repeat(520) { File(root, "record-${it.toString().padStart(4, '0')}.csv").writeText("x") }
        File(root, "中文目录").mkdir()
        val entries = mutableListOf<WorkspaceFileEntry>()
        do {
            val page = fileSystem.listPage(root, "", entries.size, 100)
            assertEquals(521, page.totalEntries)
            entries += page.entries
        } while (entries.size < page.totalEntries)
        assertEquals(521, entries.map { it.path }.distinct().size)
        assertTrue(entries.first().isDirectory)
        assertEquals(1L, entries.last().sizeBytes)
        assertTrue(entries.all { it.updatedAt > 0 })
    }

    @Test fun rejectsInvalidPagingAndEscapes() {
        File(temporary.root, "data").writeText("hello")
        for (action in listOf<() -> Unit>(
            { fileSystem.readTextPage(temporary.root, "../outside", 0, 100) },
            { fileSystem.readTextPage(temporary.root, "data", -1, 100) },
            { fileSystem.readTextPage(temporary.root, "data", 0, 0) },
            { fileSystem.readTextPage(temporary.root, "data", 0, 12001) },
            { fileSystem.listPage(temporary.root, "../outside", 0, 100) },
            { fileSystem.listPage(temporary.root, "", -1, 100) },
        )) assertThrows(IllegalArgumentException::class.java) { action() }
    }

    private fun runShell(command: String, python: WorkspaceCommandResult = WorkspaceCommandResult(0, "", "")): WorkspaceCommandResult {
        val root = temporary.root
        return KotlinWorkspaceShellRunner(WorkspacePythonExecutor { _, _, _, _ -> python }).execute(
            WorkspaceShellContext("test", command, "", root, root, root, root, 30000),
        )
    }

    @Test fun largeShellOutputCanBeReadBackFromItsWorkspacePath() {
        val original = "数据\n".repeat(60000)
        val source = File(temporary.root, "data.txt").apply { writeText(original) }
        assertTrue(source.length() < 512 * 1024)
        val result = runShell("cat data.txt")
        assertEquals(0, result.exitCode)
        assertTrue(result.truncated)
        assertTrue(result.outputComplete)
        assertEquals(MAX_OUTPUT_CHARS, result.stdout.length)
        assertEquals(original, File(temporary.root, result.stdoutPath!!.removePrefix("/workspace/")).readText())
        assertTrue(result.stdoutPath.startsWith("/workspace/.tmp/shell-"))
        assertNotEquals(result.stdoutPath, runShell("cat data.txt").stdoutPath)
    }

    @Test fun pythonExceptionAndGeneratedFilesSurviveCommandDispatch() {
        val result = WorkspaceCommandResult(1, "", "ValueError", stdoutPath = "/workspace/.tmp/run/stdout.txt",
            stderrPath = "/workspace/.tmp/run/stderr.txt", exceptionType = "ValueError", exceptionLine = 3,
            generatedFiles = listOf("/workspace/result.csv"))
        assertEquals(result, runShell("python3 -", result))
    }

    @Test fun pythonScriptPathPreservesQuotesSpacesAndUnicode() {
        var actualArgs = emptyList<String>()
        val runner = KotlinWorkspaceShellRunner(WorkspacePythonExecutor { _, args, _, _ ->
            actualArgs = args
            WorkspaceCommandResult(0, "ok", "", createdFiles = listOf("/workspace/result.csv"),
                movedFiles = listOf(WorkspaceFileMove("/workspace/a.csv", "/workspace/archive/a.csv")))
        })
        val root = temporary.root
        val result = runner.execute(WorkspaceShellContext("test", "python3 '/workspace/数据/a'\\''b c.py'", "",
            root, root, root, root, 30000))
        assertEquals(0, result.exitCode)
        assertEquals(listOf("/workspace/数据/a'b c.py"), actualArgs)
        assertEquals(listOf("/workspace/result.csv"), result.createdFiles)
        assertEquals(1, result.movedFiles.size)
    }

    @Test fun pipelinesAndRedirectsUseFullSavedPythonOutput() {
        val original = "row\n".repeat(50000)
        File(temporary.root, "full-stdout").writeText(original)
        File(temporary.root, "full-stderr").writeText("")
        val python = WorkspaceCommandResult(0, original.take(MAX_OUTPUT_CHARS), "", truncated = true,
            stdoutPath = "/workspace/full-stdout", stderrPath = "/workspace/full-stderr")
        val pipeline = runShell("python3 - | wc -l", python)
        assertEquals(pipeline.stderr, 0, pipeline.exitCode)
        assertEquals("50000\n", pipeline.stdout)
        assertFalse(pipeline.truncated)
        val redirect = runShell("python3 - > result.csv", python)
        assertEquals(redirect.stderr, 0, redirect.exitCode)
        assertEquals(original, File(temporary.root, "result.csv").readText())
        val incomplete = runShell("python3 - | wc -l; touch forbidden", python.copy(outputComplete = false))
        assertNotEquals(0, incomplete.exitCode)
        assertTrue(incomplete.stderr.contains("incomplete"))
        assertFalse(File(temporary.root, "forbidden").exists())
    }

    @Test fun unsupportedSyntaxIncludesActionableAlternativesBeforeWriting() {
        val heredoc = runShell("touch forbidden; python3 - <<'EOF'\nprint(1)\nEOF")
        assertTrue(heredoc.stderr, heredoc.stderr.contains("workspace_python"))
        assertFalse(File(temporary.root, "forbidden").exists())
        assertTrue(runShell("for f in *.csv; do echo $" + "f; done").stderr.contains("workspace_python"))
        val redirection = runShell("echo hello 2>/dev/null")
        assertTrue(redirection.stderr, redirection.stderr.contains("stderr field"))
        assertEquals("", redirection.stdout)
    }
}
