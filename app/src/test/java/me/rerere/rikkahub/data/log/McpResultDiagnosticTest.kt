package me.rerere.rikkahub.data.log

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class McpResultDiagnosticTest {
    private val input = ToolCallInput("{}", serverId = "server", stage = ToolFailureStage.MCP_RESULT)
    private val diagnostic = McpResultDiagnostic(
        isError = false, failureReason = "unrecognized format", contentBlockCount = 1,
        contentTypes = mapOf("text" to 1),
        content = listOf(McpContentDiagnostic(0, "text", McpPayloadDiagnostic("response", 8, false))),
        structuredContent = null,
    )

    @Test fun `all checkbox combinations gate response evidence by error category only`() {
        val error = ToolResultFailure(IllegalStateException("unsupported format"), input, diagnostic)
        for (mask in 0..7) {
            val categories = ChatLogCategory.entries.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet()
            val entry = toolFailureEntry(categories, "mcp__tavily__tavily_search", error, null, 1)
            if (ChatLogCategory.ERROR in categories) {
                assertNotNull(categories.toString(), entry)
                assertEquals(diagnostic, entry!!.mcpResult)
                assertEquals(input, entry.input)
                assertEquals(ChatLogCategory.ERROR, entry.category)
                val export = Json.decodeFromString(CacheDiagnosticExport.serializer(), CacheLogExport.encode(listOf(entry), "test", 1))
                assertEquals(listOf(entry), export.entries)
                assertEquals(0, export.requestCount)
            } else assertNull(categories.toString(), entry)
        }
    }

    @Test fun `legacy tool failure records decode without response evidence`() {
        val old = """{"type":"tool_failure","timestamp":1,"toolName":"t","errorType":"E","errorMessage":"e"}"""
        val decoded = JsonInstant.decodeFromString<ChatLogEntry>(old) as ChatLogEntry.ToolFailure
        assertNull(decoded.mcpResult)
        assertEquals(decoded, JsonInstant.decodeFromString<ChatLogEntry>(JsonInstant.encodeToString<ChatLogEntry>(decoded)))
    }

    @Test fun `ordinary failures keep their old error type and no response evidence`() {
        val error = IllegalArgumentException("HTTP 429 api_key=private")
        val entry = toolFailureEntry(setOf(ChatLogCategory.ERROR), "ordinary_tool", error, input, 1)!!
        assertEquals("java.lang.IllegalArgumentException", entry.errorType)
        assertEquals("429", entry.upstreamCode)
        assertNull(entry.mcpResult)
        assertFalse(entry.errorMessage.contains("private"))
    }

    @Test fun `response conversion failures preserve original error type upstream code and actual input`() {
        val actualInput = input.copy(rawInput = """{"token":"input-secret"}""", callId = "nested-call")
        val error = ToolResultFailure(IllegalArgumentException("HTTP 422 input-secret"), actualInput, diagnostic)
        val entry = toolFailureEntry(setOf(ChatLogCategory.ERROR), "mcp__server__search", error, ToolCallInput("outer"), 1)!!
        assertEquals("java.lang.IllegalArgumentException", entry.errorType)
        assertEquals("422", entry.upstreamCode)
        assertEquals("nested-call", entry.input!!.callId)
        assertEquals("server", entry.input.serverId)
        assertFalse(entry.errorMessage.contains("input-secret"))
        assertFalse(entry.input.rawInput.contains("input-secret"))
        assertEquals(diagnostic, entry.mcpResult)
    }
}
