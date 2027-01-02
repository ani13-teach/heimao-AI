package me.rerere.rikkahub.data.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.codemode.observeNestedTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.*
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ToolInputLoggingInstrumentedTest {
    private suspend fun <T> withErrors(enabled: Boolean = true, block: suspend () -> T): T {
        val settings = GlobalContext.get().get<SettingsStore>()
        val original = settings.settingsFlow.value.chatLogCategories
        settings.transformLatest { it.copy(chatLogCategories = if (enabled) setOf(ChatLogCategory.ERROR) else emptySet()) }
        return try { block() } finally { settings.transformLatest { it.copy(chatLogCategories = original) } }
    }

    private suspend fun generate(
        raw: String, name: String = "test_edit", enableMemory: Boolean = false,
        execute: suspend (JsonElement) -> List<UIMessagePart> = { error("参数.edits[0].oldText 未找到") },
    ): String {
        val callId = Uuid.random().toString()
        val model = Model(modelId = "tool-input-fixture", abilities = listOf(ModelAbility.TOOL))
        val provider = ProviderSetting.Google(baseUrl = "http://127.0.0.1:1", models = listOf(model))
        val assistant = Assistant(chatModelId = model.id, enableMemory = enableMemory, localTools = emptyList())
        val tool = Tool("test_edit", "fixture", parameters = { InputSchema.Obj(buildJsonObject {
            put("edits", buildJsonObject { put("type", "array") })
        }, listOf("edits")) }, execute = execute)
        val call = UIMessagePart.Tool(callId, name, raw, approvalState = ToolApprovalState.Approved)
        val messages = listOf(UIMessage.user("test"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call), modelId = model.id))
        val conversation = Conversation(assistantId = assistant.id, messageNodes = messages.map { it.toMessageNode() })
        val failure = runCatching {
            GlobalContext.get().get<GenerationHandler>().generateText(
                settings = Settings(providers = listOf(provider), autoRetryEnabled = false, autoCompressionThresholdTokens = 0),
                model = model, assistant = assistant, messages = messages, sourceConversation = conversation,
                tools = listOf(tool), maxSteps = 1, onContextBlocksCommitted = { _, _ -> },
                onToolCheckpoint = { throw CancellationException("fixture checkpoint stop") },
            ).collect()
        }.exceptionOrNull()
        assertTrue("Must stop at checkpoint without network calls: $failure", failure is CancellationException)
        return callId
    }

    private suspend fun failure(callId: String): ChatLogEntry.ToolFailure = GlobalContext.get().get<ChatLogStore>()
        .recent(10000).filterIsInstance<ChatLogEntry.ToolFailure>().single { it.input?.callId == callId }

    @Test fun executionFailurePersistsCompleteEditsAndCorrelationWithoutOutput() = runBlocking {
        withErrors {
            val raw = """{ "edits":[{"oldText":"before","newText":"${"新内容".repeat(2000)}tail"}], "token":"private-test-token" }"""
            val callId = generate(raw)
            val entry = failure(callId)
            assertEquals(ToolFailureStage.EXECUTION, entry.input!!.stage)
            assertTrue(entry.input!!.rawInput.contains("tail"))
            assertTrue(entry.input!!.executedInput!!.contains("before"))
            assertFalse(entry.input!!.rawInput.contains("private-test-token"))
            assertFalse(entry.input!!.executedInput!!.contains("private-test-token"))
            assertNotNull(entry.input!!.conversationId)
            assertNotNull(entry.input!!.assistantId)
            assertNotNull(entry.input!!.providerId)
            assertEquals("tool-input-fixture", entry.input!!.modelId)
            val export = GlobalContext.get().get<ChatLogStore>().exportCacheDiagnostics("fixture", 1)
            val decoded = Json.decodeFromString(CacheDiagnosticExport.serializer(), export)
            assertEquals(entry, decoded.entries.filterIsInstance<ChatLogEntry.ToolFailure>().single { it.input?.callId == callId })
        }
    }

    @Test fun invalidJsonAndUnknownToolKeepOriginalInputAndName() = runBlocking {
        withErrors {
            var ran = false
            val malformed = """{"edits":["unfinished"""
            val first = failure(generate(malformed, execute = { ran = true; emptyList() }))
            assertEquals(malformed, first.input!!.rawInput)
            assertEquals(ToolFailureStage.PARSING, first.input!!.stage)
            assertNull(first.input!!.executedInput)
            val unknown = failure(generate("{}", "original unknown tool", execute = { ran = true; emptyList() }))
            assertEquals("original unknown tool", unknown.toolName)
            assertEquals("{}", unknown.input!!.rawInput)
            assertFalse(ran)
        }
    }

    @Test fun mcpConnectionFailureKeepsNormalizedArgumentsAndParentCallId() = runBlocking {
        withErrors {
            val callId = Uuid.random().toString()
            val serverId = Uuid.random()
            val raw = """{ "query":"test", "topic":"news" }"""
            val trace = ToolCallInputContext(ToolCallInput(raw, callId = callId))
            withContext(trace) {
                GlobalContext.get().get<McpManager>().callTool(serverId, "tavily_search", Json.parseToJsonElement(raw).jsonObject)
            }
            val entry = failure(callId)
            assertEquals(raw, entry.input!!.rawInput)
            assertEquals("general", Json.parseToJsonElement(entry.input!!.executedInput!!).jsonObject["topic"]!!.jsonPrimitive.content)
            assertEquals(serverId.toString(), entry.input!!.serverId)
            assertEquals(ToolFailureStage.MCP_CONNECTION, entry.input!!.stage)
        }
    }

    @Test fun nestedMcpFailureHasOneTerminalRecordAndOnlyOneCount() = runBlocking {
        withErrors {
            val store = GlobalContext.get().get<ChatLogStore>()
            val callId = Uuid.random().toString() + ":1"
            val serverId = Uuid.random()
            val name = "mcp__fixture__tavily_search"
            val input = ToolCallInput("""{"topic":"news"}""", callId = callId, modelToolName = name)
            val before = store.toolStatistics().find { it.toolName == name }?.calls ?: 0
            val error = runCatching {
                store.observeNestedTool(input) {
                    GlobalContext.get().get<McpManager>().callTool(serverId, "tavily_search", Json.parseToJsonElement(input.rawInput).jsonObject)
                    JsonNull
                }
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            val record = failure(callId)
            assertEquals(name, record.toolName)
            assertEquals(serverId.toString(), record.input!!.serverId)
            assertEquals(ToolFailureStage.MCP_CONNECTION, record.input!!.stage)
            assertTrue(record.input!!.executedInput!!.contains("general"))
            assertNotNull(record.input!!.mcpTiming)
            val stats = store.toolStatistics().single { it.toolName == name }
            assertEquals(before + 1, stats.calls)
            assertEquals(stats.calls, stats.failures)
        }
    }

    @Test fun repairedMemoryInputPersistsBothVersionsOnExecutionFailure() = runBlocking {
        withErrors {
            // Missing id fails before any memory write, after the free-text quotes have been repaired.
            val raw = """{"action":"edit","content":"a "quoted" value"}"""
            val callId = generate(raw, "memory_tool", enableMemory = true)
            val entry = GlobalContext.get().get<ChatLogStore>().recent(10000)
                .filterIsInstance<ChatLogEntry.MemoryFailure>().single { it.input?.callId == callId }
            assertEquals(raw, entry.input!!.rawInput)
            assertEquals("a \"quoted\" value", Json.parseToJsonElement(entry.input!!.executedInput!!).jsonObject["content"]!!.jsonPrimitive.content)
            assertEquals("edit", entry.action)
            assertTrue(entry.errorMessage.contains("id"))
        }
    }

    @Test fun successfulAndCancelledCallsDoNotLogAndDisabledErrorsDoNotLog() = runBlocking {
        withErrors {
            val store = GlobalContext.get().get<ChatLogStore>()
            val before = store.toolStatistics().find { it.toolName == "test_edit" }?.calls ?: 0
            val success = generate("{\"edits\":[]}", execute = { listOf(UIMessagePart.Text("private result body")) })
            val cancelled = generate("{\"edits\":[]}", execute = { throw CancellationException("user cancelled") })
            assertFalse(store.recent(10000).filterIsInstance<ChatLogEntry.ToolFailure>().any { it.input?.callId in listOf(success, cancelled) })
            val json = store.exportCacheDiagnostics("fixture", 1)
            assertFalse(json.contains("private result body"))
            val totals = Json.decodeFromString<CacheDiagnosticExport>(json).toolStatistics
            assertEquals(before + 1, totals.single { it.toolName == "test_edit" }.calls)
        }
        withErrors(false) {
            val store = GlobalContext.get().get<ChatLogStore>()
            val before = store.toolStatistics()
            val id = generate("{\"edits\":[]}")
            assertEquals(before, store.toolStatistics())
            assertFalse(GlobalContext.get().get<ChatLogStore>().recent(10000).filterIsInstance<ChatLogEntry.ToolFailure>().any { it.input?.callId == id })
        }
    }
}
