package me.rerere.ai.provider.providers

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class ToolContinuationCacheTest {
    private val model = Model(modelId = "gemini-test")

    private fun appendCalls(messages: List<UIMessage>, ids: List<String>, stream: Boolean): List<UIMessage> {
        val generated = if (stream) {
            val handler = StreamChunkHandler(model)
            ids.fold(messages) { current, id ->
                var next = handler.handle(current, StreamChunk.ToolCallStart(id, toolName = "search"))
                next = handler.handle(next, StreamChunk.ToolCallDelta(id, inputDelta = "{}"))
                handler.handle(next, StreamChunk.ToolCallEnd(id))
            }
        } else {
            messages.handleTextGenerationResult(TextGenerationResult(
                id = "response", model = model.modelId,
                message = UIMessage(role = MessageRole.ASSISTANT, parts = ids.map { id ->
                    UIMessagePart.Tool(toolCallId = id, toolName = "search", input = "{}")
                }),
            ), model)
        }
        return generated.dropLast(1) + generated.last().copy(parts = generated.last().parts.map { part ->
            if (part is UIMessagePart.Tool && !part.isExecuted) {
                part.copy(output = listOf(UIMessagePart.Text("result for ${part.toolCallId}")))
            } else part
        })
    }

    private fun wireMessages(messages: List<UIMessage>): List<JsonArray> {
        val client = OkHttpClient()
        val params = TextGenerationParams(model = model)
        val chatMethod = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest", List::class.java, TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val chat = chatMethod.invoke(
            ChatCompletionsAPI(client, KeyRoulette.default()), messages, params, ProviderSetting.OpenAI(), false,
        ) as JsonObject
        val googleMethod = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody", List::class.java, TextGenerationParams::class.java,
        ).apply { isAccessible = true }
        val google = googleMethod.invoke(GoogleProvider(client), messages, params) as JsonObject
        return listOf(chat.getValue("messages").jsonArray, google.getValue("contents").jsonArray)
    }

    @Test
    fun `later tool rounds preserve earlier wire messages and parallel calls after persistence`() {
        for (stream in listOf(true, false)) {
            val first = appendCalls(listOf(UIMessage.user("question")), listOf("a", "b"), stream)
            val firstTools = first.last().getTools()
            assertNotNull(firstTools.first().callGroupId)
            assertEquals(firstTools.first().callGroupId, firstTools.last().callGroupId)
            val firstWire = wireMessages(first)
            val restored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(first))
            val second = appendCalls(restored, listOf("c"), stream)
            assertNotEquals(firstTools.first().callGroupId, second.last().getTools().last().callGroupId)
            val secondWire = wireMessages(second)
            firstWire.zip(secondWire).forEach { (before, after) ->
                assertTrue(after.size > before.size)
                assertEquals(before.toList(), after.take(before.size))
            }
            val chat = secondWire.first()
            assertEquals(listOf("user", "assistant", "tool", "tool", "assistant", "tool"),
                chat.map { it.jsonObject.getValue("role").jsonPrimitive.content })
            assertEquals(listOf("a", "b"), chat[1].jsonObject.getValue("tool_calls").jsonArray.map {
                it.jsonObject.getValue("id").jsonPrimitive.content
            })
            assertFalse(chat.toString().contains("callGroupId"))
        }
    }

    @Test
    fun `new response stays separate from legacy tools without group ids`() {
        val legacy = UIMessagePart.Tool(
            toolCallId = "legacy", toolName = "search", input = "{}",
            output = listOf(UIMessagePart.Text("legacy result")),
        )
        val messages = listOf(UIMessage.user("question"), UIMessage.assistant("").copy(parts = listOf(legacy)))
        val before = wireMessages(messages)
        val after = wireMessages(appendCalls(messages, listOf("new"), stream = true))
        before.zip(after).forEach { (old, current) -> assertEquals(old.toList(), current.take(old.size)) }
        val decoded = Json.decodeFromString<UIMessagePart.Tool>(
            """{"toolCallId":"old","toolName":"search","input":"{}"}""",
        )
        assertNull(decoded.callGroupId)
    }
}
