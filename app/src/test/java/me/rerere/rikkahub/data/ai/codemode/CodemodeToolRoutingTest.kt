package me.rerere.rikkahub.data.ai.codemode

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.CodemodeStatus
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class CodemodeToolRoutingTest {
    private fun tool(name: String, deferred: Boolean = false) = Tool(
        name, "Description of $name", deferToCodemode = deferred,
        execute = { listOf(UIMessagePart.Text("{}")) },
    )

    private fun promptEntries(prompt: String): List<JsonObject> = prompt.lineSequence()
        .filter { it.startsWith("{") }
        .map { Json.parseToJsonElement(it).jsonObject }
        .toList()

    private fun sizedTool(name: String, size: Int): Tool {
        fun definition(note: String) = tool(name, true).copy(parameters = {
            InputSchema.Obj(buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", note)
                })
            }, listOf("query"))
        })
        val empty = describeCodemodeTool(definition(""), includeExamples = false).toString()
        return definition("x".repeat(size - empty.length)).also {
            assertEquals(size, describeCodemodeTool(it, includeExamples = false).toString().length)
        }
    }

    @Test fun `only explicitly deferred tools lose their ordinary schemas`() {
        val search = tool("mcp__web__search", true)
        val csv = tool("workspace_csv", true)
        val approval = tool("protected").copy(needsApproval = { error("Routing must not probe arguments") })
        val directNames = listOf("generate_image", "edit_image", "list_chat_images", "memory_tool", "memory_read", "use_skill", "ask_user", "eval_javascript")
        val direct = directNames.map { tool(it, true) }
        val built = listOf(search, csv, approval, tool("unknown")) + direct
        val all = built + createCodemodeTool(built)
        assertEquals(setOf("protected", "unknown", "codemode") + directNames, modelVisibleTools(all).map { it.name }.toSet())
        assertTrue(search in callableCodemodeTools(all))
        assertTrue(csv in callableCodemodeTools(all))
        assertTrue(callableCodemodeTools(all).none { it.name in directNames })
        assertEquals(built, modelVisibleTools(built))
        assertEquals(all.size, built.size + 1)
    }

    @Test fun `catalog keeps only enabled tools and concise purposes in stable order`() {
        val deferred = listOf("workspace_csv", "mcp__web__search").map { name -> tool(name, true).copy(
            description = "Purpose of $name. " + "Details omitted from the catalog. ".repeat(100),
            parameters = { error("Deferred schemas must not be read while building the catalog") },
        ) }
        val all = deferred + tool("protected").copy(parameters = { error("Ordinary schemas have their own entries") }) + tool("use_skill", true)
        val prompt = codemodeRoutingPrompt(all)
        assertEquals(prompt, codemodeRoutingPrompt(all.reversed()))
        val entries = promptEntries(prompt)
        assertEquals(deferred.sortedBy { it.name }.map { it.name }, entries.map { it.getValue("name").jsonPrimitive.content })
        entries.forEach {
            assertEquals(JsonPrimitive(true), it["inputSchemaDeferred"])
            assertFalse(it.containsKey("inputSchema"))
            assertTrue(it.getValue("description").jsonPrimitive.content.length <= 160)
        }
        assertFalse(prompt.contains("Details omitted"))
        assertFalse(prompt.contains("protected"))
        assertFalse(prompt.contains("use_skill"))
        assertEquals("", codemodeRoutingPrompt(listOf(tool("ordinary"))))
    }

    @Test fun `only named small file tools inline definitions and large ones require lookup`() {
        for (name in listOf("workspace_capabilities", "workspace_list_files", "workspace_read_file")) {
            for (size in listOf(2999, 3000, 3001)) {
                val definition = sizedTool(name, size)
                val entry = promptEntries(codemodeRoutingPrompt(listOf(definition))).single()
                if (size <= CODEMODE_INLINE_DEFINITION_CHARS) {
                    assertEquals(describeCodemodeTool(definition, includeExamples = false), entry)
                    assertFalse(entry.containsKey("inputSchemaDeferred"))
                } else {
                    assertEquals(JsonPrimitive(true), entry["inputSchemaDeferred"])
                    assertFalse(entry.containsKey("inputSchema"))
                }
                assertFalse(entry.containsKey("examples"))
            }
        }
    }

    @Test fun `search names schema keywords and small definitions never bypass deferred lookup`() {
        val names = listOf("search_web", "workspace_search", "mcp__web__tavily_search", "mcp__web__SearchRecords", "records_by_query", "workspace_csv")
        for (name in names) {
            val definition = tool(name, true).copy(parameters = {
                InputSchema.Obj(buildJsonObject {
                    put("SearchQuery", buildJsonObject { put("type", "string"); put("description", "schema search details") })
                }, listOf("SearchQuery"))
            })
            val entry = promptEntries(codemodeRoutingPrompt(listOf(definition))).single()
            assertEquals(JsonPrimitive(true), entry["inputSchemaDeferred"])
            assertFalse(entry.containsKey("inputSchema"))
            assertFalse(entry.toString().contains("schema search details"))
        }
    }

    @Test fun `definition lookup preserves nested requirements enums defaults and examples`() {
        val definition = tool("workspace_csv", true).copy(parameters = {
            InputSchema.Obj(buildJsonObject {
                put("filter", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("mode", buildJsonObject {
                            put("type", "string")
                            put("enum", JsonArray(listOf(JsonPrimitive("all"), JsonPrimitive("selected"))))
                            put("default", "all")
                            put("description", "完整字段说明")
                        })
                    })
                    put("required", JsonArray(listOf(JsonPrimitive("mode"))))
                    put("additionalProperties", false)
                })
            }, listOf("filter"))
        })
        val entry = describeCodemodeTool(definition)
        val schema = definition.parameters() as InputSchema.Obj
        assertEquals(schema.properties, entry.getValue("inputSchema").jsonObject["properties"])
        assertEquals(JsonArray(listOf(JsonPrimitive("filter"))), entry.getValue("inputSchema").jsonObject["required"])
        assertTrue(entry.getValue("examples").jsonArray.isNotEmpty())
        assertTrue(entry.getValue("examples").jsonArray.all { it.jsonObject.getValue("tool").jsonPrimitive.content == definition.name })
        assertFalse(codemodeRoutingPrompt(listOf(definition)).contains("完整字段说明"))
    }

    @Test fun `loading definitions leaves system prompt and ordinary tool entries unchanged`() {
        val deferred = listOf(tool("workspace_csv", true), tool("workspace_read_file", true))
        val codemode = createCodemodeTool(deferred)
        val all = deferred + tool("memory_tool") + codemode
        val model = me.rerere.ai.provider.Model()
        val history = listOf(me.rerere.ai.ui.UIMessage.user("统计文件"))
        val before = codemode.systemPrompt(model, history)
        val visibleBefore = modelVisibleTools(all)
        val lookup = describeCodemodeTool(deferred.first())
        val after = codemode.systemPrompt(model, history + me.rerere.ai.ui.UIMessage.user(lookup.toString()))
        assertEquals(before, after)
        assertEquals(visibleBefore, modelVisibleTools(all))
        assertFalse(before.contains("/workspace/summary.csv"))
        assertTrue(lookup.toString().contains("/workspace/summary.csv"))
    }

    @Test fun `unavailable capabilities are absent from the catalog and generic instructions`() {
        val enabled = listOf(tool("workspace_records", true))
        val prompt = codemodeRoutingPrompt(enabled)
        assertEquals(listOf("workspace_records"), promptEntries(prompt).map { it.getValue("name").jsonPrimitive.content })
        for (text in listOf(prompt, createCodemodeTool(enabled).description)) {
            assertFalse(text.contains("search_web"))
            assertFalse(text.contains("scrape_web"))
            assertFalse(text.contains("Search, file and data tools may be available"))
        }
        assertTrue(prompt.contains("names from earlier messages do not enable tools"))
        assertTrue(prompt.contains("inputSchemaDeferred require a definition lookup before use"))
    }

    @Test fun `tool description owns lookup guidance without repeating it in the catalog`() {
        val deferred = listOf(tool("workspace_csv", true))
        assertFalse(codemodeRoutingPrompt(deferred).contains("full input schema is already present"))
        for (prompt in listOf(createCodemodeTool(deferred).description)) {
            assertTrue(prompt.contains("full input schema is already present in the current conversation"))
            assertTrue(prompt.contains("call await tools[exactName](args) directly; do not look it up again"))
            assertTrue(prompt.contains("tool name is known but its input schema is missing"))
            assertTrue(prompt.contains("use text(await api(name)) directly"))
            assertTrue(prompt.contains("fetch all of them in one codemode call"))
            assertTrue(prompt.contains("text(await api(...names))"))
            assertTrue(prompt.contains("api() is the only tool discovery and parameter lookup entry"))
            assertTrue(prompt.contains("api({query:"))
            for (legacy in listOf("searchTools", "describeTool", "describeNamespace", "ALL_TOOLS")) assertFalse(prompt.contains(legacy))
            assertFalse(prompt.contains("First use"))
        }
    }

    @Test fun `large non-search tools retain full schemas and execute after discovery`() = runBlocking {
        val schema = InputSchema.Obj(buildJsonObject {
            put("query", buildJsonObject { put("type", "string"); put("description", "LONG_SCHEMA_SENTINEL".repeat(200)) })
            put("include_favicon", buildJsonObject { put("type", "boolean") })
        }, listOf("query"))
        var executed = false
        val hidden = tool("mcp__web__lookup", true).copy(parameters = { schema }, execute = { args ->
            assertEquals("设备", args.jsonObject.getValue("query").jsonPrimitive.content)
            assertEquals(JsonPrimitive(true), args.jsonObject["include_favicon"])
            executed = true
            listOf(UIMessagePart.Text("{\"count\":3}"))
        })
        val all = listOf(hidden, createCodemodeTool(listOf(hidden)))
        assertEquals(listOf("codemode"), modelVisibleTools(all).map { it.name })
        val initialPrompt = codemodeRoutingPrompt(all)
        assertFalse(initialPrompt.contains("LONG_SCHEMA_SENTINEL"))
        assertEquals(JsonPrimitive(true), promptEntries(initialPrompt).single()["inputSchemaDeferred"])
        fun event(kind: String, id: Int, name: String, args: String) = buildJsonObject {
            put("kind", kind); put("a", id); put("b", name); put("c", args)
        }
        fun packet(event: JsonObject) = buildJsonObject {
            put("pending", false); put("events", JsonArray(listOf(event)))
        }.toString()
        val vm = object : CodemodeVm {
            override suspend fun start(tools: String, code: String): String {
                assertEquals(hidden.name, Json.parseToJsonElement(tools).jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
                return packet(event("global", 1, "api", "[{\"query\":\"lookup\"}]"))
            }
            override suspend fun deliver(id: Int, ok: Boolean, payload: String): String {
                assertTrue(payload, ok)
                return when (id) {
                    1 -> {
                        assertEquals(hidden.name, Json.parseToJsonElement(payload).jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
                        val input = Json.parseToJsonElement(payload).jsonArray.single().jsonObject.getValue("inputSchema").jsonObject
                        assertEquals(schema.properties, input["properties"])
                        packet(event("call", 2, hidden.name, "{\"query\":\"设备\",\"include_favicon\":true}"))
                    }
                    else -> packet(buildJsonObject {
                        assertEquals(JsonPrimitive(3), Json.parseToJsonElement(payload).jsonObject["count"])
                        put("kind", "done"); put("a", true); put("b", payload)
                    })
                }
            }
            override suspend fun pump(): String = error("No pending jobs")
            override fun interrupt() = Unit
            override suspend fun close() = Unit
        }
        val result = CodemodeRunner({ vm }, { definition, args, _ -> definition.execute(args) }, {})
            .run("return await tools.mcp__web__lookup({query:'设备',include_favicon:true})", all, "parent")
        assertTrue(executed)
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
        assertEquals("{\"count\":3}", (result.output.single() as UIMessagePart.Text).text)
    }
}
