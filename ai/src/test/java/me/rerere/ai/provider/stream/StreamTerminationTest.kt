package me.rerere.ai.provider.stream

import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.claude.ClaudeStreamDecoder
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.google.GoogleStreamDecoder
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.testing.withFakeGateway
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class StreamTerminationTest {
    @Test
    fun `closing a partial stream is a retryable failure for every protocol`() {
        for ((decoder, partial, _) in cases()) {
            decoder.accept(partial)
            assertThrows(IOException::class.java) { decoder.onClosed() }
        }
    }

    @Test
    fun `closing an empty stream is a retryable failure for every protocol`() {
        cases().forEach { (decoder, _, _) ->
            assertThrows(IOException::class.java) { decoder.onClosed() }
        }
    }

    @Test
    fun `protocol termination markers allow a normal close`() {
        for ((decoder, partial, terminal) in cases()) {
            val chunks = decoder.accept(partial).chunks + decoder.accept(terminal).chunks + decoder.onClosed()
            assertEquals(1, chunks.count { it is StreamChunk.Finish })
            assertTrue(decoder.onClosed().isEmpty())
        }
    }

    @Test
    fun `premature http eof reaches collectors as a failure for every provider`() {
        val client = OkHttpClient()
        val params = TextGenerationParams(model = Model(modelId = "test"))
        val messages = listOf(UIMessage.user("hello"))
        val transports: List<Pair<String, suspend (String) -> Flow<StreamChunk>>> = listOf(
            "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n" to { url ->
                ChatCompletionsAPI(client, KeyRoulette.default()).streamText(ProviderSetting.OpenAI(baseUrl = url), messages, params)
            },
            "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m\",\"delta\":\"partial\"}\n\n" to { url ->
                ResponseAPI(client, KeyRoulette.default()).streamText(ProviderSetting.OpenAI(baseUrl = url), messages, params)
            },
            "event: content_block_delta\ndata: {\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n" to { url ->
                ClaudeProvider(client).streamText(ProviderSetting.Claude(baseUrl = url), messages, params)
            },
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"partial\"}]}}]}\n\n" to { url ->
                GoogleProvider(client).streamText(ProviderSetting.Google(baseUrl = url), messages, params)
            },
        )
        transports.forEach { (body, stream) ->
            withFakeGateway(200, "text/event-stream", body) { url ->
                assertThrows(IOException::class.java) { runBlocking { stream(url).toList() } }
            }
        }
    }

    private fun cases(): List<Triple<StreamChunkDecoder, SseEvent, SseEvent>> = listOf(
        Triple(
            ChatCompletionsStreamDecoder(),
            SseEvent(data = """{"choices":[{"delta":{"content":"partial"}}]}"""),
            SseEvent(data = """{"choices":[{"delta":{},"finish_reason":"stop"}]}"""),
        ),
        Triple(
            ResponseApiStreamDecoder(),
            SseEvent(data = """{"type":"response.output_text.delta","item_id":"m","delta":"partial"}"""),
            SseEvent(data = """{"type":"response.completed","response":{"id":"r","status":"completed"}}"""),
        ),
        Triple(
            ClaudeStreamDecoder(),
            SseEvent(event = "content_block_delta", data = """{"index":0,"delta":{"type":"text_delta","text":"partial"}}"""),
            SseEvent(event = "message_stop", data = """{"type":"message_stop"}"""),
        ),
        Triple(
            GoogleStreamDecoder("r", "test"),
            SseEvent(data = """{"candidates":[{"content":{"parts":[{"text":"partial"}]}}]}"""),
            SseEvent(data = """{"candidates":[{"finishReason":"STOP"}]}"""),
        ),
    )
}
