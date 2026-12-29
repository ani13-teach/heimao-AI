package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.workspace.AssistantWorkspaceAccessGate
import me.rerere.rikkahub.data.workspace.WorkspaceAccessRevokedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import me.rerere.rikkahub.data.workspace.MAX_WORKSPACE_SHELL_COMMAND_CHARS
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.rikkahub.data.ai.transformers.buildWorkspacePrompt
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import org.junit.Test

class WorkspaceToolsTest {
    @get:org.junit.Rule val temporary = org.junit.rules.TemporaryFolder()

    @Test
    fun `workspace gate rejects stale owner and binding`() = runBlocking {
        var owner = "assistant-a"
        var binding: String? = "workspace-a"
        val gate = AssistantWorkspaceAccessGate(
            readConversationOwner = { owner },
            readAssistantBinding = { binding },
        )

        assertEquals(
            "ok",
            gate.withWorkspaceAccess("assistant-a", "conversation-a", "workspace-a") { "ok" },
        )

        binding = "workspace-b"
        assertThrows(WorkspaceAccessRevokedException::class.java) {
            runBlocking {
                gate.withWorkspaceAccess("assistant-a", "conversation-a", "workspace-a") { "unexpected" }
            }
        }

        binding = "workspace-a"
        owner = "assistant-b"
        assertThrows(WorkspaceAccessRevokedException::class.java) {
            runBlocking {
                gate.withWorkspaceAccess("assistant-a", "conversation-a", "workspace-a") { "unexpected" }
            }
        }
        Unit
    }

    @Test
    fun `workspace shell exposes one unified schema without a mode parameter`() {
        val schema = workspaceShellParametersSchema()

        assertEquals(setOf("command", "cwd", "timeout"), schema.keys)
        assertFalse(schema.containsKey("mode"))
        assertTrue(workspaceShellDescription().contains("Python"))
        assertTrue(workspaceShellDescription().contains("pipelines"))
        assertTrue(workspaceShellDescription().contains("not a complete Bash"))
        assertFalse(workspaceShellDescription().contains("workspace_apt_plan"))
        assertFalse(workspaceShellDescription().contains("PRoot"))
        assertFalse(workspaceShellDescription().contains("package mode"))
    }

    @Test
    fun `compact prompt keeps essential rules and capabilities remain available on demand`() {
        val capabilities = workspaceCapabilities()
        val shell = capabilities.getValue("shell").jsonObject
        listOf("loops", "heredoc", "globExpansion", "stderrRedirection", "systemPackageInstallation").forEach {
            assertFalse(shell.getValue(it).jsonPrimitive.boolean)
        }
        val prompt = buildWorkspacePrompt(WorkspaceEntity(
            id = "test", name = "test", root = "test", createdAt = 0, updatedAt = 0, lastAccessAt = null,
        ))
        assertFalse(prompt.contains(capabilities.toString()))
        assertFalse(prompt.contains("<workspace_capabilities>"))
        assertFalse(prompt.contains("<workspace_tool_examples>"))
        assertFalse(prompt.contains("<workspace_file_tool_examples>"))
        assertTrue(prompt.length < 2200)
        assertTrue(prompt.contains("workspace_capabilities"))
        assertTrue(prompt.contains("api(name)"))
        assertTrue(prompt.contains("workspace_python"))
        assertTrue(prompt.contains("limit=1000"))
        assertTrue(prompt.contains("reread the same offset"))
        assertTrue(prompt.contains("new outputPath"))
        assertTrue(prompt.contains("absolute under /workspace"))
        assertTrue(prompt.contains("Remove only this task's temporary files"))
        val search = capabilities.getValue("files").jsonObject.getValue("search").jsonObject
        assertTrue(search.getValue("excludedDirectories").jsonArray.isEmpty())
        assertTrue(prompt.contains("Prefer built-in"))
        assertTrue(capabilities.getValue("files").jsonObject.getValue("nativeOperations").jsonPrimitive.boolean)
        assertTrue(capabilities.getValue("python").jsonObject.getValue("scriptPath").jsonPrimitive.boolean)
        assertTrue(shell.getValue("packageInstallation").jsonPrimitive.boolean)
        val python = capabilities.getValue("python").jsonObject
        assertFalse(python.getValue("thirdPartyPackagesPreinstalled").jsonPrimitive.boolean)
        assertTrue(python.getValue("packagesSharedAcrossWorkspaces").jsonPrimitive.boolean)
        assertTrue(python.getValue("packagesPersistAcrossAppUpdates").jsonPrimitive.boolean)
        assertTrue(python.getValue("packageCommands").jsonArray.any { it.jsonPrimitive.content.startsWith("python3 -m pip install") })
        assertTrue(python.getValue("packagePolicy").jsonPrimitive.content.contains("shared across all workspaces"))
        assertTrue(prompt.contains("absent fields from zero"))
        assertFalse(prompt.contains("workspace_apt_plan"))
        assertFalse(prompt.contains("full development shell"))
    }

