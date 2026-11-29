package me.rerere.ai.provider

import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class CacheToolDiagnosticsTest {
    private val records = mutableListOf<CacheRequestRecord>()
    private val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session", records::add)
    private val provider = ProviderSetting.OpenAI()
    private val params = TextGenerationParams(Model(), cacheAssistantContext = CacheAssistantContext(
        "assistant-1", "conversation-1", buildJsonObject { put("enableMemory", false) },
    ))
    private fun begin(body: String, parameters: TextGenerationParams = params) = diagnostics.begin(
        Request.Builder().url("https://relay.example").header("Authorization", "Bearer private-key").build(),
        Json.parseToJsonElement(body) as JsonObject, provider, PromptCacheApi.CHAT_COMPLETIONS, parameters,
    )!!
    private fun finish(call: CacheRequestCall) {
        call.usage(UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 60))
        call.finish(CacheRequestOutcome.SUCCESS)
    }
    private fun chat(result: String = "private result", description: String = "private description", choice: String = "auto") = """{
        "tools":[{"type":"function","function":{"name":"lookup","description":"$description","parameters":{"type":"object"}}}],
        "tool_choice":"$choice","parallel_tool_calls":true,"temperature":0.2,
        "messages":[{"role":"assistant","tool_calls":[{"id":"call-1","type":"function","function":{"name":"lookup","arguments":"private arguments"}}]},
        {"role":"tool","tool_call_id":"call-1","content":"$result"}]
    }"""

    @Test
    fun `wire tool history and returned calls correlate without saving payloads`() {
        val call = begin(chat())
        call.chunks(listOf(
            StreamChunk.ToolCallStart("call-2", "lookup"),
            StreamChunk.ToolCallStart("call-3", "other"),
            StreamChunk.ToolCallDelta("call-2", inputDelta = "private arguments"),
            StreamChunk.ToolCallEnd("call-2"), StreamChunk.ToolCallEnd("call-3"),
        ))
        finish(call)
        val record = records.single()
        val tools = record.tools!!
        assertEquals(params.cacheAssistantContext, record.assistantContext)
        assertEquals("lookup", tools.definitions.single().name)
        assertEquals(listOf("CALL", "RESULT"), tools.history.map { it.kind })
        assertEquals(listOf("call-1", "call-1"), tools.history.map { it.callId })
        assertEquals(listOf("call-2", "call-3"), tools.responseCalls.map { it.callId })
        assertTrue(tools.responseCalls.all { it.complete })
        assertEquals("auto", tools.effectiveParameters["toolChoice"]?.jsonPrimitive?.content)
        assertEquals(true, tools.effectiveParameters["parallel_tool_calls"]?.jsonPrimitive?.boolean)
        val stored = Json.encodeToString(CacheRequestRecord.serializer(), record)
        listOf("private-key", "private arguments", "private result", "private description").forEach { assertFalse(stored.contains(it)) }
        assertEquals(record, Json.decodeFromString(CacheRequestRecord.serializer(), stored))
    }

    @Test
    fun `tool results definitions and choice changes are separated while usage stays factual`() {
        finish(begin(chat()))
        finish(begin(chat()))
        val unchanged = records.last()
        assertEquals(false, unchanged.comparison.toolDefinitionsChanged)
        assertEquals(false, unchanged.comparison.toolHistoryChanged)
        assertTrue(unchanged.tools!!.history.all { it.contentChanged == false })
        finish(begin(chat(result = "another private result")))
        val result = records.last()
        assertEquals(false, result.comparison.toolDefinitionsChanged)
        assertEquals(true, result.comparison.toolHistoryChanged)
        assertEquals(listOf(false, true), result.tools!!.history.map { it.contentChanged })
        assertEquals(CacheReadAssessment.HIT, result.assessment)
        finish(begin(chat(result = "another private result", description = "changed description", choice = "required")))
        assertEquals(true, records.last().comparison.toolDefinitionsChanged)
        assertEquals(false, records.last().comparison.toolHistoryChanged)
        assertEquals(true, records.last().comparison.toolChoiceChanged)
        assertEquals(true, records.last().tools!!.definitions.single().contentChanged)
        assertNotNull(records.last().successfulCacheReference)
    }

    @Test
    fun `assistant settings retries and incomplete cancelled calls are retained`() {
        finish(begin(chat()))
        val changed = params.copy(cacheAttempt = 2, cacheAssistantContext = params.cacheAssistantContext!!.copy(
            settings = buildJsonObject { put("enableMemory", true) },
        ))
        val pending = begin(chat(), changed)
        pending.chunks(listOf(StreamChunk.ToolCallStart("pending", "lookup")))
        pending.finish(CacheRequestOutcome.CANCELLED)
        val record = records.last()
        assertEquals(true, record.comparison.assistantSettingsChanged)
        assertEquals(changed.cacheAssistantContext, record.assistantContext)
        assertEquals(2, record.attempt)
        assertEquals(records.first().stepId, record.stepId)
        assertEquals(records.first().requestId, record.comparison.previousRequestId)
        assertFalse(record.tools!!.responseCalls.single().complete)
        assertEquals(CacheRequestOutcome.CANCELLED, record.outcome)
        pending.chunks(listOf(StreamChunk.ToolCallEnd("pending")))
        assertFalse(record.tools.responseCalls.single().complete)
    }

    @Test
    fun `claude responses and gemini wire shapes are extracted only at protocol positions`() {
        val bodies = listOf(
            """{"tools":[{"name":"lookup","input_schema":{"type":"object"}}],"messages":[{"role":"assistant","content":[{"type":"tool_use","id":"c1","name":"lookup","input":{"name":"private nested name","tool_calls":[]}}]},{"role":"user","content":[{"type":"tool_result","tool_use_id":"c1","content":"private result"}]}]}""",
            """{"tools":[{"type":"function","name":"lookup","parameters":{"type":"object"}}],"input":[{"type":"function_call","call_id":"c1","name":"lookup","arguments":"private arguments"},{"type":"function_call_output","call_id":"c1","output":"private result"}]}""",
            """{"tools":[{"functionDeclarations":[{"name":"lookup","parameters":{"type":"object"}}]}],"contents":[{"role":"model","parts":[{"functionCall":{"id":"c1","name":"lookup","args":{"text":"private arguments"}}}]},{"role":"user","parts":[{"functionResponse":{"id":"c1","name":"lookup","response":{"text":"private result"}}}]}]}""",
        )
        bodies.forEach { body ->
            finish(begin(body))
            val tools = records.last().tools!!
            assertEquals("lookup", tools.definitions.single().name)
            assertEquals(listOf("CALL", "RESULT"), tools.history.map { it.kind })
            assertEquals(listOf("c1", "c1"), tools.history.map { it.callId })
            assertFalse(Json.encodeToString(CacheToolTrace.serializer(), tools).contains("private"))
        }
    }

    @Test
    fun `nonstream messages and server tools retain call identities and sizes`() {
        val call = begin("{}")
        call.message(UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Tool("c1", "lookup", "private args"))))
        call.chunks(listOf(StreamChunk.ServerToolStart("s1", "web_search"), StreamChunk.ServerToolEnd("s1", status = me.rerere.ai.ui.ServerToolStatus.COMPLETED)))
        finish(call)
        val response = records.single().tools!!.responseCalls
        assertEquals(2, response.size)
        assertEquals("c1", response[0].callId)
        assertTrue(response[0].inputBytes > 0)
        assertTrue(response[1].serverSide)
    }

    @Test
    fun `gemini without wire ids maps repeated tool names to logical ids and parallel groups`() {
        val first = UIMessagePart.Tool("logical-1", "lookup", "{}", callGroupId = "group-1")
        val second = UIMessagePart.Tool("logical-2", "lookup", "{}",
            output = listOf(UIMessagePart.Text("private result")),
            approvalState = me.rerere.ai.ui.ToolApprovalState.Denied("private reason"), callGroupId = "group-1")
        val parameters = params.copy(logicalPrompt = LogicalPrompt.fromMessages(listOf(
            UIMessage.assistant("").copy(parts = listOf(first, second)),
        )))
        val body = """{"contents":[{"parts":[{"functionCall":{"name":"lookup","args":{}}},{"functionCall":{"name":"lookup","args":{}}}]},{"parts":[{"functionResponse":{"name":"lookup","response":{"result":"private result"}}}]}]}"""
        finish(begin(body, parameters))
        val history = records.last().tools!!.history
        assertEquals(listOf("logical-1", "logical-2", "logical-2"), history.map { it.logicalCallId })
        assertTrue(history.all { it.callId == null })
        assertTrue(history.all { it.callGroupId == "group-1" })
        assertEquals("DENIED", history.last().approvalStatus)
        assertEquals(true, history.last().resultAvailable)
        assertFalse(Json.encodeToString(CacheRequestRecord.serializer(), records.last()).contains("private"))
        finish(begin(body, parameters.copy(customBody = listOf(CustomBody("contents", JsonArray(emptyList()))))))
        assertTrue(records.last().tools!!.history.all { it.logicalCallId == null })
    }

    @Test
    fun `caps are explicit while whole section changes remain detectable`() {
        val entries = (1..2050).joinToString(",") { """{"role":"tool","tool_call_id":"c$it","content":"private"}""" }
        val first = """{"messages":[$entries]}"""
        finish(begin(first))
        assertEquals(2050, records.last().tools!!.historyCount)
        assertEquals(2048, records.last().tools!!.history.size)
        assertTrue(records.last().tools!!.truncated)
        finish(begin(first.replace("\"c2050\",\"content\":\"private\"", "\"c2050\",\"content\":\"changed\"")))
        assertEquals(true, records.last().comparison.toolHistoryChanged)
        assertTrue(records.last().tools!!.history.all { it.contentChanged == false })
    }

    @Test
    fun `same length private assistant edits are compared in memory and never exported`() {
        finish(begin("{}", params.copy(cacheAssistantSettingsSource = "private prompt a")))
        finish(begin("{}", params.copy(cacheAssistantSettingsSource = "private prompt b")))
        assertEquals(true, records.last().comparison.assistantSettingsChanged)
        assertFalse(Json.encodeToString(CacheRequestRecord.serializer(), records.last()).contains("private prompt"))
        assertFalse(Json.encodeToString(TextGenerationParams.serializer(), params.copy(
            cacheAssistantSettingsSource = "private config", cacheAssistantContext = params.cacheAssistantContext,
        )).contains("private config"))
    }

    @Test
    fun `legacy records decode without tool or assistant fields`() {
        finish(begin(chat()))
        val encoded = Json.encodeToJsonElement(CacheRequestRecord.serializer(), records.single()).jsonObject
        val legacy = JsonObject(encoded - "tools" - "assistantContext")
        val decoded = Json.decodeFromJsonElement(CacheRequestRecord.serializer(), legacy)
        assertNull(decoded.tools)
        assertNull(decoded.assistantContext)
    }
}
