package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.validateToolArguments
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.workspace.*
import me.rerere.rikkahub.data.ai.codemode.describeCodemodeTool
import me.rerere.rikkahub.data.ai.transformers.buildWorkspacePrompt
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceNativeToolsTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun input(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun manager() = WorkspaceManager(temporary.newFolder(),
        shellRunner = object : WorkspaceShellRunner {
            override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult = error("Shell/Python must not be invoked")
        }, portableRuntime = true).apply { ensureWorkspaceFiles("native") }

    private fun tools(manager: WorkspaceManager, gate: AssistantWorkspaceAccessGate = AssistantWorkspaceAccessGate({ "assistant" }, { "native" })) =
        createWorkspaceNativeTools("native", "assistant", "conversation", gate,
            executeSearch = { path, options -> executeNativeSearch(manager, "native", path, options) },
        ) { path, output, operation ->
            executeNativeFileOperation(manager, "native", path, output, operation)
        }
    private suspend fun List<Tool>.call(name: String, options: String): JsonObject {
        val tool = single { it.name == name }
        val arguments = input(options)
        assertNull("$name example does not match its schema", validateToolArguments(arguments, tool.parameters()))
        val response = tool.execute(arguments).single() as UIMessagePart.Text
        assertEquals("native", response.metadata?.get("workspace_id")?.jsonPrimitive?.content)
        return Json.parseToJsonElement(response.text).jsonObject
    }

    @Test fun `tools register native previews and processors with appropriate scheduling`() {
        val tools = tools(manager())
        assertEquals(setOf("workspace_search", "workspace_preview_csv", "workspace_preview_json", "workspace_csv", "workspace_json", "workspace_text"), tools.map { it.name }.toSet())
        tools.forEach { tool ->
            val schema = tool.parameters() as InputSchema.Obj
            assertTrue("path" in schema.properties)
            assertTrue("path" in schema.required.orEmpty())
            assertEquals(tool.name.startsWith("workspace_preview_") || tool.name == "workspace_search", tool.supportsParallelCalls)
            assertFalse(tool.needsApproval(input("{}")))
            assertTrue(tool.deferToCodemode)
        }
    }

    @Test fun `examples loaded with each tool definition execute against real files`() = runBlocking {
        val manager = manager()
        val csv = "设备,金额\nA,10\nA,20\nB,5\n"
        val json = "{\"id\":1,\"status\":\"ok\"}\n{\"id\":2,\"status\":\"failed\"}\n"
        val notes = "故障\n正常\n故障\n"
        File(manager.filesDir("native"), "data.csv").writeText(csv)
        File(manager.filesDir("native"), "data.jsonl").writeText(json)
        File(manager.filesDir("native"), "notes.txt").writeText(notes)
        val tools = tools(manager)
        val prompt = buildWorkspacePrompt(WorkspaceEntity(
            id = "native", name = "native", root = "native", createdAt = 0, updatedAt = 0, lastAccessAt = null,
        ))
        val embedded = tools.flatMap { tool ->
            describeCodemodeTool(tool).getValue("examples").jsonArray.map { it.jsonObject }
        }
        assertFalse(prompt.contains("<workspace_tool_examples>"))
        assertTrue(prompt.contains("inside codemode"))
        assertTrue(prompt.contains("api(name)"))
        assertEquals(workspaceNativeToolExamples.toSet(), embedded.toSet())
        assertEquals(tools.map { it.name }.toSet(), embedded.map { it.getValue("tool").jsonPrimitive.content }.toSet())
        val capabilities = workspaceCapabilities().getValue("files").jsonObject
        listOf("csvPreviewTool", "jsonPreviewTool", "csvTool", "jsonTool", "textTool", "searchTool").forEach { key ->
            assertTrue(tools.any { it.name == capabilities.getValue(key).jsonPrimitive.content })
        }
        embedded.forEach { example ->
            val name = example.getValue("tool").jsonPrimitive.content
            val result = tools.call(name, example.getValue("arguments").toString())
            assertEquals("native", result.getValue("execution").jsonPrimitive.content)
        }
        val summary = File(manager.filesDir("native"), "summary.csv").readText()
        assertEquals("设备,count,numericCount,missingCount,sum\r\nA,2,2,0,30\r\nB,1,1,0,5\r\n", summary)
        assertEquals("设备,金额\r\nA,10\r\nA,20\r\n", File(manager.filesDir("native"), "filtered.csv").readText())
        assertEquals("[{\"id\":1,\"status\":\"ok\"}]", File(manager.filesDir("native"), "selected.json").readText())
        assertEquals("故障\n正常\n", File(manager.filesDir("native"), "unique.txt").readText())
        assertEquals("已修复\n正常\n已修复\n", File(manager.filesDir("native"), "replaced.txt").readText())
        assertEquals(csv, File(manager.filesDir("native"), "data.csv").readText())
        assertEquals(json, File(manager.filesDir("native"), "data.jsonl").readText())
        assertEquals(notes, File(manager.filesDir("native"), "notes.txt").readText())
    }

    @Test fun `filter schema accepts scalars and null and rejects structured values`() {
        val tool = tools(manager()).single { it.name == "workspace_json" }
        listOf("null", "true", "1.5", "\"中文\"").forEach { value ->
            assertNull(validateToolArguments(input("""{"path":"/workspace/a.json","filters":[{"column":"x","value":$value}]}"""), tool.parameters()))
        }
        listOf("{}", "[]").forEach { value ->
            assertNotNull(validateToolArguments(input("""{"path":"/workspace/a.json","filters":[{"column":"x","value":$value}]}"""), tool.parameters()))
        }
    }

    @Test fun `CSV tools process actual files without Python and return every saved row`() = runBlocking {
        val manager = manager()
        val source = "设备,金额\r\n" + (1..30).joinToString("\r\n") { "A,$it" }
        File(manager.filesDir("native"), "原始.csv").writeText(source)
        val tools = tools(manager)
        val preview = tools.call("workspace_preview_csv", """{"path":"/workspace/原始.csv"}""")
        assertEquals(30, preview["rowCount"]!!.jsonPrimitive.int)
        assertEquals("native", preview["execution"]!!.jsonPrimitive.content)
        val result = tools.call("workspace_csv", """{"path":"/workspace/原始.csv","sortBy":"金额","numericSort":true,"descending":true,"outputPath":"/workspace/结果/排序.csv"}""")
        assertEquals(30, result["rowCount"]!!.jsonPrimitive.int)
        assertTrue(result["previewTruncated"]!!.jsonPrimitive.boolean)
        assertEquals(JsonArray(listOf(JsonPrimitive("/workspace/结果/排序.csv"))), result["generatedFiles"])
        val saved = manager.withTextReader("native", "结果/排序.csv") { reader ->
            val csv = NativeCsvReader(reader)
            generateSequence { csv.next() }.toList()
        }
        assertEquals(31, saved.size)
        assertEquals(listOf("A", "30"), saved[1])
        assertEquals(source, File(manager.filesDir("native"), "原始.csv").readText())
    }

    @Test fun `JSON and text tools save actual complete results and keep source files`() = runBlocking {
        val manager = manager()
        File(manager.filesDir("native"), "记录.jsonl").writeText("{\"id\":1,\"x\":null}\n{\"id\":2}\n")
        File(manager.filesDir("native"), "原文.txt").writeText("故障\r\n正常\r\n故障\r\n")
        val tools = tools(manager)
        val preview = tools.call("workspace_preview_json", """{"path":"/workspace/记录.jsonl"}""")
        assertEquals(2, preview["recordCount"]!!.jsonPrimitive.int)
        val json = tools.call("workspace_json", """{"path":"/workspace/记录.jsonl","filters":[{"column":"x","operator":"missing"}],"outputPath":"/workspace/结果.json"}""")
        assertEquals(1, json["recordCount"]!!.jsonPrimitive.int)
        assertEquals("[{\"id\":2}]", File(manager.filesDir("native"), "结果.json").readText())
        val search = tools.call("workspace_text", """{"path":"/workspace/原文.txt","action":"search","query":"故障"}""")
        assertEquals(2, search["occurrences"]!!.jsonPrimitive.int)
        assertFalse("generatedFiles" in search)
        val dedup = tools.call("workspace_text", """{"path":"/workspace/原文.txt","action":"deduplicate","outputPath":"/workspace/去重.txt"}""")
        assertEquals(1, dedup["removedLines"]!!.jsonPrimitive.int)
        assertEquals("故障\r\n正常\r\n", File(manager.filesDir("native"), "去重.txt").readText())
        tools.call("workspace_text", """{"path":"/workspace/原文.txt","action":"replace","query":"故障","replacement":"已修复","outputPath":"/workspace/替换.txt"}""")
        assertEquals("已修复\r\n正常\r\n已修复\r\n", File(manager.filesDir("native"), "替换.txt").readText())
        assertEquals("故障\r\n正常\r\n故障\r\n", File(manager.filesDir("native"), "原文.txt").readText())
    }

    @Test fun `existing output invalid data and invalid paths leave files intact`() = runBlocking {
        val manager = manager()
        File(manager.filesDir("native"), "source.csv").writeText("a\n1\n")
        val output = File(manager.filesDir("native"), "existing.csv").apply { writeText("keep") }
        val tools = tools(manager)
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            tools.call("workspace_csv", """{"path":"/workspace/source.csv","outputPath":"/workspace/existing.csv"}""")
        } }
        assertEquals("keep", output.readText())
        File(manager.filesDir("native"), "bad.csv").writeText("a,b\n1")
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            tools.call("workspace_csv", """{"path":"/workspace/bad.csv","outputPath":"/workspace/never.csv"}""")
        } }
        assertFalse(File(manager.filesDir("native"), "never.csv").exists())
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            tools.call("workspace_csv", """{"path":"/workspace/source.csv","outputPath":"/workspace/../outside.csv"}""")
        } }
        assertFalse(File(manager.workspaceDir("native"), "outside.csv").exists())
    }

    @Test fun `every native tool rejects revoked assistant and conversation ownership before accessing files`() {
        listOf(AssistantWorkspaceAccessGate({ "other" }, { "native" }), AssistantWorkspaceAccessGate({ "assistant" }, { "other" })).forEach { gate ->
            var executions = 0
            val tools = createWorkspaceNativeTools("native", "assistant", "conversation", gate,
                executeSearch = { _, _ -> executions++; error("Unexpected search") },
            ) { _, _, _ -> executions++; error("Unexpected execution") }
            tools.forEach { tool ->
                assertThrows(WorkspaceAccessRevokedException::class.java) { runBlocking { tool.execute(input("""{"path":"/workspace/a.csv"}""")) } }
            }
            assertEquals(0, executions)
        }
    }

    @Test fun `search validates absolute scope modes and exclusion names before file access`() = runBlocking {
        val manager = manager()
        val tools = tools(manager)
        val search = tools.single { it.name == "workspace_search" }
        listOf(
            """{"path":"/root","query":"hit"}""",
            """{"path":"/workspace/../outside","query":"hit"}""",
            """{"path":"/workspace","query":"hit","regex":"true"}""",
            """{"path":"/workspace","query":"hit","excludeDirs":["nested/backup"]}""",
            """{"path":"/workspace","query":"hit","limit":0}""",
        ).forEach { arguments ->
            assertThrows(IllegalArgumentException::class.java) { runBlocking { search.execute(input(arguments)) } }
        }
        File(manager.filesDir("native"), ".tmp").mkdirs()
        File(manager.filesDir("native"), ".tmp/notes.md").writeText("hit")
        val all = tools.call("workspace_search", """{"path":"/workspace","query":"hit","excludeDirs":[],"extensions":[]}""")
        assertEquals(1, all.getValue("returnedMatches").jsonPrimitive.int)
        val filtered = tools.call("workspace_search", """{"path":"/workspace","query":"hit","excludeDirs":[".tmp"]}""")
        assertEquals(0, filtered.getValue("returnedMatches").jsonPrimitive.int)
        assertEquals(1, filtered.getValue("skippedDirectoriesCount").jsonPrimitive.int)
    }

    @Test fun `cancellation after processing prevents saving an output file`() {
        val manager = manager()
        File(manager.filesDir("native"), "source.txt").writeText("keep")
        try {
            assertThrows(InterruptedException::class.java) {
                executeNativeFileOperation(manager, "native", "source.txt", "never.txt") {
                    Thread.currentThread().interrupt()
                    NativeFileResult(input("{}"), "result")
                }
            }
        } finally { Thread.interrupted() }
        assertFalse(File(manager.filesDir("native"), "never.txt").exists())
        assertEquals("keep", File(manager.filesDir("native"), "source.txt").readText())
    }
}