    @Test
    fun `native tools validate source and output paths before reading or writing`() {
        fun input(value: String) = kotlinx.serialization.json.Json.parseToJsonElement(value).jsonObject
        val paths = nativeToolPaths("workspace_csv", input("""{"path":"/workspace/数据.csv","outputPath":"/workspace/统计/结果.csv"}"""))
        assertEquals("数据.csv", paths.first.relative)
        assertEquals("统计/结果.csv", paths.second!!.relative)
        listOf(
            "workspace_csv" to """{"path":"/root/private.csv"}""",
            "workspace_csv" to """{"path":"/workspace/a.csv","outputPath":"/workspace/../a.csv"}""",
            "workspace_csv" to """{"path":"/workspace/a.csv","outputPath":"/workspace/a.csv"}""",
            "workspace_csv" to """{"path":"/workspace/a.csv","outputPath":"/workspace"}""",
            "workspace_text" to """{"path":"/workspace/a.txt","action":"replace"}""",
            "workspace_text" to """{"path":"/workspace/a.txt","action":"search","outputPath":"/workspace/b.txt"}""",
            "workspace_preview_json" to """{"path":"/workspace/a.txt"}""",
            "workspace_preview_csv" to """{"path":"/workspace/a.csv","outputPath":"/workspace/b.csv"}""",
            "workspace_json" to """{"path":"/workspace/a.json","format":"jsonl","outputPath":"/workspace/b.json"}""",
        ).forEach { (name, options) ->
            assertThrows(IllegalArgumentException::class.java) { nativeToolPaths(name, input(options)) }
        }
    }

    @Test
    fun `result never labels discarded or timed out output as complete`() {
        assertFalse(WorkspaceCommandResult(0, "preview", "", truncated = true)
            .toWorkspaceJson().getValue("outputComplete").jsonPrimitive.boolean)
        assertTrue(WorkspaceCommandResult(0, "preview", "", truncated = true,
            stdoutPath = "/workspace/.tmp/stdout", stderrPath = "/workspace/.tmp/stderr")
            .toWorkspaceJson().getValue("outputComplete").jsonPrimitive.boolean)
        assertFalse(WorkspaceCommandResult(-1, "", "", timedOut = true)
            .toWorkspaceJson().getValue("outputComplete").jsonPrimitive.boolean)
    }

    @Test
    fun `only stdout needs a saved copy when stderr is empty`() {
        assertFalse(WorkspaceCommandResult(0, "", "", truncated = true).toWorkspaceJson()
            .getValue("outputComplete").jsonPrimitive.boolean)
        assertTrue(WorkspaceCommandResult(0, "preview", "", truncated = true,
            stdoutPath = "/workspace/.tmp/stdout").toWorkspaceJson()
            .getValue("outputComplete").jsonPrimitive.boolean)
        assertFalse(WorkspaceCommandResult(0, "preview", "error", truncated = true,
            stdoutPath = "/workspace/.tmp/stdout").toWorkspaceJson()
            .getValue("outputComplete").jsonPrimitive.boolean)
    }

    @Test
    fun `python accepts exactly one source and quotes script paths`() {
        fun input(value: String) = kotlinx.serialization.json.Json.parseToJsonElement(value).jsonObject
        val inline = workspacePythonInvocation(input("""{"code":"print('中')"}"""))
        assertEquals("python3 -", inline.command)
        assertEquals("print('中')", inline.stdin!!.toString(Charsets.UTF_8))
        val script = workspacePythonInvocation(input("""{"path":"/workspace/数据/a'b c.py"}"""))
        assertEquals("python3 '/workspace/数据/a'\\''b c.py'", script.command)
        assertEquals(null, script.stdin)
        listOf("{}", """{"code":"pass","path":"/workspace/a.py"}""",
            """{"code":" "}""", """{"path":"/etc/script.py"}""",
            """{"path":"/workspace/../script.py"}""", """{"path":"/workspace/a.txt"}""").forEach {
            assertThrows(IllegalArgumentException::class.java) { workspacePythonInvocation(input(it)) }
        }
    }

    @Test
    fun `batch moves validate every path and reject duplicates before execution`() {
        fun input(value: String) = kotlinx.serialization.json.Json.parseToJsonElement(value).jsonObject
        val moves = workspaceFileMoves(input("""{"moves":[{"source":"/workspace/a.csv","target":"/workspace/原始数据/a.csv"}]}"""))
        assertEquals("a.csv", moves.single().first.relative)
        assertEquals("原始数据/a.csv", moves.single().second.relative)
        listOf("""{"moves":[]}""",
            """{"moves":[{"source":"/workspace/a","target":"/root/a"}]}""",
            """{"moves":[{"source":"/workspace","target":"/workspace/a"}]}""",
            """{"moves":[{"source":"/workspace/a","target":"/workspace/a"}]}""",
            """{"moves":[{"source":"/workspace/a","target":"/workspace/b"},{"source":"/workspace/a","target":"/workspace/c"}]}""").forEach {
            assertThrows(IllegalArgumentException::class.java) { workspaceFileMoves(input(it)) }
        }
    }

