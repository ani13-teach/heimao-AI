package me.rerere.ai.provider

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ReasoningTransportTest {
    @Test(timeout = 30_000)
    fun `Gemini and compatible OpenAI record thoughts and final message in both transports`() = runBlocking {
        for (google in listOf(false, true)) for (stream in listOf(false, true)) for (withThought in listOf(false, true)) {
            val records = CopyOnWriteArrayList<CacheRequestRecord>()
            val thought = if (withThought) "thinking" else ""
            val payload = if (google) {
                val part = if (withThought) """{"thought":true,"text":"$thought"},""" else ""
                """{"modelVersion":"real-gemini","responseId":"wire-response","candidates":[{"content":{"role":"model","parts":[$part{"text":"answer"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":6,"thoughtsTokenCount":21}}"""
            } else {
                """{"id":"wire-response","model":"real-gemini","choices":[{"message":{"role":"assistant","content":"answer","reasoning_content":"$thought"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":27,"completion_tokens_details":{"reasoning_tokens":21}}}"""
            }
            val type = if (stream) "text/event-stream" else "application/json"
            val wire = if (stream) "data: $payload\n\n" + if (google) "" else "data: [DONE]\n\n" else payload
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", type).header("x-request-id", "server-request")
                    .body(wire.toResponseBody(type.toMediaType())).build()
            }.build()
            try {
                val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session", records::add).also { it.captureReasoning = true }
                val params = TextGenerationParams(Model("custom-gemini", abilities = listOf(ModelAbility.REASONING), streamOutput = stream),
                    reasoningLevel = ReasoningLevel.AUTO, cacheDiagnostics = diagnostics)
                val messages = listOf(UIMessage.user("input"))
                val result = if (google) GoogleProvider(client).generateTextWithModelTransport(
                    ProviderSetting.Google(baseUrl = "https://relay.example/v1beta", apiKey = "opaquecredential123"), messages, params,
                ) else OpenAIProvider(client).generateTextWithModelTransport(
                    ProviderSetting.OpenAI(baseUrl = "https://relay.example/v1", apiKey = "opaquecredential123"), messages, params,
                )
                val label = "google=$google stream=$stream withThought=$withThought"
                assertEquals(label, 1, records.size)
                val record = records.single()
                val trace = requireNotNull(record.reasoning)
                assertEquals(label, CacheRequestOutcome.SUCCESS, record.outcome)
                assertEquals(label, "server-request", record.serverRequestId)
                assertEquals(label, listOf("real-gemini"), trace.responseModels)
                assertEquals(label, listOf("wire-response"), trace.responseIds)
                assertEquals(label, 21L, trace.thoughtTokens)
                assertEquals(label, thought.length.toLong(), trace.parsedReasoningChars)
                assertEquals(label, thought, result.last().parts.filterIsInstance<UIMessagePart.Reasoning>().joinToString("") { it.reasoning })
                assertTrue(label, trace.events.first().data.contains("answer"))
                if (google) assertTrue(label, trace.requestParameters.toString().contains("includeThoughts"))
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }
}
