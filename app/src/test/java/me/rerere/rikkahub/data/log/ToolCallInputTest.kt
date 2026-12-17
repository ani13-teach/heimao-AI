package me.rerere.rikkahub.data.log

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class ToolCallInputTest {
    @Test fun `complete input preserves whitespace escapes and edit before and after`() {
        val raw = """{ "path": "/workspace/配置.txt", "edits": [{"oldText":"旧内容\n\"引号\"", "newText":"新内容\n${"长".repeat(12000)}尾部"}] }"""
        assertEquals(raw, sanitizeToolInput(raw))
        val entry = ChatLogEntry.ToolFailure(1, "workspace_edit_file", "Error", "edits[0].oldText not found",
            input = ToolCallInput(raw, Json.parseToJsonElement(raw).toString(), "call-1", "conversation", "assistant", "model", "provider"))
        val encoded = JsonInstant.encodeToString<ChatLogEntry>(entry)
        assertEquals(entry, JsonInstant.decodeFromString<ChatLogEntry>(encoded))
        assertFalse(encoded.contains("output"))
        assertFalse(encoded.contains("result"))
    }

    @Test fun `legacy failures decode without input`() {
        val tool = JsonInstant.decodeFromString<ChatLogEntry>("""{"type":"tool_failure","timestamp":1,"toolName":"t","errorType":"E","errorMessage":"e"}""")
        val memory = JsonInstant.decodeFromString<ChatLogEntry>("""{"type":"memory_failure","timestamp":1,"toolName":"m","errorType":"E","errorMessage":"e"}""")
        assertNull((tool as ChatLogEntry.ToolFailure).input)
        assertNull((memory as ChatLogEntry.MemoryFailure).input)
    }

    @Test fun `malformed and empty raw inputs remain available`() {
        for (raw in listOf("", "  ", "{\"content\":\"unescaped \"quotes\"", "[1,2", "null")) {
            assertEquals(raw, sanitizeToolInput(raw))
            val entry = ChatLogEntry.ToolFailure(1, "unknown original name", "Error", "参数格式无法解析",
                input = ToolCallInput(raw, stage = ToolFailureStage.VALIDATION))
            assertEquals(entry, JsonInstant.decodeFromString<ChatLogEntry>(JsonInstant.encodeToString<ChatLogEntry>(entry)))
        }
    }

    @Test fun `short credentials nested objects escaped values and headers are redacted`() {
        val raw = """{"query":"正常查询","token":"x","headers":{"Authorization":"Basic a+b/c==","Cookie":"sid=private value"},"api_key":"a b\"c","password":{"nested":"hidden"},"api\u005fkey":"escaped-key","newText":"tail"}"""
        val sanitized = sanitizeToolInput(raw)
        val json = Json.parseToJsonElement(sanitized).toString()
        for (secret in listOf("Basic a+b/c==", "sid=private", "a b", "hidden", "escaped-key")) assertFalse(sanitized.contains(secret))
        assertFalse(json.contains("\"x\""))
        assertTrue(sanitized.contains("正常查询"))
        assertTrue(sanitized.contains("tail"))
    }

    @Test fun `malformed credentials and credentials inside commands are redacted`() {
        for (raw in listOf("""{"password":"unterminated secret""", "curl -H 'Authorization: Bearer tiny' https://example.test?api_key=ab&query=hello", "password='with spaces' token=xy")) {
            val redacted = sanitizeToolInput(raw)
            for (secret in listOf("unterminated secret", "tiny", "api_key=ab", "with spaces", "token=xy")) assertFalse(redacted.contains(secret))
            assertTrue(redacted.contains("[REDACTED]"))
        }
    }

    @Test fun `credentials inside JSON strings and Basic headers are redacted`() {
        val raw = """{"body":"{\"api_key\":\"nested-private\",\"query\":\"keep\"}","command":"curl -H 'Authorization: Basic private-basic' https://example.test"}"""
        val clean = sanitizeToolInput(raw)
        Json.parseToJsonElement(clean)
        assertFalse(clean.contains("nested-private"))
        assertFalse(clean.contains("private-basic"))
        assertTrue(clean.contains("keep"))
    }

    @Test fun `error messages remove credentials echoed without their keys and keep parameter path`() {
        val input = ToolCallInput("""{"api_key":"private value","query":"test"}""")
        val sanitized = sanitizeToolFailureMessage("参数.headers.api_key 无效：private value，HTTP 401", input)
        assertFalse(sanitized.contains("private value"))
        assertTrue(sanitized.contains("参数.headers.api_key"))
        assertTrue(sanitized.contains("HTTP 401"))
    }

    @Test fun `memory failures keep both versions of repaired input`() {
        val input = ToolCallInput("""{"content":"a "quoted" value"}""", """{"content":"a \"quoted\" value"}""", stage = ToolFailureStage.EXECUTION)
        val entry = ChatLogEntry.MemoryFailure(1, "memory_write", "edit", 7, "Error", "anchor missing", input)
        assertEquals(entry, JsonInstant.decodeFromString<ChatLogEntry>(JsonInstant.encodeToString<ChatLogEntry>(entry)))
        assertNotEquals(input.rawInput, input.executedInput)
    }

    @Test fun `parallel calls retain their own normalized parameters`() = runBlocking {
        val values = (1..4).map { index -> async {
            val trace = ToolCallInputContext(ToolCallInput("raw-$index", callId = "call-$index"))
            withContext(trace) {
                val current = currentCoroutineContext()[ToolCallInputContext]!!
                current.input = current.input.copy(executedInput = "normalized-$index")
                current.input
            }
        } }.awaitAll()
        values.forEachIndexed { index, input ->
            assertEquals("call-${index + 1}", input.callId)
            assertEquals("normalized-${index + 1}", input.executedInput)
        }
    }

    @Test fun `export includes complete failure arguments beyond page limit and no tool output`() {
        val input = ToolCallInput("""{"oldText":"before","newText":"${"new".repeat(3000)}tail"}""", callId = "old-call")
        val failure = ChatLogEntry.ToolFailure(1, "edit", "Error", "oldText not found", input = input)
        val entries = listOf(failure) + List(600) { ChatLogEntry.ToolFailure(2L + it, "t", "E", "e") }
        val encoded = CacheLogExport.encode(entries, "v", 1)
        val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), encoded)
        assertEquals(601, decoded.entries.size)
        assertEquals(failure, decoded.entries.first())
        assertEquals(0, decoded.requestCount)
        assertFalse(encoded.contains("\"output\""))
    }
}
