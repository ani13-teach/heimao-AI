package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class WebSearchContentTest {
    private val body = "中文🔔\r\n".repeat(4_000) + "\n\nFinal condition: export is unavailable."

    private fun item(field: String = "content") = buildJsonObject {
        put("title", "Plans")
        put("url", "https://example.test/plans")
        put(field, body)
        put("id", "cite01")
        put("index", 1)
        put("score", 0.99)
        put("published_date", "2026-01-01")
    }

    private fun response(key: String = "results", field: String = "content") = buildJsonObject {
        put(key, JsonArray(listOf(item(field))))
        put("answer", "Generated answer")
        put("images", buildJsonArray { add("https://example.test/image.png") })
        put("request_id", "request")
    }

    private fun message(name: String, payload: String) = UIMessage.assistant("").copy(
        createdAt = kotlinx.datetime.LocalDateTime(2026, 1, 1, 0, 0), parts = listOf(
            UIMessagePart.Tool("call", name, "{\"query\":\"plans\"}", listOf(UIMessagePart.Text(payload))),
        ),
    )

    private fun output(message: UIMessage) = (message.getTools().single().output.single() as UIMessagePart.Text).text
    private fun simplified(name: String, payload: JsonObject) =
        Json.parseToJsonElement(output(projectWebSearchContent(listOf(message(name, payload.toString()))).single())).jsonArray

    @Test fun `search and page tools return only title URL and complete body`() {
        listOf(
            Triple("search_web", "items", "text"),
            Triple("scrape_web", "urls", "content"),
            Triple("mcp__Tavily__tavily_search", "results", "content"),
            Triple("mcp__Tavily__tavily_extract", "results", "raw_content"),
        ).forEach { (name, key, field) ->
            val result = simplified(name, response(key, field)).single().jsonObject
            assertEquals(setOf("title", "url", "content"), result.keys)
            assertEquals(body, result["content"]!!.jsonPrimitive.content)
            assertEquals("Plans", result["title"]!!.jsonPrimitive.content)
            assertEquals("https://example.test/plans", result["url"]!!.jsonPrimitive.content)
        }
    }

    @Test fun `full provider content is preferred over excerpt`() {
        val result = buildJsonObject {
            put("results", JsonArray(listOf(JsonObject(item() + ("raw_content" to JsonPrimitive(body + "\nFull page"))))))
        }
        assertEquals(body + "\nFull page", simplified("mcp__Tavily__tavily_search", result)
            .single().jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test fun `blank raw content falls back to available body`() {
        val result = buildJsonObject {
            put("results", JsonArray(listOf(JsonObject(item() + ("raw_content" to JsonPrimitive(""))))))
        }
        assertEquals(body, simplified("mcp__Tavily__tavily_search", result).single().jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test fun `MCP text and structured responses are simplified`() {
        val textEnvelope = buildJsonObject {
            put("content", buildJsonArray {
                repeat(2) { add(buildJsonObject { put("type", "text"); put("text", response().toString()) }) }
            })
        }
        assertEquals(2, simplified("mcp__Tavily__tavily_search", textEnvelope).size)
        val structured = buildJsonObject {
            put("structuredContent", response())
            put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "duplicate") }) })
        }
        assertEquals(1, simplified("mcp__Tavily__tavily_search", structured).size)
    }

    @Test fun `storage metadata and call identity are unchanged`() {
        val original = message("search_web", response("items", "text").toString())
        val before = Json.encodeToString(original)
        val sent = projectWebSearchContent(listOf(original)).single()
        assertEquals(before, Json.encodeToString(original))
        assertEquals(original.id, sent.id)
        assertEquals(original.getTools().single().input, sent.getTools().single().input)
        assertEquals(original.getTools().single().toolCallId, sent.getTools().single().toolCallId)
        assertEquals(original.getTools().single().output.single().metadata, sent.getTools().single().output.single().metadata)
        assertTrue(output(original).contains("request_id"))
        assertFalse(output(sent).contains("request_id"))
    }

    @Test fun `errors unknown schemas malformed text and unrelated tools remain intact`() {
        listOf(
            "not JSON",
            """{"error":"rate limited","results":[]}""",
            """{"isError":true,"structuredContent":{"results":[]}}""",
            """{"results":[{"content":"missing URL"}]}""",
            """{"unexpected":"value"}""",
            """{"content":[{"type":"text","text":"unparsed error"}]}""",
        ).forEach { raw ->
            val original = message("mcp__Tavily__tavily_search", raw)
            assertSame(original, projectWebSearchContent(listOf(original)).single())
        }
        val unrelated = message("conversation_search", response().toString())
        assertSame(unrelated, projectWebSearchContent(listOf(unrelated)).single())
    }

    @Test fun `partial failures preserve URL and actionable error`() {
        val result = JsonObject(response() + ("failed_results" to buildJsonArray {
            add(buildJsonObject { put("url", "https://example.test/failed"); put("error", "Access denied"); put("score", 0) })
        }))
        val failure = simplified("mcp__Tavily__tavily_extract", result).last().jsonObject
        assertEquals(setOf("url", "error"), failure.keys)
        assertEquals("Access denied", failure["error"]!!.jsonPrimitive.content)
    }

    @Test fun `empty results and multiple sources preserve result count`() {
        assertTrue(simplified("search_web", buildJsonObject { put("items", JsonArray(emptyList())) }).isEmpty())
        val result = buildJsonObject { put("results", JsonArray(listOf(item(), item()))) }
        assertEquals(2, simplified("mcp__Tavily__tavily_search", result).size)
    }

    @Test fun `page content without title is retained`() {
        val result = buildJsonObject {
            put("urls", buildJsonArray { add(buildJsonObject { put("url", "https://example.test"); put("content", body) }) })
        }
        val page = simplified("scrape_web", result).single().jsonObject
        assertEquals("", page["title"]!!.jsonPrimitive.content)
        assertEquals(body, page["content"]!!.jsonPrimitive.content)
    }
}
