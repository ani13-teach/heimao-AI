package me.rerere.rikkahub.data.ai

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.AggregateModel
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.asModel
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import org.koin.core.context.GlobalContext

class AggregateTimeoutGenerationInstrumentedTest {
    private val first = Model(modelId = "first", streamOutput = true)
    private val second = Model(modelId = "second", streamOutput = true)
    private val assistant = Assistant(enableMemory = false, enableChatImages = false, localTools = emptyList())
    private val prompt = listOf(UIMessage.user("write a sentence"))

    @Test fun normalOutputOutlivesThreeTimeoutPeriodsWithoutSwitching() = runBlocking {
        Gateway { _, send ->
            repeat(24) { send(text("x")); Thread.sleep(150) }
            send("data: [DONE]\n\n")
        }.use { gateway ->
            var received = prompt
            generate(gateway, onMessages = { received = it })
            assertEquals(listOf("first"), gateway.models.toList())
            assertEquals("x".repeat(24), received.last().toText())
            assertEquals(first.id, received.last().modelId)
        }
    }

    @Test fun stalledPartialReplySwitchesInTheRealGenerationPipelineAndSurvivesContextCommit() = runBlocking {
        Gateway { model, send ->
            if (model == "first") {
                send(text("half a "))
                while (true) { send(": heartbeat\n\n"); Thread.sleep(50) }
            } else {
                send(text("sentence") + "data: [DONE]\n\n")
            }
        }.use { gateway ->
            var received = prompt
            val commits = mutableListOf<List<UIMessage>>()
            generate(gateway, onMessages = { received = it }, onCommit = { commits += it })
            assertEquals(listOf("first", "second"), gateway.models.toList())
            assertEquals("half a sentence", received.last().toText())
            assertEquals(2, received.size)
            assertEquals(second.id, received.last().modelId)
            assertEquals("half a ", commits.last().last().toText())
            assertTrue(gateway.bodies.last().contains("half a "))
            assertTrue(gateway.bodies.last().contains("Return only the remaining output"))
            assertFalse(received.any { it.isSynthetic })
        }
    }

    @Test fun manualStopAfterOutputDoesNotCallTheNextModel() = runBlocking {
        Gateway { _, send ->
            send(text("partial"))
            while (true) { send(": heartbeat\n\n"); Thread.sleep(50) }
        }.use { gateway ->
            val visible = CompletableDeferred<Unit>()
            val job = launch { generate(gateway, onMessages = {
                if (it.last().toText() == "partial") visible.complete(Unit)
            }) }
            withTimeout(15_000) { visible.await() }
            job.cancelAndJoin()
            assertEquals(listOf("first"), gateway.models.toList())
        }
    }

    private suspend fun generate(
        gateway: Gateway,
        onMessages: suspend (List<UIMessage>) -> Unit,
        onCommit: suspend (List<UIMessage>) -> Unit = {},
    ) {
        val aggregate = AggregateModel(name = "test", modelIds = listOf(first.id, second.id))
        val settings = Settings(
            providers = listOf(ProviderSetting.OpenAI(baseUrl = gateway.baseUrl, models = listOf(first, second))),
            aggregateModels = listOf(aggregate), aggregateModelTimeoutSeconds = 1,
            autoRetryEnabled = false, autoRetryResumeEnabled = false, autoCompressionThresholdTokens = 0,
        )
        val conversation = Conversation(assistantId = assistant.id, messageNodes = prompt.map { MessageNode.of(it) })
        withTimeout(20_000) {
            GlobalContext.get().get<GenerationHandler>().generateText(
                settings = settings, model = aggregate.asModel(settings), messages = prompt,
                assistant = assistant, sourceConversation = conversation,
                onContextBlocksCommitted = { originals, _ -> onCommit(originals) },
                onMessagesUpdated = onMessages,
            ).collect {}
        }
    }

    private fun text(value: String) = "data: {\"choices\":[{\"delta\":{\"content\":\"$value\"}}]}\n\n"

    private class Gateway(val respond: (String, (String) -> Unit) -> Unit) : AutoCloseable {
        private val server = ServerSocket(0)
        private val connections = CopyOnWriteArrayList<Socket>()
        private val workers = CopyOnWriteArrayList<Thread>()
        val models = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<String>()
        val baseUrl = "http://127.0.0.1:${server.localPort}"
        private val acceptor = thread(isDaemon = true, name = "aggregate-timeout-gateway") {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    connections += socket
                    workers += thread(isDaemon = true) { serve(socket) }
                }
            } catch (_: IOException) {
            }
        }
        private fun serve(socket: Socket) {
            try {
                socket.use {
                    val input = socket.getInputStream().bufferedReader()
                    var length = 0
                    while (true) {
                        val line = input.readLine() ?: return
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
                    }
                    val chars = CharArray(length)
                    var read = 0
                    while (read < length) {
                        val count = input.read(chars, read, length - read)
                        if (count < 0) return
                        read += count
                    }
                    val body = String(chars)
                    val model = JsonInstant.parseToJsonElement(body).jsonObject.getValue("model").jsonPrimitive.content
                    models += model
                    bodies += body
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                    respond(model) { value -> output.write(value.toByteArray()); output.flush() }
                }
            } catch (_: IOException) {
            } catch (_: InterruptedException) {
            }
        }
        override fun close() {
            server.close()
            connections.forEach { it.close() }
            workers.forEach { it.interrupt() }
            acceptor.join(2_000)
            workers.forEach { it.join(2_000) }
            assertFalse(acceptor.isAlive)
            assertTrue(workers.none { it.isAlive })
        }
    }
}
