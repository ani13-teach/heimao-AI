package me.rerere.ai.provider.providers.google

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.RetryPolicy
import me.rerere.ai.provider.generateTextWithModelTransport
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.isRetryableFailure
import me.rerere.ai.testing.withFakeGateway
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class GoogleStreamFailureTest {
    @Test
    fun `html errors preserve status and retry eligibility`() {
        val html = "<!DOCTYPE html>\n<!--[if lt IE 7]> <html class=\"no-js\">\n<title>Gateway error</title>"
        for (status in listOf(403, 429, 502, 504)) {
            withFailure(status, "text/html", html) { error ->
                assertEquals(status, error.status)
                assertTrue(error.message!!, error.message!!.contains("Gateway error"))
                assertEquals(status != 403, isRetryableFailure(error))
            }
        }
    }

    @Test
    fun `json errors retain original messages and status`() {
        val bodies = listOf(
            """{"error":{"code":400,"message":"Invalid function declaration"}}""" to "Invalid function declaration",
            """{"error":"Rate limit exceeded"}""" to "Rate limit exceeded",
            """{"message":"Upstream unavailable"}""" to "Upstream unavailable",
        )
        for ((body, message) in bodies) {
            withFailure(400, "application/json", body) { error ->
                assertEquals(400, error.status)
                assertEquals(message, error.message)
                assertFalse(isRetryableFailure(error))
            }
        }
    }

    @Test
    fun `empty plain text and malformed json errors remain http failures`() {
        val bodies = listOf(
            "text/plain" to "Service unavailable",
            "application/json" to "{broken response",
            "application/json" to "",
        )
        for ((type, body) in bodies) {
            withFailure(503, type, body) { error ->
                assertEquals(503, error.status)
                assertTrue(isRetryableFailure(error))
                if (body.isNotEmpty()) assertTrue(error.message!!, error.message!!.contains(body))
            }
        }
    }

    @Test
    fun `network failure keeps its original exception`() {
        val original = IOException("connection reset")
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false)
            .addInterceptor { throw original }.build()
        try {
            val error = assertThrows(IOException::class.java) {
                runBlocking {
                    withTimeout(5_000) {
                        GoogleProvider(client).streamText(
                            ProviderSetting.Google(baseUrl = "https://relay.example"),
                            listOf(UIMessage.user("search")),
                            TextGenerationParams(model = Model(modelId = "gemini-test")),
                        ).toList()
                    }
                }
            }
            assertEquals(original.message, error.message)
            assertTrue(isRetryableFailure(error))
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `tool continuation recovers from gateway errors without losing search results`() {
        val output = """{"results":[{"url":"https://example.com","content":"Search result"}]}"""
        val messages = listOf(UIMessage.user("Search"), UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(
                toolCallId = "search-call", toolName = "mcp__search__tavily_search",
                input = """{"query":"search"}""", output = listOf(UIMessagePart.Text(output)),
            )),
        ))
        val success = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Answer\"}]},\"finishReason\":\"STOP\"}]}\n\n"
        for (status in listOf(400, 429, 502)) {
            withFakeGateway(status, "text/html", "<!DOCTYPE html><html>Gateway error</html>") { failingUrl ->
                withFakeGateway(200, "text/event-stream", success) { successUrl ->
                    val attempts = AtomicInteger()
                    val requests = mutableListOf<String>()
                    val client = OkHttpClient.Builder().addInterceptor { chain ->
                        val request = chain.request()
                        val buffer = Buffer()
                        request.body!!.writeTo(buffer)
                        requests += buffer.readUtf8()
                        val target = if (attempts.incrementAndGet() == 1) failingUrl else successUrl
                        chain.proceed(request.newBuilder().url(target.toHttpUrl()).build())
                    }.build()
                    try {
                        val result = runCatching {
                            runBlocking {
                                withTimeout(5_000) {
                                    GoogleProvider(client).generateTextWithModelTransport(
                                        ProviderSetting.Google(baseUrl = failingUrl), messages,
                                        TextGenerationParams(model = Model(
                                            modelId = "gemini-test", streamOutput = true,
                                            abilities = listOf(ModelAbility.TOOL),
                                        )),
                                        retryPolicy = RetryPolicy(intervalMillis = 1, maxDurationMillis = 5_000, maxAttempts = 2),
                                    )
                                }
                            }
                        }
                        if (status == 400) {
                            assertEquals(400, (result.exceptionOrNull() as HttpException).status)
                            assertEquals(1, attempts.get())
                        } else {
                            assertEquals("Answer", result.getOrThrow().last().toText().trim())
                            assertEquals(2, attempts.get())
                            assertEquals(requests.first(), requests.last())
                            assertEquals(output, result.getOrThrow()[1].getTools().single().output
                                .filterIsInstance<UIMessagePart.Text>().single().text)
                        }
                        val response = json.parseToJsonElement(requests.first()).jsonObject
                            .getValue("contents").jsonArray.flatMap { message ->
                                message.jsonObject.getValue("parts").jsonArray
                            }.single { it.jsonObject.containsKey("functionResponse") }
                            .jsonObject.getValue("functionResponse").jsonObject
                        assertEquals(output, response.getValue("response").jsonObject.getValue("result").jsonPrimitive.content)
                    } finally {
                        client.dispatcher.executorService.shutdownNow()
                        client.connectionPool.evictAll()
                    }
                }
            }
        }
    }

    private fun withFailure(status: Int, contentType: String, body: String, check: (HttpException) -> Unit) {
        val client = OkHttpClient()
        try {
            withFakeGateway(status, contentType, body) { baseUrl ->
                val error = assertThrows(HttpException::class.java) {
                    runBlocking {
                        withTimeout(5_000) {
                            GoogleProvider(client).streamText(
                                ProviderSetting.Google(baseUrl = baseUrl),
                                listOf(UIMessage.user("search")),
                                TextGenerationParams(model = Model(modelId = "gemini-test")),
                            ).toList()
                        }
                    }
                }
                check(error)
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
