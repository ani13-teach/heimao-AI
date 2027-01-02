package me.rerere.rikkahub.data.ai

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import org.koin.core.context.GlobalContext

class PromptContextGenerationInstrumentedTest {
    @Test fun unchangedContextAndTimeKeepOneSnapshotAcrossTurnsAndReload() = runBlocking {
        runScenario(InjectionPosition.BOTTOM_OF_CHAT, changing = false)
    }

    @Test fun changedAndDisabledContextAppendUpdatesInTheRealGenerationPipeline() = runBlocking {
        runScenario(InjectionPosition.BOTTOM_OF_CHAT, changing = true)
    }

    @Test fun depthContextRetainsItsFirstPositionAcrossTurns() = runBlocking {
        runScenario(InjectionPosition.AT_DEPTH, changing = false)
    }

    @Test fun systemConfigurationChangesAppendSnapshotsWithoutChangingTheSystemPrefix() = runBlocking {
        runScenario(InjectionPosition.BOTTOM_OF_CHAT, changing = false, systemChanges = true)
    }

    @Test fun depthEnabledDuringConversationAppendsWithoutMovingExistingInput() = runBlocking {
        runScenario(InjectionPosition.AT_DEPTH, changing = false, lateEnable = true)
    }

    private suspend fun runScenario(position: InjectionPosition, changing: Boolean, systemChanges: Boolean = false, lateEnable: Boolean = false) {
        Gateway().use { gateway ->
            val model = Model(modelId = "cache-test", streamOutput = false)
            val injection = PromptInjection.ModeInjection(position = position, injectDepth = if (lateEnable) 4 else 2, content = "original injected rule")
            val assistant = Assistant(systemPrompt = "stable", enableMemory = false, enableChatImages = false,
                enableTimeReminder = true, localTools = emptyList(), modeInjectionIds = setOf(injection.id))
            val provider = ProviderSetting.OpenAI(baseUrl = gateway.baseUrl, models = listOf(model), useResponseApi = true)
            val conversationId = Uuid.random()
            var messages = listOf(UIMessage.user("earlier"), UIMessage.assistant("earlier answer"), UIMessage.user("first request"))
            repeat(3) { round ->
                val active = (!changing || round < 2) && (!lateEnable || round > 0)
                val content = if (changing && round == 1) "updated injected rule" else injection.content
                val reference = if (changing && round == 2) emptyList() else listOf(UIMessage.user(
                    if (changing && round == 1) "updated historical data" else "original historical data"))
                val settings = Settings(providers = listOf(provider), modeInjections = listOf(injection.copy(enabled = active, content = content)),
                    autoRetryEnabled = false, autoRetryResumeEnabled = false, autoCompressionThresholdTokens = 0)
                val conversation = Conversation(id = conversationId, assistantId = assistant.id, messageNodes = messages.map { MessageNode.of(it) })
                var committed = false
                var received = messages
                withTimeout(20000) {
                    GlobalContext.get().get<GenerationHandler>().generateText(
                        settings = settings, model = model, messages = messages, additionalContextMessages = reference,
                        assistant = if (systemChanges) assistant.copy(systemPrompt = "system configuration " + round +
                            "\nCurrent working directory: /workspace/project-" + round + "\nAGENTS rule " + round) else assistant,
                        sourceConversation = conversation,
                        inputTransformers = listOf(TimeReminderTransformer, PromptInjectionTransformer),
                        onContextBlocksCommitted = { originals, _ ->
                            assertTrue(originals.any { it.promptContextEvents.isNotEmpty() })
                            assertFalse(originals.any { it.isSynthetic })
                            committed = true
                        },
                        onMessagesUpdated = { received = it },
                    ).collect {}
                }
                assertTrue(committed)
                assertEquals("OK", received.last().toText())
                assertFalse(received.any { it.isSynthetic })
                assertTrue(received.any { it.promptContextEvents.isNotEmpty() })
                messages = JsonInstant.decodeFromString<List<UIMessage>>(JsonInstant.encodeToString(received)) + UIMessage.user("next request " + round)
            }
            assertEquals(3, gateway.bodies.size)
            gateway.bodies.zipWithNext().forEach { (before, after) ->
                val old = before.getValue("input").jsonArray
                assertEquals(old, JsonArray(after.getValue("input").jsonArray.take(old.size)))
                assertEquals(before["instructions"], after["instructions"])
            }
            val body = gateway.bodies.last().toString()
            assertEquals(1, Regex("original injected rule").findAll(body).count())
            assertEquals(1, Regex("original historical data").findAll(body).count())
            assertEquals(1, Regex("<time_reminder>").findAll(body).count())
            assertFalse(body.contains("promptContextEvents"))
            if (systemChanges) {
                assertTrue(body.contains("system configuration 2"))
                assertTrue(body.contains("/workspace/project-2"))
                assertTrue(body.contains("Earlier instructions and directory values are no longer active"))
            }
            if (changing) {
                assertTrue(body.contains("updated injected rule"))
                assertTrue(body.contains("no longer active"))
                assertTrue(body.contains("have been cleared"))
            }
        }
    }

    private class Gateway : AutoCloseable {
        private val server = ServerSocket(0)
        private val connections = CopyOnWriteArrayList<Socket>()
        private val workers = CopyOnWriteArrayList<Thread>()
        val bodies = CopyOnWriteArrayList<JsonObject>()
        val baseUrl = "http://127.0.0.1:" + server.localPort
        private val acceptor = thread(isDaemon = true, name = "prompt-context-gateway") {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    connections += socket
                    workers += thread(isDaemon = true) { serve(socket) }
                }
            } catch (_: IOException) { }
        }

        private fun serve(socket: Socket) {
            try {
                socket.use {
                    val input = socket.getInputStream()
                    val headers = StringBuilder()
                    while (!headers.endsWith("\r\n\r\n")) {
                        val byte = input.read()
                        if (byte < 0) return
                        headers.append(byte.toChar())
                    }
                    val length = headers.lines().first { it.startsWith("Content-Length:", true) }
                        .substringAfter(':').trim().toInt()
                    val bytes = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val count = input.read(bytes, read, length - read)
                        if (count < 0) return
                        read += count
                    }
                    bodies += JsonInstant.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                    val body = """{"id":"response","object":"response","model":"cache-test","status":"completed","output":[{"type":"message","id":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"OK","annotations":[]}]}],"usage":{"input_tokens":100,"output_tokens":1,"total_tokens":101,"input_tokens_details":{"cached_tokens":90}}}""".toByteArray()
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.size + "\r\nConnection: close\r\n\r\n").toByteArray())
                    output.write(body)
                    output.flush()
                }
            } catch (_: IOException) { }
        }

        override fun close() {
            server.close()
            connections.forEach { it.close() }
            acceptor.join(2000)
            workers.forEach { it.join(2000) }
            assertFalse(acceptor.isAlive)
            assertTrue(workers.none { it.isAlive })
        }
    }
}
