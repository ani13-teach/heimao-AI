package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.log.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class McpResultDiagnosticsTest {
    private val input = ToolCallInput(
        rawInput = """{"query":"example","topic":"news"}""",
        executedInput = """{"query":"example","topic":"general"}""",
        callId = "parent:3", conversationId = "conversation", assistantId = "assistant",
        serverId = "server", modelToolName = "mcp__tavily__tavily_search",
    )

    @Test fun `errors only captures and exports the failed response without request logs`() {
        val result = CallToolResult(listOf(TextContent("{\"data\":{\"results\":[]}}")), isError = false)
        val entry = failureEntry(result)
        assertEquals("java.lang.IllegalStateException", entry.errorType)
        assertTrue(entry.errorMessage.contains("unsupported result format"))
        assertTrue(entry.mcpResult!!.failureReason.contains("JSON text: results is missing"))
        assertEquals(input.copy(stage = ToolFailureStage.MCP_RESULT), entry.input)
        assertEquals(false, entry.mcpResult.isError)
        assertEquals(mapOf("text" to 1), entry.mcpResult.contentTypes)
        assertEquals("{\"data\":{\"results\":[]}}", entry.mcpResult.content.single().text!!.preview)
        assertTrue(ChatLogLevel.ERRORS_ONLY.allows(entry))
        val encoded = CacheLogExport.encode(listOf(entry), "test", 1)
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded)
        assertEquals(0, decoded.requestCount)
        assertEquals(listOf(entry), decoded.entries)
        assertEquals(entry, JsonInstant.decodeFromString<ChatLogEntry>(JsonInstant.encodeToString<ChatLogEntry>(entry)))
    }

    @Test fun `multiple and mixed blocks retain ordering types and no binary data`() {
        val result = CallToolResult(listOf(
            TextContent("first"), ImageContent(data = "private-image-payload", mimeType = "image/png"),
            TextContent("second"),
        ))
        val diagnostic = failureEntry(result).mcpResult!!
        assertEquals(null, diagnostic.isError)
        assertEquals(3, diagnostic.contentBlockCount)
        assertEquals(mapOf("text" to 2, "image" to 1), diagnostic.contentTypes)
        assertTrue(diagnostic.failureReason.contains("received 3 content blocks"))
        assertEquals(listOf(0, 1, 2), diagnostic.content.map { it.index })
        assertEquals(listOf("text", "image", "text"), diagnostic.content.map { it.type })
        assertEquals("second", diagnostic.content[2].text!!.preview)
        assertNull(diagnostic.content[1].text)
        assertFalse(Json.encodeToString(diagnostic).contains("private-image-payload"))
    }

    @Test fun `structured failure preserves its original shape and upstream error`() {
        val data = Json.parseToJsonElement("""{"results":null,"error":{"code":429,"message":"quota exceeded"}}""").jsonObject
        val diagnostic = failureEntry(CallToolResult(emptyList(), structuredContent = data)).mcpResult!!
        assertEquals(data.toString(), diagnostic.structuredContent!!.preview)
        assertFalse(diagnostic.structuredContent.truncated)
        assertEquals(data.toString().length, diagnostic.structuredContent.originalChars)
        assertTrue(diagnostic.failureReason.contains("Tavily 工具调用失败"))
        assertTrue(diagnostic.failureReason.contains("quota exceeded"))
        assertFalse(diagnostic.failureReason.contains("unsupported result format"))
        val encoded = CacheLogExport.encode(listOf(failureEntry(CallToolResult(emptyList(), structuredContent = buildJsonObject {}))), "test", 1)
        val root = Json.parseToJsonElement(encoded).jsonObject["entries"]!!.jsonArray.single().jsonObject["mcpResult"]!!.jsonObject
        assertEquals(JsonNull, root["isError"])
        assertEquals(JsonArray(emptyList()), root["content"])
        assertEquals(JsonObject(emptyMap()), root["contentTypes"])
        assertEquals("{}", root["structuredContent"]!!.jsonObject["preview"]!!.jsonPrimitive.content)
    }

    @Test fun `response previews redact nested credentials and configured credentials before truncation`() {
        val config = McpServerConfig.StreamableHTTPServer(
            url = "https://example.test/mcp?tavilyApiKey=url-private",
            commonOptions = McpCommonOptions(
                keyPool = McpKeyPoolConfig(keys = listOf(McpApiKey(secret = "pooled+private"))),
                headers = listOf("Authorization" to "Bearer header-private"),
                oauth = McpOAuthState(accessToken = "oauth-private"),
            ),
        )
        val raw = """{"error":"pooled+private pooled%2Bprivate header-private oauth-private url-private", "body":"{\"api_key\":\"nested-private\"}", "token":"tiny", "tail":"${"x".repeat(9000)}"}"""
        val result = CallToolResult(listOf(TextContent(raw)))
        val error = assertThrows(ToolResultFailure::class.java) {
            codemodeMcpResult(result, "tavily_search", input, true, config)
        }
        val preview = error.result.content.single().text!!
        for (secret in listOf("pooled+private", "pooled%2Bprivate", "header-private", "oauth-private", "url-private", "nested-private", "tiny")) {
            assertFalse(secret, preview.preview.contains(secret))
        }
        assertTrue(preview.preview.contains("[REDACTED]"))
        assertEquals(raw.length, preview.originalChars)
        assertEquals(8192, preview.preview.length)
        assertTrue(preview.truncated)
        val boundary = "x".repeat(8180) + " api_key=" + "s".repeat(100)
        val captured = mcpResultDiagnostic(CallToolResult(listOf(TextContent(boundary))), "unsupported", input, null)
        assertFalse(captured.content.single().text!!.preview.contains("ss"))
    }

    @Test fun `preview budget and content block count are bounded across the whole response`() {
        val body = "x".repeat(12000)
        val result = CallToolResult(List(20) { TextContent(body) }, structuredContent = buildJsonObject { put("body", body) })
        val diagnostic = failureEntry(result).mcpResult!!
        assertEquals(20, diagnostic.contentBlockCount)
        assertEquals(16, diagnostic.content.size)
        assertEquals(4, diagnostic.omittedContentBlocks)
        val previews = listOfNotNull(diagnostic.structuredContent) + diagnostic.content.mapNotNull { it.text }
        assertEquals(32768, previews.sumOf { it.preview.length })
        assertTrue(previews.all { it.preview.length <= 8192 && it.truncated })
        assertEquals(body.length, diagnostic.content.last().text!!.originalChars)
    }

    @Test fun `empty response differs from empty text and valid empty results`() {
        val empty = failureEntry(CallToolResult(emptyList())).mcpResult!!
        assertEquals(0, empty.contentBlockCount)
        assertNull(empty.structuredContent)
        val text = failureEntry(CallToolResult(listOf(TextContent("")))).mcpResult!!.content.single().text!!
        assertEquals(0, text.originalChars)
        assertEquals("", text.preview)
        assertFalse(text.truncated)
        assertNotNull(codemodeMcpResult(CallToolResult(listOf(TextContent("{\"results\":[]}"))), "tavily_search", input, true, null))
    }

    @Test fun `disabled error category does not attach response diagnostics`() {
        for (categories in listOf(emptySet(), setOf(ChatLogCategory.CACHE), setOf(ChatLogCategory.REASONING),
            setOf(ChatLogCategory.CACHE, ChatLogCategory.REASONING))) {
            val error = assertThrows(IllegalStateException::class.java) {
                codemodeMcpResult(CallToolResult(listOf(TextContent("unrecognized response"))), "tavily_search",
                    input, ChatLogCategory.ERROR in categories, null)
            }
            assertFalse(error is ToolResultFailure)
            assertNull(toolFailureEntry(categories, "mcp__tavily__tavily_search", error, input))
        }
    }

    @Test fun `successful and explicitly failed MCP results preserve existing behavior`() {
        val result = CallToolResult(emptyList(), structuredContent = buildJsonObject { put("results", JsonArray(emptyList())) })
        assertEquals(codemodeMcpResult(result, "tavily_search", input, false, null),
            codemodeMcpResult(result, "tavily_search", input, true, null))
        assertNull(codemodeMcpResult(CallToolResult(listOf(TextContent("plain text"))), "lookup", input, true, null))
        val error = assertThrows(IllegalStateException::class.java) {
            codemodeMcpResult(CallToolResult(listOf(TextContent("quota exceeded")), isError = true), "tavily_search", input, true, null)
        }
        assertFalse(error is ToolResultFailure)
        assertEquals("MCP tool failed: quota exceeded", error.message)
    }

    @Test fun `parallel failures keep their own normalized inputs and response previews`() = runBlocking {
        val entries = (1..4).map { index -> async {
            failureEntry(CallToolResult(listOf(TextContent("response-$index"))), input.copy(callId = "call-$index", serverId = "server-$index"))
        } }.awaitAll()
        entries.forEachIndexed { index, entry ->
            assertEquals("call-${index + 1}", entry.input!!.callId)
            assertEquals("server-${index + 1}", entry.input.serverId)
            assertEquals("response-${index + 1}", entry.mcpResult!!.content.single().text!!.preview)
        }
    }

    private fun failureEntry(result: CallToolResult, actualInput: ToolCallInput = input): ChatLogEntry.ToolFailure {
        val error = assertThrows(ToolResultFailure::class.java) {
            codemodeMcpResult(result, "tavily_search", actualInput, true, null)
        }
        return toolFailureEntry(setOf(ChatLogCategory.ERROR), "mcp__tavily__tavily_search", error,
            ToolCallInput("outer trace without server or normalization"), 1000)!!
    }
}
