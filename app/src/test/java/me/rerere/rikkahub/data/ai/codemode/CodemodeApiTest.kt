package me.rerere.rikkahub.data.ai.codemode

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import org.junit.Assert.*
import org.junit.Test

class CodemodeApiTest {
    private fun tool(name: String, description: String = "Read device records") = Tool(
        name, description, parameters = {
            InputSchema.Obj(buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string"); put("minLength", 1); put("pattern", "^/workspace/")
                })
            }, listOf("path"))
        }, execute = { error("Discovery must not execute tools") },
    )
    private fun lookup(json: String, tools: List<Tool>) = lookupCodemodeApi(Json.parseToJsonElement(json), tools)
    private fun JsonArray.names() = map { it.jsonObject.getValue("name").jsonPrimitive.content }

    @Test fun `exact and normalized names return full constraints and examples`() {
        val definition = tool("workspace_read_file")
        val result = lookup("""["workspace_read_file"]""", listOf(definition)).single().jsonObject
        assertEquals(describeCodemodeTool(definition), result)
        assertEquals(JsonArray(listOf(JsonPrimitive("path"))), result.getValue("inputSchema").jsonObject["required"])
        assertTrue(result.containsKey("examples"))
        assertEquals("^/workspace/", result.getValue("inputSchema").jsonObject.getValue("properties")
            .jsonObject.getValue("path").jsonObject.getValue("pattern").jsonPrimitive.content)
        val punctuated = tool("device-records")
        assertEquals(listOf("device-records"), lookup("""["device_records"]""", listOf(punctuated)).names())
    }

    @Test fun `batch lookup preserves request order and removes duplicates`() {
        val tools = listOf(tool("alpha"), tool("beta"))
        assertEquals(listOf("beta", "alpha"), lookup("""["beta","alpha","beta"]""", tools).names())
    }

    @Test fun `keyword search returns definitions without a second query`() {
        val tools = listOf(tool("device_list"), tool("other", "List devices"), tool("unrelated", "Write text"))
        for (request in listOf("""["device"]""", """[{"query":"device"}]""")) {
            val result = lookup(request, tools)
            assertEquals(listOf("device_list", "other"), result.names())
            assertTrue(result.all { it.jsonObject.containsKey("inputSchema") })
        }
        assertTrue(lookup("""[{"query":"unmatched"}]""", tools).isEmpty())
        assertEquals(listOf("device_list"), lookup("""[{"query":"device","limit":1}]""", tools).names())
    }

    @Test fun `namespace filters built-in and mcp names`() {
        val tools = listOf(tool("workspace_read"), tool("other_read"), tool("mcp__factory__read"))
        assertEquals(listOf("workspace_read"), lookup("""[{"query":"read","namespace":"workspace"}]""", tools).names())
        assertEquals(listOf("mcp__factory__read"), lookup("""[{"namespace":"mcp__factory"}]""", tools).names())
        assertTrue(lookup("""[{"query":"read","namespace":"missing"}]""", tools).isEmpty())
    }

    @Test fun `no arguments list stable summaries without schemas`() {
        val result = lookup("""[]""", listOf(tool("beta"), tool("alpha")))
        assertEquals(listOf("alpha", "beta"), result.names())
        assertTrue(result.all { it.jsonObject.keys == setOf("name", "description") })
    }

    @Test fun `special and disabled tools never appear in any lookup`() {
        val tools = listOf(tool("enabled"), tool("ask_user"), tool("codemode"), tool("use_skill"),
            tool("memory_tool"), tool("generate_image"), tool("eval_javascript"))
        assertEquals(listOf("enabled"), lookup("""[]""", tools).names())
        assertEquals(listOf("enabled"), lookup("""[{"query":"records"}]""", tools).names())
        for (name in listOf("ask_user", "codemode", "use_skill", "memory_tool", "generate_image", "eval_javascript", "disabled")) {
            assertTrue(lookup(JsonArray(listOf(JsonPrimitive(name))).toString(), tools).isEmpty())
        }
    }

    @Test fun `invalid requests reject with no execution`() {
        val requests = listOf("{}", """[null]""", """[true]""", """[12]""", """[[]]""", """[" "]""", """[{}]""",
            """[{"query":" "}]""", """[{"query":1}]""", """[{"namespace":false}]""",
            """[{"query":"read","limit":0}]""", """[{"query":"read","limit":21}]""",
            """[{"query":"read","limit":1.5}]""", """[{"query":"read","limit":"2"}]""",
            """[{"query":"read","extra":true}]""")
        for (request in requests) assertTrue(request, runCatching { lookup(request, listOf(tool("read"))) }.isFailure)
        assertTrue(runCatching { lookupCodemodeApi(JsonArray(List(21) { JsonPrimitive("read") }), listOf(tool("read"))) }.isFailure)
    }

    @Test fun `ranking is stable when registration order changes`() {
        val tools = listOf(tool("z_read"), tool("a_read"))
        assertEquals(lookup("""["read"]""", tools), lookup("""["read"]""", tools.reversed()))
    }
}