    @Test
    fun `batch move reports real successes and failures without overwriting files`() = runBlocking {
        val root = temporary.root
        java.io.File(root, "first.csv").writeText("first")
        java.io.File(root, "second.csv").writeText("second")
        java.io.File(root, "archive").mkdirs()
        java.io.File(root, "archive/second.csv").writeText("keep")
        java.io.File(root, "folder").mkdirs()
        java.io.File(root, "folder/nested.csv").writeText("nested")
        val params = kotlinx.serialization.json.Json.parseToJsonElement("""{"moves":[
            {"source":"/workspace/first.csv","target":"/workspace/archive/first.csv"},
            {"source":"/workspace/second.csv","target":"/workspace/archive/second.csv"},
            {"source":"/workspace/missing.csv","target":"/workspace/archive/missing.csv"},
            {"source":"/workspace/folder","target":"/workspace/archive/folder"}
        ]}""").jsonObject
        val result = executeWorkspaceFileMoves(params) { source, target ->
            me.rerere.workspace.WorkspaceFileSystem().move(root, source.relative, target.relative)
        }
        assertEquals(2, (result.getValue("movedFiles") as kotlinx.serialization.json.JsonArray).size)
        assertEquals(2, (result.getValue("failedMoves") as kotlinx.serialization.json.JsonArray).size)
        assertFalse(java.io.File(root, "first.csv").exists())
        assertEquals("first", java.io.File(root, "archive/first.csv").readText())
        assertEquals("second", java.io.File(root, "second.csv").readText())
        assertEquals("keep", java.io.File(root, "archive/second.csv").readText())
        assertEquals("nested", java.io.File(root, "archive/folder/nested.csv").readText())
    }

    @Test
    fun `batch move propagates cancellation`() {
        val params = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"moves":[{"source":"/workspace/a","target":"/workspace/b"}]}""").jsonObject
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking { executeWorkspaceFileMoves(params) { _, _ -> throw kotlinx.coroutines.CancellationException() } }
        }
    }

    @Test
    fun `change types remain structured in tool results`() {
        val result = WorkspaceCommandResult(0, "", "", createdFiles = listOf("/workspace/new.csv"),
            modifiedFiles = listOf("/workspace/edited.csv"), deletedFiles = listOf("/workspace/deleted.csv"),
            movedFiles = listOf(me.rerere.workspace.WorkspaceFileMove("/workspace/a.csv", "/workspace/archive/a.csv")))
            .toWorkspaceJson()
        assertEquals("/workspace/new.csv", result.getValue("createdFiles").let { it as kotlinx.serialization.json.JsonArray }.single().jsonPrimitive.content)
        val move = (result.getValue("movedFiles") as kotlinx.serialization.json.JsonArray).single().jsonObject
        assertEquals("/workspace/a.csv", move.getValue("source").jsonPrimitive.content)
        assertEquals("/workspace/archive/a.csv", move.getValue("target").jsonPrimitive.content)
    }

    @Test
    fun `workspace tools never require per-call approval`() {
        assertFalse(WORKSPACE_TOOL_REQUIRES_APPROVAL)
    }

    @Test
    fun `workspace paths are normalized under workspace root`() {
        assertEquals(
            AiWorkspacePath("/workspace/src/main.kt", "src/main.kt"),
            normalizeAiWorkspacePath("  \\workspace\\src\\.\\main.kt  "),
        )
        assertEquals(AiWorkspacePath("/workspace", ""), normalizeAiWorkspacePath("/workspace/"))
    }

    @Test
    fun `workspace paths outside root are rejected`() {
        listOf(
            "/etc/passwd",
            "/skills/example/SKILL.md",
            "/upload/private.txt",
            "/workspace-other/file.txt",
            "/workspace/../upload/private.txt",
        ).forEach { path ->
            assertThrows(IllegalArgumentException::class.java) {
                normalizeAiWorkspacePath(path)
            }
        }
    }

    @Test
    fun `Android internal paths are rejected with actionable logical path guidance`() {
        val path = "/data/data/me.rerere.rikkahub/files/workspaces/other/files/.tmp/scan.jpg"
        val error = assertThrows(IllegalArgumentException::class.java) { normalizeAiWorkspacePath(path) }
        assertTrue(error.message!!.contains("workspace_list_files"))
        assertTrue(error.message!!.contains("save it to /workspace"))
        assertTrue(error.message!!.contains("Do not retry"))
    }

    @Test
    fun `shell command length is bounded`() {
        assertEquals("echo ok", validateWorkspaceShellCommand("echo ok"))
        assertThrows(IllegalArgumentException::class.java) {
            validateWorkspaceShellCommand("x".repeat(MAX_WORKSPACE_SHELL_COMMAND_CHARS + 1))
        }
    }

    @Test
    fun `shell cwd accepts workspace relative and absolute paths`() {
        assertEquals("src/main", normalizeAiWorkspaceCwd("src/main"))
        assertEquals("src/main", normalizeAiWorkspaceCwd("/workspace/src/main"))
        assertEquals("", normalizeAiWorkspaceCwd("/workspace"))
    }

    @Test
    fun `shell cwd traversal and external absolute paths are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeAiWorkspaceCwd("../other-workspace")
        }
        assertThrows(IllegalArgumentException::class.java) {
            normalizeAiWorkspaceCwd("/root")
        }
    }
}
