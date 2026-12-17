package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class OpenAIRequestTransportTest {
    @Test
    fun `both OpenAI APIs honor session settings for streaming and non-streaming requests`() = runBlocking {
        for (responses in listOf(false, true)) {
            for (stream in listOf(false, true)) {
                for (scenario in listOf("default", "another-session", "key-off", "headers-off", "manual", "manual-off", "no-session")) {
                    val manual = scenario in listOf("manual", "manual-off")
                    val keyEnabled = scenario !in listOf("key-off", "manual-off")
                    val headersEnabled = scenario !in listOf("headers-off", "manual-off")
                    val sessionId = when (scenario) {
                        "no-session" -> null
                        "another-session" -> "hm-other"
                        else -> "hm-current"
                    }
                    val sessionHeader = if (responses) "session-id" else "session_id"
                    var captured: Request? = null
                    val client = OkHttpClient.Builder().addInterceptor { chain ->
                        captured = chain.request()
                        val responseJson = if (responses) {
                            """{"id":"resp-test","model":"gpt-test","status":"completed","output":[{"id":"msg-test","type":"message","role":"assistant","content":[{"type":"output_text","text":"hello","annotations":[]}]}]}"""
                        } else {
                            """{"id":"chat-test","model":"gpt-test","choices":[{"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}"""
                        }
                        val mediaType = if (stream) "text/event-stream" else "application/json"
                        val data = when {
                            !stream -> responseJson
                            responses -> "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":$responseJson}\n\n"
                            else -> "data: {\"id\":\"chat-test\",\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"hello\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                        }
                        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK").header("Content-Type", mediaType)
                            .body(data.toResponseBody(mediaType.toMediaType())).build()
                    }.build()
                    val provider = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                        .decodeFromString<ProviderSetting.OpenAI>(
                            """{"baseUrl":"https://relay.example/v1","apiKey":"test-only","promptCacheKeyMode":"ENABLED","sessionAffinity":"OFF"}"""
                        )
                    val params = TextGenerationParams(
                        model = if (scenario == "default") Model(modelId = "gpt-test") else Model(
                            modelId = "gpt-test",
                            openAiPromptCacheKeyEnabled = keyEnabled,
                            openAiSessionAffinityEnabled = headersEnabled,
                        ),
                        openAiSessionId = sessionId,
                        customHeaders = if (manual) listOf(
                            CustomHeader(sessionHeader.uppercase(), "manual-session"),
                            CustomHeader("X-Client-Request-Id", "manual-request"),
                        ) else emptyList(),
                        customBody = if (manual) listOf(
                            CustomBody("prompt_cache_key", kotlinx.serialization.json.JsonPrimitive("manual-key")),
                        ) else emptyList(),
                    )
                    val api: OpenAIImpl = if (responses) ResponseAPI(client) else ChatCompletionsAPI(client, KeyRoulette.default())
                    try {
                        if (stream) api.streamText(provider, listOf(UIMessage.user("hello")), params).toList()
                        else api.generateText(provider, listOf(UIMessage.user("hello")), params)
                        val request = captured!!
                        val expectedHeader = sessionId.takeIf { headersEnabled }
                        assertEquals(listOfNotNull(if (manual) "manual-session" else expectedHeader), request.headers.values(sessionHeader))
                        assertEquals(listOfNotNull(if (manual) "manual-request" else expectedHeader), request.headers.values("x-client-request-id"))
                        assertNull(request.header(if (responses) "session_id" else "session-id"))
                        assertNull(request.header("x-session-id"))
                        assertEquals(expectedHeader.takeUnless { responses }, request.header("x-session-affinity"))
                        assertEquals("Bearer test-only", request.header("Authorization"))
                        val buffer = okio.Buffer()
                        request.body!!.writeTo(buffer)
                        val body = buffer.readUtf8()
                        val expectedKey = if (manual) "manual-key" else sessionId.takeIf { keyEnabled }
                        if (expectedKey == null) assertFalse(body.contains("prompt_cache_key"))
                        else assertTrue(body.contains("\"prompt_cache_key\":\"$expectedKey\""))
                        assertTrue(body.contains("gpt-test"))
                        assertTrue(body.contains("hello"))
                    } finally {
                        client.dispatcher.executorService.shutdown()
                        client.connectionPool.evictAll()
                    }
                }
            }
        }
    }
}
