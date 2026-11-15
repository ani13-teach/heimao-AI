package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GoogleBaseUrlTest {
    @Test(timeout = 30_000)
    fun `base addresses and versioned addresses work for all request types`() = runBlocking {
        val completion = """{"candidates":[{"content":{"role":"model","parts":[{"text":"answer"}]},"finishReason":"STOP"}]}"""
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val stream = request.url.queryParameter("alt") == "sse"
            val type = if (stream) "text/event-stream" else "application/json"
            val body = when {
                request.method == "GET" -> """{"models":[{"name":"models/gemini-test","displayName":"Gemini Test","supportedGenerationMethods":["generateContent"]}]}"""
                stream -> "data: $completion\n\n"
                else -> completion
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Content-Type", type)
                .body(body.toResponseBody(type.toMediaType())).build()
        }.build()
        try {
            val provider = GoogleProvider(client)
            val params = TextGenerationParams(model = Model(modelId = "gemini-test"))
            val messages = listOf(UIMessage.user("hello"))
            val addresses = listOf(
                "https://relay.example" to "/v1beta",
                "https://relay.example/" to "/v1beta",
                "https://relay.example/v1beta" to "/v1beta",
                "https://relay.example/v1beta/" to "/v1beta",
                "https://relay.example/proxy" to "/proxy/v1beta",
                "https://relay.example/proxy/" to "/proxy/v1beta",
                "https://relay.example/proxy/v1beta" to "/proxy/v1beta",
                "https://relay.example/proxy/v1beta/" to "/proxy/v1beta",
                "https://relay.example/v1" to "/v1",
                "https://relay.example/v1alpha/" to "/v1alpha",
            )
            for ((baseUrl, prefix) in addresses) {
                val setting = ProviderSetting.Google(baseUrl = baseUrl, apiKey = "test-key")
                requests.clear()
                assertEquals("gemini-test", provider.listModels(setting).single().modelId)
                assertEquals("STOP", provider.generateText(setting, messages, params).finishReason)
                assertEquals("STOP", provider.streamText(setting, messages, params).toList().filterIsInstance<StreamChunk.Finish>().single().finishReason)
                assertEquals(baseUrl, listOf(
                    "$prefix/models?pageSize=100",
                    "$prefix/models/gemini-test:generateContent",
                    "$prefix/models/gemini-test:streamGenerateContent?alt=sse",
                ), requests.map { it.url.encodedPath + (it.url.encodedQuery?.let { query -> "?$query" } ?: "") })
                requests.forEach { assertEquals("test-key", it.header("x-goog-api-key")) }
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `HTTP errors from a base address keep their status code`() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("/v1beta/models/gemini-test:generateContent", chain.request().url.encodedPath)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(401).message("Unauthorized")
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        try {
            val error = assertThrows(HttpException::class.java) {
                runBlocking {
                    GoogleProvider(client).generateText(
                        ProviderSetting.Google(baseUrl = "https://relay.example", apiKey = "test-key"),
                        listOf(UIMessage.user("hello")),
                        TextGenerationParams(model = Model(modelId = "gemini-test")),
                    )
                }
            }
            assertEquals(401, error.status)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
