package me.rerere.rikkahub.data.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class ToolValidationRecoveryInstrumentedTest {
    private val name = "mcp__tavily__tavily_search"
    private fun call(query: String? = null, toolName: String = name, arguments: JsonObject? = null) = buildJsonObject {
        put("functionCall", buildJsonObject {
            put("name", toolName)
            put("args", arguments ?: buildJsonObject { query?.let { put("query", it) } })
        })
    }
    private fun answer() = buildJsonObject { put("text", "搜索完成") }
    private fun response(parts: List<JsonObject>) = buildJsonObject {
        put("candidates", buildJsonArray { add(buildJsonObject {
            put("content", buildJsonObject { put("role", "model"); put("parts", JsonArray(parts)) })
            put("finishReason", "STOP")
        }) })
        put("usageMetadata", buildJsonObject {
            put("promptTokenCount", 100); put("candidatesTokenCount", 10); put("totalTokenCount", 110)
        })
    }.toString()

    private class FixtureServer(private val responses: List<String>) : AutoCloseable {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val requests = Collections.synchronizedList(mutableListOf<JsonObject>())
        @Volatile var failure: Throwable? = null
        private val worker = thread(name = "tool-validation-fixture", isDaemon = true) {
            try {
                for (response in responses) server.accept().use { socket ->
                    socket.soTimeout = 15_000
                    val input = socket.getInputStream()
                    val headers = StringBuilder()
                    while (!headers.endsWith("\r\n\r\n")) {
                        val next = input.read()
                        check(next >= 0 && headers.length < 64_000)
                        headers.append(next.toChar())
                    }
                    val length = Regex("(?im)^content-length: *(\\d+)").find(headers)?.groupValues?.get(1)?.toInt() ?: 0
                    val bytes = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val next = input.read(bytes, read, length - read)
                        check(next > 0); read += next
                    }
                    val body = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                    requests += body
                    val streaming = headers.contains("streamGenerateContent")
                    val payload = if (streaming) "data: $response\n\n" else response
                    val output = payload.toByteArray(Charsets.UTF_8)
                    val type = if (streaming) "text/event-stream" else "application/json"
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${output.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(output); flush()
                    }
                }
            } catch (error: Throwable) {
                if (!server.isClosed) failure = error
            }
        }
        override fun close() { server.close(); worker.join(2_000); failure?.let { throw AssertionError(it) } }
    }

    private suspend fun generate(
        server: FixtureServer,
        stream: Boolean,
        messages: List<UIMessage> = listOf(UIMessage.user("搜索测试")),
        executions: AtomicInteger,
        checkpoint: suspend (List<UIMessage>) -> Unit = {},
    ): List<UIMessage> {
        val provider = ProviderSetting.Google(baseUrl = "http://127.0.0.1:${server.port}")
        val model = Model(modelId = "gemini-fixture", abilities = listOf(ModelAbility.TOOL), streamOutput = stream)
        val configured = provider.copy(models = listOf(model))
        val assistant = Assistant(chatModelId = model.id, localTools = emptyList())
        val settings = Settings(providers = listOf(configured), autoCompressionThresholdTokens = 0, autoRetryEnabled = false)
        val conversation = Conversation(assistantId = assistant.id, messageNodes = messages.map { it.toMessageNode() })
        val tool = Tool(name, "test search", parameters = { InputSchema.Obj(buildJsonObject {
            put("query", buildJsonObject { put("type", "string") })
        }, listOf("query")) }, execute = {
            executions.incrementAndGet()
            listOf(UIMessagePart.Text("fixture-result"))
        })
        var latest = messages
        withTimeout(30_000) {
            GlobalContext.get().get<GenerationHandler>().generateText(
                settings = settings, model = model, messages = messages, assistant = assistant,
                tools = listOf(tool), sourceConversation = conversation,
                onContextBlocksCommitted = { _, _ -> }, onToolCheckpoint = checkpoint,
                onMessagesUpdated = { latest = it },
            ).collect()
        }
        return latest
    }

    @Test fun mixedCallsAreCorrectedOnceWithoutRepeatingHealthyCallsInBothTransports() = runBlocking {
        for (stream in listOf(true, false)) {
            val executions = AtomicInteger()
            FixtureServer(listOf(
                response(listOf(call(), call("private", "invalid tool name"), call("healthy"))),
                response(listOf(call("repaired"))), response(listOf(answer())),
            )).use { server ->
                val result = generate(server, stream, executions = executions)
                assertEquals(2, executions.get())
                assertTrue(result.last().toText().contains("搜索完成"))
                assertEquals(3, server.requests.size)
                val recovery = server.requests[1].toString()
                assertTrue(recovery.contains("客户端工具校验反馈"))
                assertFalse(recovery.contains("invalid tool name"))
                assertFalse(recovery.contains("private"))
                assertFalse(recovery.contains("\"args\":{}"))
                assertTrue(recovery.contains("healthy"))
                assertEquals(2, result.last().getTools().count { it.validationFailure != null })
                assertTrue(result.none { it.isSynthetic })
                val before = server.requests[1].getValue("contents").jsonArray
                val after = server.requests[2].getValue("contents").jsonArray
                assertEquals(before.toList(), after.take(before.size))
                assertEquals(server.requests[0]["tools"], server.requests[1]["tools"])
                assertEquals(server.requests[0]["systemInstruction"], server.requests[1]["systemInstruction"])
            }
        }
    }

    @Test fun repeatedInvalidCallsConcludeWithoutExecutingAnotherToolInBothTransports() = runBlocking {
        for (stream in listOf(true, false)) {
            val executions = AtomicInteger()
            FixtureServer(listOf(
                response(listOf(call(), call("healthy"))), response(listOf(call())), response(listOf(answer())),
            )).use { server ->
                val result = generate(server, stream, executions = executions)
                assertTrue(result.last().toText().contains("搜索完成"))
                assertEquals(3, server.requests.size)
                assertEquals(1, executions.get())
                val finalRequest = server.requests.last()
                assertTrue(finalRequest.toString().contains("工具纠错结束"))
                assertTrue(finalRequest.toString().contains("fixture-result"))
                assertEquals("NONE", finalRequest.getValue("toolConfig").jsonObject.getValue("functionCallingConfig").jsonObject.getValue("mode").jsonPrimitive.content)
                assertEquals(server.requests.first()["tools"], finalRequest["tools"])
                assertTrue(result.none { it.isSynthetic })
            }
        }
    }

    @Test fun changingErrorsReceiveThreeCorrectionRoundsThenConcludeInBothTransports() = runBlocking {
        for (stream in listOf(true, false)) {
            val executions = AtomicInteger()
            FixtureServer(listOf(
                response(listOf(call())),
                response(listOf(call(arguments = buildJsonObject { put("query", 5) }))),
                response(listOf(call(arguments = buildJsonObject { put("query", false) }))),
                response(listOf(call(arguments = buildJsonObject { put("query", JsonNull) }))),
                response(listOf(answer())),
            )).use { server ->
                val result = generate(server, stream, executions = executions)
                assertEquals(5, server.requests.size)
                assertEquals(0, executions.get())
                assertTrue(result.last().toText().contains("搜索完成"))
                assertTrue(server.requests.last().toString().contains("工具纠错结束"))
            }
        }
    }

    @Test fun providerIgnoringDisabledToolsGetsLocalConclusionWithoutSideEffects() = runBlocking {
        for (stream in listOf(true, false)) {
            val executions = AtomicInteger()
            FixtureServer(listOf(response(listOf(call())), response(listOf(call())), response(listOf(call("must-not-run"))))).use { server ->
                val result = generate(server, stream, executions = executions)
                assertEquals(0, executions.get())
                assertEquals(3, server.requests.size)
                assertTrue(result.last().toText().contains("本次查询未完成"))
                assertTrue(result.last().getTools().all { it.isExecuted })
            }
        }
    }

    @Test fun healthyConversationHasNoFeedbackAndExecutesNormally() = runBlocking {
        val executions = AtomicInteger()
        FixtureServer(listOf(response(listOf(call("healthy"))), response(listOf(answer())))).use { server ->
            generate(server, true, executions = executions)
            assertEquals(1, executions.get())
            assertFalse(server.requests.any { it.toString().contains("客户端工具校验反馈") })
        }
    }

    @Test fun persistedCheckpointResumesWithoutReplayingCompletedCalls() = runBlocking {
        val executions = AtomicInteger()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = java.io.File.createTempFile("tool-recovery-", ".json", context.cacheDir)
        try {
            FixtureServer(listOf(response(listOf(call(), call("healthy"))))).use { server ->
                val failure = runCatching {
                    generate(server, true, executions = executions, checkpoint = { messages ->
                        if (messages.last().getTools().all { it.isExecuted }) {
                            file.writeText(Json.encodeToString(messages))
                            throw CancellationException("simulated process stop after durable checkpoint")
                        }
                    })
                }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertEquals(1, executions.get())
            }
            val restored = Json.decodeFromString<List<UIMessage>>(file.readText())
            assertEquals(1, toolValidationRecoveryCount(restored))
            FixtureServer(listOf(response(listOf(call("repaired"))), response(listOf(answer())))).use { server ->
                generate(server, true, messages = restored, executions = executions)
                assertEquals(2, executions.get())
                assertTrue(server.requests.first().toString().contains("客户端工具校验反馈"))
            }
        } finally { file.delete() }
    }
}
