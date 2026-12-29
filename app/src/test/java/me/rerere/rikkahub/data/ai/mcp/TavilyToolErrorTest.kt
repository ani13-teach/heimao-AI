package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.codemode.codemodeMcpText
import me.rerere.rikkahub.data.log.ToolCallInput
import me.rerere.rikkahub.data.log.ToolResultFailure
import org.junit.Assert.*
import org.junit.Test

class TavilyToolErrorTest {
    private val quota = Json.parseToJsonElement("""{
        "error":"Search failed", "status":432,
        "detail":{"error":"This request exceeds your plan's set usage limit. Please upgrade your plan or contact support@tavily.com"},
        "documentation":"https://docs.tavily.com/documentation/api-reference/endpoint/search"
    }""").jsonObject

    @Test fun `exported quota response is recognized with false or absent MCP error flag`() {
        for (flag in listOf(false, null)) {
            for (result in listOf(
                CallToolResult(listOf(TextContent(quota.toString())), isError = flag),
                CallToolResult(emptyList(), structuredContent = quota, isError = flag),
                CallToolResult(listOf(TextContent(quota.toString())), structuredContent = quota, isError = flag),
            )) {
                val failure = tavilyToolError(result, "tavily_search")!!
                assertEquals(432, failure.status)
                assertTrue(failure.reason.contains("exceeds your plan"))
                assertTrue(isMcpToolError(result, "tavily_search"))
                assertEquals(McpApiKeyStatus.QUOTA, classifyMcpKeyFailure(result, 1000, "tavily_search")!!.status)
                val error = assertThrows(IllegalStateException::class.java) { codemodeMcpText(result, "tavily_search") }
                assertTrue(error.message!!.contains("432"))
                assertTrue(error.message!!.contains("exceeds your plan"))
                assertFalse(error.message!!.contains("unsupported result format"))
            }
        }
    }

    @Test fun `successful content never becomes a key failure because of quoted errors`() {
        for (raw in listOf(
            "rate limit exceeded",
            """{"results":[{"content":"quota exceeded; invalid api key", "error":"quota exceeded"}]}""",
            """{"results":[],"answer":"This request exceeds your plan's set usage limit."}""",
            """{"results":[],"error":null}""",
            """{"results":[],"error":false}""",
            """{"results":[],"error":""}""",
            """{"results":[],"error":{}}""",
        )) {
            val result = CallToolResult(listOf(TextContent(raw)), isError = false)
            assertNull(raw, tavilyToolError(result, "tavily_search"))
            assertNull(raw, classifyMcpKeyFailure(result, 1000, "tavily_search"))
            assertFalse(raw, isMcpToolError(result, "tavily_search"))
        }
        val structured = buildJsonObject { put("results", JsonArray(emptyList())) }
        val result = CallToolResult(listOf(TextContent(quota.toString())), structuredContent = structured)
        assertNull(tavilyToolError(result, "tavily_search"))
    }

    @Test fun `Tavily error detection is scoped and parameter or server failures do not rotate`() {
        val result = CallToolResult(listOf(TextContent(quota.toString())), isError = false)
        assertNull(tavilyToolError(result, "another_tool"))
        assertNull(classifyMcpKeyFailure(result, 1000, "another_tool"))
        assertNotNull(tavilyToolError(result, "tavily_extract"))
        for (raw in listOf(
            """{"error":"invalid query parameter","status":400}""",
            """{"error":"quota exceeded","status":503}""",
        )) {
            val error = CallToolResult(listOf(TextContent(raw)), isError = false)
            assertNotNull(tavilyToolError(error, "tavily_search"))
            assertNull(classifyMcpKeyFailure(error, 1000, "tavily_search"))
        }
        val invalidKey = CallToolResult(emptyList(), isError = false,
            structuredContent = Json.parseToJsonElement("""{"error":{"code":"invalid_api_key"},"status":401}""").jsonObject)
        assertEquals(McpApiKeyStatus.INVALID, classifyMcpKeyFailure(invalidKey, 1000, "tavily_search")!!.status)
    }

    @Test fun `provider errors redact configured secrets before bounding exception summaries`() {
        val secret = "private-header-credential"
        val config = McpServerConfig.StreamableHTTPServer(url = "https://example.test/mcp",
            commonOptions = McpCommonOptions(headers = listOf("Authorization" to "Bearer $secret")))
        val result = CallToolResult(emptyList(), isError = false, structuredContent = buildJsonObject {
            put("error", "x".repeat(8192 - TavilyToolError(null, "").message.length - "private-header".length) + secret + "quota exceeded")
        })
        for (enabled in listOf(false, true)) {
            val error = assertThrows(IllegalStateException::class.java) {
                codemodeMcpResult(result, "tavily_search", ToolCallInput(rawInput = "{}"), enabled, config)
            }
            assertFalse(error.message!!.contains(secret))
            assertFalse(error.message!!.contains("private-header"))
            assertTrue(error.message!!.length <= 8192)
            assertFalse(error.cause?.message.orEmpty().contains(secret))
        }
    }

    @Test fun `quota diagnostics retain original false flag and full upstream response`() {
        val result = CallToolResult(listOf(TextContent(quota.toString())), structuredContent = quota, isError = false)
        val failure = assertThrows(ToolResultFailure::class.java) {
            codemodeMcpResult(result, "tavily_search", ToolCallInput(rawInput = "{}"), true, null)
        }
        assertEquals(false, failure.result.isError)
        assertEquals(quota.toString(), failure.result.structuredContent!!.preview)
        assertTrue(failure.result.failureReason.contains("exceeds your plan"))
    }
}
