package me.rerere.rikkahub.data.ai.codemode

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CodemodeMcpResultTest {
    @Test fun `structured-only results reach the script as JSON`() {
        val data = buildJsonObject { put("count", 123) }
        val parts = codemodeMcpText(CallToolResult(emptyList(), structuredContent = data), "lookup")!!
        assertEquals(data, codemodeValue(parts))
    }
    @Test fun `ordinary content falls through to existing MCP conversion`() {
        assertNull(codemodeMcpText(CallToolResult(listOf(TextContent("plain text"))), "lookup"))
    }
    @Test fun `both text and structured failures reject instead of being returned as data`() {
        listOf(
            CallToolResult(listOf(TextContent("access denied")), isError = true),
            CallToolResult(emptyList(), structuredContent = buildJsonObject { put("error", "quota exceeded") }, isError = true),
        ).forEach {
            val failure = runCatching { codemodeMcpText(it, "lookup") }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(failure!!.message!!.startsWith("MCP tool failed:"))
        }
    }

    @Test fun `Tavily MCP formatted search results reach the script as an array`() {
        val raw = """
            Answer: Example answer.
            Detailed Results:

            Title: First source
            ID: cite01
            URL: https://example.test/first
            Content: First line.
            Second line.
            Raw Content: Full page.
            Favicon: https://example.test/favicon.ico

            Title: Second source
            URL: https://example.test/second
            Content: Second excerpt.

            Images:
            [1] URL: https://example.test/image.png
               Description: An example image.
            [2] URL: https://example.test/other.png
        """.trimIndent().replace("\n", "\r\n")
        val result = tavilyValue(CallToolResult(listOf(TextContent(raw))))
        assertEquals("Example answer.", result.getValue("answer").jsonPrimitive.content)
        val items = result.getValue("results").jsonArray
        assertEquals(2, items.size)
        assertEquals(Json.parseToJsonElement("""{
            "title":"First source", "id":"cite01", "url":"https://example.test/first",
            "content":"First line.\nSecond line.", "raw_content":"Full page.", "favicon":"https://example.test/favicon.ico"
        }"""), items[0])
        assertEquals(Json.parseToJsonElement("""{
            "title":"Second source", "url":"https://example.test/second", "content":"Second excerpt."
        }"""), items[1])
        assertEquals(Json.parseToJsonElement("""[
            {"url":"https://example.test/image.png", "description":"An example image."},
            {"url":"https://example.test/other.png"}
        ]"""), result.getValue("images"))
    }

    @Test fun `Tavily structured and JSON text results retain provider fields`() {
        val data = Json.parseToJsonElement("""{
            "query":"example", "results":[{"url":"https://example.test","score":0.7}], "request_id":"abc"
        }""").jsonObject
        assertEquals(data, tavilyValue(CallToolResult(listOf(TextContent("duplicate")), structuredContent = data)))
        assertEquals(data, tavilyValue(CallToolResult(listOf(TextContent(data.toString())))))
    }

    @Test fun `Tavily zero matches are distinct from unsupported payloads and MCP failures`() {
        listOf("Detailed Results:", """{"results":[]}""").forEach { raw ->
            assertTrue(tavilyValue(CallToolResult(listOf(TextContent(raw)))).getValue("results").jsonArray.isEmpty())
        }
        listOf("dropped fields", """{"results":null}""", "Detailed Results:\nTitle without URL").forEach { raw ->
            val error = assertThrows(IllegalStateException::class.java) { tavilyValue(CallToolResult(listOf(TextContent(raw)))) }
            assertTrue(error.message!!.contains("unsupported result format"))
        }
        val error = assertThrows(IllegalStateException::class.java) {
            tavilyValue(CallToolResult(listOf(TextContent("quota exceeded")), isError = true))
        }
        assertEquals("MCP tool failed: quota exceeded", error.message)
    }

    private fun tavilyValue(result: CallToolResult): JsonObject =
        codemodeValue(requireNotNull(codemodeMcpText(result, "tavily_search"))).jsonObject
}
