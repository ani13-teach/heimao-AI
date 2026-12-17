package me.rerere.rikkahub.data.ai.tools

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.validateToolArguments
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.validationFailure
import me.rerere.rikkahub.data.ai.invokeToolRaw
import me.rerere.rikkahub.data.ai.validateToolCallForExecution
import me.rerere.rikkahub.data.ai.codemode.describeCodemodeTool
import me.rerere.rikkahub.data.ai.transformers.buildWorkspacePrompt
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceToolArgumentsTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun input(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun normalized(name: String, value: String) = normalizeWorkspaceToolArguments(name, input(value)).jsonObject
    private fun schema(name: String): InputSchema.Obj = when (name) {
        "workspace_read_file" -> workspaceReadFileParameters()
        "workspace_write_file" -> workspaceWriteFileParameters()
        "workspace_edit_file" -> workspaceEditFileParameters()
        "workspace_list_files" -> InputSchema.Obj(workspaceListFileParameters())
        else -> error("Unexpected tool")
    }

    @Test fun `known write and edit aliases pass the real schemas without changing payloads`() {
        val text = "中文\n\"text\": content\\oldText\n"
        val original = buildJsonObject { put("path", "/workspace/a.txt"); put("content", text); put("overwrite", false) }
        val write = normalizeWorkspaceToolArguments("workspace_write_file", original).jsonObject
        assertNull(validateToolArguments(write, workspaceWriteFileParameters()))
        assertEquals(text, write.getValue("text").jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), write["overwrite"])
        assertTrue("content" in original)
        assertFalse("content" in write)
        assertEquals(write, normalizeWorkspaceToolArguments("workspace_write_file", write))
        val edit = normalized("workspace_edit_file", """{"path":"/workspace/a.txt","oldText":"old","newText":"","replaceAll":true}""")
        assertNull(validateToolArguments(edit, workspaceEditFileParameters()))
        assertEquals("", edit.getValue("new_text").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), edit["replace_all"])
        val unrelated = input("""{"content":"a","oldText":"b","limit":25000,"nested":{"content":"c"}}""")
        assertSame(unrelated, normalizeWorkspaceToolArguments("mcp_custom_tool", unrelated))
        assertSame(JsonNull, normalizeWorkspaceToolArguments("workspace_write_file", JsonNull))
    }

    @Test fun `conflicting aliases fail before writes and equal aliases are accepted`() = runBlocking {
        val cases = listOf(
            "workspace_write_file" to """{"path":"/workspace/a.txt","text":"secret-a","content":"secret-b"}""",
            "workspace_edit_file" to """{"path":"/workspace/a.txt","old_text":"secret-a","oldText":"secret-b","new_text":"new"}""",
            "workspace_edit_file" to """{"path":"/workspace/a.txt","old_text":"old","new_text":"secret-a","newText":"secret-b"}""",
            "workspace_edit_file" to """{"path":"/workspace/a.txt","old_text":"old","new_text":"new","replace_all":false,"replaceAll":true}""",
        )
        var effects = 0
        for ((name, args) in cases) {
            val tool = Tool(name, "", parameters = { schema(name) }, execute = { effects++; emptyList() })
            val call = UIMessagePart.Tool("call", name, args)
            val checked = validateToolCallForExecution(call, listOf(tool))
            assertNotNull(checked.validationFailure)
            assertEquals(args, checked.input)
            assertFalse(checked.validationFailure!!.contains("secret-"))
            assertTrue(runCatching { invokeToolRaw(tool, input(args), "call") }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(0, effects)
        assertEquals(input("""{"path":"/workspace/a.txt","text":"same"}"""),
            normalized("workspace_write_file", """{"path":"/workspace/a.txt","text":"same","content":"same"}"""))
    }

    @Test fun `invalid types missing fields and negative limits stay rejected`() {
        val invalid = listOf(
            "workspace_write_file" to """{"path":"/workspace/a.txt","content":null}""",
            "workspace_write_file" to """{"path":"/workspace/a.txt","content":123}""",
            "workspace_write_file" to """{"path":"/workspace/a.txt"}""",
            "workspace_edit_file" to """{"path":"/workspace/a.txt","oldText":"old"}""",
        ) + listOf("workspace_read_file", "workspace_list_files").flatMap { name ->
            listOf("0", "-1", "1.5", "\"25000\"", "true", "null").map { value ->
                name to """{"path":"/workspace/a.txt","limit":$value}"""
            } + listOf(name to """{"path":"/workspace/a.txt","offset":-1}""")
        }
        for ((name, args) in invalid) {
            assertNotNull("$name: $args", validateToolArguments(normalized(name, args), schema(name)))
        }
        for (value in listOf("150", "25000", "999999999999999999999999999", "1e5")) {
            for ((name, maximum) in listOf("workspace_read_file" to 12000, "workspace_list_files" to 100)) {
                val args = normalized(name, """{"path":"/workspace/a.txt","limit":$value}""")
                assertEquals(minOf(value.toBigDecimal(), maximum.toBigDecimal()).toInt(), args.getValue("limit").jsonPrimitive.int)
                assertNull(validateToolArguments(args, schema(name)))
            }
        }
    }

    @Test fun `oversized pages still allow complete file and directory traversal`() = runBlocking {
        val manager = manager()
        val root = manager.filesDir("args")
        val source = "中abc\n".repeat(6000)
        File(root, "source.txt").writeText(source)
        repeat(104) { File(root, "file-$it.txt").writeText("$it") }
        val tools = fileTools(manager)
        val read = tools.single { it.name == "workspace_read_file" }
        val result = StringBuilder()
        var offset = 0L
        do {
            val args = buildJsonObject { put("path", "/workspace/source.txt"); put("offset", offset); put("limit", 25000) }
            val original = UIMessagePart.Tool("read", read.name, args.toString())
            assertSame(original, validateToolCallForExecution(original, tools))
            val page = Json.parseToJsonElement((invokeToolRaw(read, args, "read").single() as UIMessagePart.Text).text).jsonObject
            assertTrue(page.getValue("text").jsonPrimitive.content.length <= 12000)
            assertEquals(offset, page.getValue("offset").jsonPrimitive.long)
            result.append(page.getValue("text").jsonPrimitive.content)
            offset = page.getValue("nextOffset").jsonPrimitive.long
        } while (page.getValue("hasMore").jsonPrimitive.boolean)
        assertEquals(source, result.toString())
        val list = tools.single { it.name == "workspace_list_files" }
        val names = mutableListOf<String>()
        var entryOffset = 0
        do {
            val args = buildJsonObject { put("path", "/workspace"); put("offset", entryOffset); put("limit", 150) }
            val page = Json.parseToJsonElement((invokeToolRaw(list, args, "list").single() as UIMessagePart.Text).text).jsonObject
            val entries = page.getValue("entries").jsonArray.map { it.jsonPrimitive.content }
            assertTrue(entries.size <= 100)
            names += entries
            entryOffset = page.getValue("nextOffset").jsonPrimitive.int
        } while (page.getValue("hasMore").jsonPrimitive.boolean)
        assertEquals(root.listFiles()!!.map { it.name }.toSet(), names.toSet())
        assertEquals(names.size, names.toSet().size)
    }

    @Test fun `file examples load on demand and perform operations with actual schemas`() = runBlocking {
        val manager = manager()
        val tools = fileTools(manager)
        val prompt = buildWorkspacePrompt(WorkspaceEntity(
            id = "args", name = "args", root = "args", createdAt = 0, updatedAt = 0, lastAccessAt = null,
        ))
        val examples = tools.flatMap { tool ->
            describeCodemodeTool(tool).getValue("examples").jsonArray.map { it.jsonObject }
        }
        assertFalse(prompt.contains("<workspace_file_tool_examples>"))
        assertEquals(workspaceFileToolExamples, examples)
        for (example in examples) {
            val name = example.getValue("tool").jsonPrimitive.content
            val arguments = example.getValue("arguments")
            assertNull(validateToolArguments(arguments, schema(name)))
            invokeToolRaw(tools.single { it.name == name }, arguments, "example")
        }
        assertEquals("更新内容", File(manager.filesDir("args"), "notes.txt").readText())
        val write = tools.single { it.name == "workspace_write_file" }
        val original = UIMessagePart.Tool("write", write.name, """{"path":"/workspace/alias.txt","content":"保留\n原文"}""")
        assertSame(original, validateToolCallForExecution(original, tools))
        invokeToolRaw(write, input(original.input), "write")
        invokeToolRaw(tools.single { it.name == "workspace_edit_file" }, input("""{"path":"/workspace/alias.txt","oldText":"原文","newText":"新文"}"""), "edit")
        assertEquals("保留\n新文", File(manager.filesDir("args"), "alias.txt").readText())
    }

    private fun manager() = WorkspaceManager(temporary.newFolder(), shellRunner = object : WorkspaceShellRunner {
        override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult = error("Shell must not run")
    }, portableRuntime = true).apply { ensureWorkspaceFiles("args") }

    private fun fileTools(manager: WorkspaceManager) = listOf("workspace_write_file", "workspace_read_file", "workspace_edit_file", "workspace_list_files").map { name ->
        Tool(name, "", parameters = { schema(name) }, execute = { input ->
            val args = input.jsonObject
            val path = normalizeAiWorkspacePath(args.getValue("path").jsonPrimitive.content).relative
            val result = when (name) {
                "workspace_write_file" -> {
                    manager.writeText("args", path, args.getValue("text").jsonPrimitive.content, overwrite = true)
                    buildJsonObject { put("saved", true) }
                }
                "workspace_edit_file" -> {
                    val original = File(manager.filesDir("args"), path).readText()
                    val replaced = replaceText(original, args.getValue("old_text").jsonPrimitive.content,
                        args.getValue("new_text").jsonPrimitive.content, args["replace_all"]?.jsonPrimitive?.boolean ?: false)
                    manager.writeText("args", path, replaced.updated, overwrite = true)
                    buildJsonObject { put("replacements", replaced.replacements) }
                }
                "workspace_read_file" -> {
                    val page = manager.readTextPage("args", path, args["offset"]?.jsonPrimitive?.long ?: 0, args.getValue("limit").jsonPrimitive.int)
                    buildJsonObject { put("text", page.text); put("offset", page.offset); put("nextOffset", page.nextOffset); put("hasMore", page.hasMore) }
                }
                else -> {
                    val offset = args["offset"]?.jsonPrimitive?.int ?: 0
                    val page = manager.listFilePage("args", path, offset, args.getValue("limit").jsonPrimitive.int)
                    buildJsonObject { put("entries", JsonArray(page.entries.map { JsonPrimitive(it.name) })); put("nextOffset", offset + page.entries.size); put("hasMore", offset + page.entries.size < page.totalEntries) }
                }
            }
            listOf(UIMessagePart.Text(result.toString()))
        })
    }
}
