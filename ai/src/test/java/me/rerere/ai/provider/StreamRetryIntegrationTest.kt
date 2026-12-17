package me.rerere.ai.provider

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class StreamRetryIntegrationTest {
    private val prompt = listOf(UIMessage.user("Write a story"))
    private val params = TextGenerationParams(Model(modelId = "test", streamOutput = true))
    private val policy = RetryPolicy(1, 10_000, 3)
    private val protocols = listOf("chat", "responses", "claude", "google")

    @Test
    fun `malformed stream after visible output retries with the received draft`() = runBlocking {
        for (protocol in protocols) {
            withClient(protocol, listOf(text(protocol, "draft") + "data: {broken\n\n", success(protocol, " continued"))) { client, requests ->
                val updates = mutableListOf<List<UIMessage>>()
                val result = withTimeout(5_000) { generate(protocol, client) {
                    updates += it
                    delay(1)
                } }
                assertEquals(protocol, "draft continued", result.last().toText())
                assertEquals(protocol, 2, requests.size)
                assertTrue(protocol, requests[1].contains("draft"))
                assertTrue(protocol, requests[1].contains("remaining output"))
                val firstDraft = updates.indexOfFirst { it.last().toText() == "draft" }
                assertTrue(protocol, firstDraft >= 0)
                assertTrue(protocol, updates.drop(firstDraft).all { it.last().toText().startsWith("draft") })
            }
        }
    }

    @Test
    fun `server errors inside the stream retry even when followed by a done marker`() = runBlocking {
        for (protocol in protocols) {
            val error = when (protocol) {
                "responses" -> """{"type":"response.failed","response":{"error":{"message":"Overloaded"}}}"""
                else -> """{"type":"error","error":{"message":"Overloaded"}}"""
            }
            withClient(protocol, listOf(text(protocol, "draft") + "data: $error\n\ndata: [DONE]\n\n", success(protocol, " continued"))) { client, requests ->
                val result = withTimeout(5_000) { generate(protocol, client) {} }
                assertEquals(protocol, "draft continued", result.last().toText())
                assertEquals(protocol, 2, requests.size)
                assertTrue(protocol, requests[1].contains("draft"))
            }
        }
    }

    @Test
    fun `repeated server interruptions retain accumulated draft when retries run out`() = runBlocking {
        for (protocol in protocols) {
            val broken = text(protocol, "more") + "data: {broken\n\n"
            withClient(protocol, List(3) { broken }) { client, requests ->
                val updates = mutableListOf<List<UIMessage>>()
                val failure = runCatching { withTimeout(5_000) { generate(protocol, client) { updates += it } } }.exceptionOrNull()
                assertNotNull(protocol, failure)
                assertEquals(protocol, 3, requests.size)
                assertEquals(protocol, "moremoremore", updates.last().last().toText())
                assertTrue(protocol, requests.last().contains("moremore"))
            }
        }
    }

    @Test
    fun `closed transport retains the draft while reconnecting`() = runBlocking {
        for (protocol in protocols) {
            withClient(protocol, listOf(text(protocol, "draft"), success(protocol, " continued"))) { client, requests ->
                val result = withTimeout(5_000) { generate(protocol, client) {} }
                assertEquals(protocol, "draft continued", result.last().toText())
                assertEquals(protocol, 2, requests.size)
            }
        }
    }

    @Test
    fun `a gateway error page after a broken connection preserves the network failure and draft`() = runBlocking {
        for (protocol in protocols) {
            withClient(protocol, listOf(text(protocol, "draft"), "<html>Bad gateway</html>", success(protocol, " continued")), gatewayErrorOnSecondAttempt = true) { client, requests ->
                val result = withTimeout(5_000) { generate(protocol, client) {} }
                assertEquals(protocol, "draft continued", result.last().toText())
                assertEquals(protocol, 3, requests.size)
                assertTrue(protocol, requests[1].contains("draft"))
                assertTrue(protocol, requests[2].contains("draft"))
            }
        }
    }

    @Test
    fun `authentication failures stop retries without clearing the previous draft`() = runBlocking {
        for (protocol in protocols) {
            withClient(protocol, listOf(text(protocol, "draft"), "<html>Unauthorized</html>"), gatewayErrorOnSecondAttempt = true, gatewayStatus = 401) { client, requests ->
                val updates = mutableListOf<List<UIMessage>>()
                val failure = runCatching { withTimeout(5_000) { generate(protocol, client) { updates += it } } }.exceptionOrNull()
                assertTrue(protocol, failure is HttpException)
                assertEquals(protocol, 401, (failure as HttpException).status)
                assertEquals(protocol, 2, requests.size)
                assertEquals(protocol, "draft", updates.last().last().toText())
            }
        }
    }

    private suspend fun generate(protocol: String, client: OkHttpClient, update: suspend (List<UIMessage>) -> Unit): List<UIMessage> = when (protocol) {
        "chat", "responses" -> OpenAIProvider(client).generateTextWithModelTransport(
            ProviderSetting.OpenAI(baseUrl = "https://relay.example", useResponseApi = protocol == "responses"), prompt, params,
            retryPolicy = policy, resumeOnRetry = true, onUpdateMessages = update,
        )
        "claude" -> ClaudeProvider(client).generateTextWithModelTransport(
            ProviderSetting.Claude(baseUrl = "https://relay.example"), prompt, params,
            retryPolicy = policy, resumeOnRetry = true, onUpdateMessages = update,
        )
        else -> GoogleProvider(client).generateTextWithModelTransport(
            ProviderSetting.Google(baseUrl = "https://relay.example"), prompt, params,
            retryPolicy = policy, resumeOnRetry = true, onUpdateMessages = update,
        )
    }

    private fun text(protocol: String, value: String): String = when (protocol) {
        "chat" -> "data: {\"choices\":[{\"delta\":{\"content\":\"$value\"}}]}\n\n"
        "responses" -> "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"text\",\"delta\":\"$value\"}\n\n"
        "claude" -> "event: content_block_start\ndata: {\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
            "event: content_block_delta\ndata: {\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"$value\"}}\n\n"
        else -> "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"$value\"}]}}]}\n\n"
    }

    private fun success(protocol: String, value: String) = text(protocol, value) + "data: [DONE]\n\n"

    private suspend fun withClient(
        protocol: String,
        bodies: List<String>,
        gatewayErrorOnSecondAttempt: Boolean = false,
        gatewayStatus: Int = 200,
        block: suspend (OkHttpClient, List<String>) -> Unit,
    ) {
        val attempts = AtomicInteger()
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            requests += buffer.readUtf8()
            val attempt = attempts.getAndIncrement()
            val body = bodies.getOrNull(attempt) ?: throw IOException("Unexpected $protocol request")
            val mediaType = if (gatewayErrorOnSecondAttempt && attempt == 1) "text/html" else "text/event-stream"
            val status = if (gatewayErrorOnSecondAttempt && attempt == 1) gatewayStatus else 200
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Test response")
                .body(body.toResponseBody(mediaType.toMediaType())).build()
        }.build()
        try {
            block(client, requests)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
