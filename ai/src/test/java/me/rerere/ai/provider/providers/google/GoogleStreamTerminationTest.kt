package me.rerere.ai.provider.providers.google

import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class GoogleStreamTerminationTest {
    @Test
    fun `finish reason completes without done marker or connection close`() {
        for (reason in listOf("STOP", "MAX_TOKENS", "SAFETY", "MALFORMED_FUNCTION_CALL")) {
            val decoder = GoogleStreamDecoder("response", "gemini-test")
            val result = decoder.accept(SseEvent(data = """{"candidates":[{"finishReason":"$reason"}]}"""))

            assertTrue(reason, result.completed)
            assertEquals(reason, result.chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
            assertTrue(decoder.onClosed().isEmpty())
            assertTrue(decoder.accept(SseEvent(data = "[DONE]")).chunks.isEmpty())
        }
    }

    @Test
    fun `terminal event preserves final text and usage before finish`() {
        val result = GoogleStreamDecoder("response", "gemini-test").accept(SseEvent(data = TEXT_TERMINAL))

        assertTrue(result.completed)
        assertEquals("final text", result.chunks.filterIsInstance<StreamChunk.TextDelta>().single().text)
        val usage = result.chunks.filterIsInstance<StreamChunk.Usage>().single().usage
        assertEquals(12, usage.promptTokens)
        assertEquals(3, usage.completionTokens)
        assertEquals(15, usage.totalTokens)
        assertTrue(result.chunks.any { it is StreamChunk.TextEnd })
        assertTrue(result.chunks.last() is StreamChunk.Finish)
    }

    @Test
    fun `terminal event closes reasoning image and tools`() {
        val parts = listOf(
            """{"text":"thinking","thought":true}""" to StreamChunk.ReasoningEnd::class.java,
            """{"inlineData":{"mimeType":"image/png","data":"YWJj"}}""" to StreamChunk.ImageEnd::class.java,
            """{"functionCall":{"name":"search","args":{"query":"hello"}},"thoughtSignature":"signature"}""" to StreamChunk.ToolCallEnd::class.java,
        )
        for ((part, endType) in parts) {
            val result = GoogleStreamDecoder("response", "gemini-test").accept(SseEvent(
                data = """{"candidates":[{"content":{"parts":[$part]},"finishReason":"STOP"}]}""",
            ))
            assertTrue(result.completed)
            assertTrue(endType.name, result.chunks.any(endType::isInstance))
            assertTrue(result.chunks.last() is StreamChunk.Finish)
        }
    }

    @Test
    fun `text and usage without finish reason keep waiting`() {
        val decoder = GoogleStreamDecoder("response", "gemini-test")
        val result = decoder.accept(SseEvent(data = """{"candidates":[{"content":{"parts":[{"text":"partial"}]},"finishReason":null}],"usageMetadata":{"promptTokenCount":12}}"""))

        assertFalse(result.completed)
        assertFalse(result.chunks.any { it is StreamChunk.Finish })
    }

    @Test
    fun `provider completes and closes a connection held open after terminal event`() {
        withHeldOpenStream(TEXT_TERMINAL) { provider, setting, disconnected ->
            val chunks = runBlocking {
                withTimeout(5_000) {
                    provider.streamText(setting, listOf(UIMessage.user("hello")), params()).toList()
                }
            }
            assertEquals("final text", chunks.filterIsInstance<StreamChunk.TextDelta>().single().text)
            assertEquals(1, chunks.count { it is StreamChunk.Finish })
            assertEquals(15, chunks.filterIsInstance<StreamChunk.Usage>().single().usage.totalTokens)
            assertTrue("provider should close the HTTP connection", disconnected.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `cancelling a partial response closes the connection`() {
        withHeldOpenStream("""{"candidates":[{"content":{"parts":[{"text":"partial"}]}}]}""") { provider, setting, disconnected ->
            runBlocking {
                withTimeout(5_000) {
                    provider.streamText(setting, listOf(UIMessage.user("hello")), params()).first()
                }
            }
            assertTrue("cancellation should close the HTTP connection", disconnected.await(5, TimeUnit.SECONDS))
        }
    }

    private fun params() = TextGenerationParams(model = Model(modelId = "gemini-test"))

    private fun withHeldOpenStream(
        data: String,
        block: (GoogleProvider, ProviderSetting.Google, CountDownLatch) -> Unit,
    ) {
        val disconnected = CountDownLatch(1)
        val client = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
        ServerSocket(0).use { server ->
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val input = socket.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) {
                            val value = input.read()
                            check(value != -1)
                            head.append(value.toChar())
                        }
                        val contentLength = head.lines().firstOrNull {
                            it.startsWith("Content-Length:", ignoreCase = true)
                        }?.substringAfter(':')?.trim()?.toInt() ?: 0
                        input.readNBytes(contentLength)
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\ndata: $data\n\n".toByteArray())
                            flush()
                        }
                        if (input.read() == -1) disconnected.countDown()
                    }
                }
            }
            try {
                block(GoogleProvider(client), ProviderSetting.Google(baseUrl = "http://127.0.0.1:${server.localPort}"), disconnected)
            } finally {
                server.close()
                worker.join(1_000)
                client.dispatcher.executorService.shutdownNow()
                client.connectionPool.evictAll()
            }
        }
    }

    private companion object {
        const val TEXT_TERMINAL = """{"candidates":[{"content":{"parts":[{"text":"final text"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":12,"candidatesTokenCount":3,"totalTokenCount":15}}"""
    }
}
