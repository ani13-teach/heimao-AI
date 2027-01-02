package me.rerere.ai.provider

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class StreamIdleTimeoutIntegrationTest {
    private val protocols = listOf("chat", "responses", "claude", "google")
    private val prompt = listOf(UIMessage.user("write a story"))
    private val params = TextGenerationParams(Model(modelId = "test", streamOutput = true))

    @Test fun `real SSE requests keep producing beyond three idle periods for every protocol`() = runBlocking {
        for (protocol in protocols) {
            withStreamServer { baseUrl, client, gateway ->
                gateway.body = { send ->
                    send(start(protocol))
                    repeat(24) { send(text(protocol, "x")); Thread.sleep(80) }
                    send("data: [DONE]\n\n")
                }
                val result = withTimeout(6_000) { generate(protocol, baseUrl, client, 500) {} }
                assertEquals(protocol, "x".repeat(24), result.last().toText())
                assertEquals(protocol, 1, gateway.requests.get())
            }
        }
    }

    @Test fun `real SSE comments do not keep a stalled partial response alive for any protocol`() = runBlocking {
        for (protocol in protocols) {
            withStreamServer { baseUrl, client, gateway ->
                gateway.body = { send ->
                    send(start(protocol) + text(protocol, "partial"))
                    while (true) { send(": heartbeat\n\n"); Thread.sleep(30) }
                }
                var received = prompt
                val error = runCatching { withTimeout(5_000) {
                    generate(protocol, baseUrl, client, 500) { received = it }
                } }.exceptionOrNull()
                assertTrue("$protocol: $error", error is GenerationIdleTimeoutException)
                assertEquals(protocol, "partial", received.last().toText())
                assertEquals(protocol, 1, gateway.requests.get())
            }
        }
    }

    @Test fun `real HTTP first output wait times out and closes the call for every protocol`() = runBlocking {
        for (protocol in protocols) {
            withStreamServer { baseUrl, client, gateway ->
                gateway.body = { send ->
                    while (true) { send(": heartbeat\n\n"); Thread.sleep(30) }
                }
                val error = runCatching { withTimeout(5_000) {
                    generate(protocol, baseUrl, client, 350) {}
                } }.exceptionOrNull()
                assertTrue("$protocol: $error", error is GenerationIdleTimeoutException)
                assertEquals(protocol, 1, gateway.requests.get())
                withTimeout(1_000) {
                    while (client.dispatcher.runningCallsCount() != 0) delay(10)
                }
                assertEquals(protocol, 0, client.dispatcher.runningCallsCount())
            }
        }
    }

    private suspend fun generate(
        protocol: String, baseUrl: String, client: OkHttpClient, idle: Long,
        update: suspend (List<UIMessage>) -> Unit,
    ): List<UIMessage> = when (protocol) {
        "chat", "responses" -> OpenAIProvider(client).generateTextWithModelTransport(
            ProviderSetting.OpenAI(baseUrl = baseUrl, useResponseApi = protocol == "responses"), prompt, params,
            idleTimeoutMillis = idle, retryPolicy = RetryPolicy(1, 5_000, 10), onUpdateMessages = update,
        )
        "claude" -> ClaudeProvider(client).generateTextWithModelTransport(
            ProviderSetting.Claude(baseUrl = baseUrl), prompt, params,
            idleTimeoutMillis = idle, retryPolicy = RetryPolicy(1, 5_000, 10), onUpdateMessages = update,
        )
        else -> GoogleProvider(client).generateTextWithModelTransport(
            ProviderSetting.Google(baseUrl = baseUrl), prompt, params,
            idleTimeoutMillis = idle, retryPolicy = RetryPolicy(1, 5_000, 10), onUpdateMessages = update,
        )
    }

    private fun start(protocol: String) = if (protocol == "claude")
        "event: content_block_start\ndata: {\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" else ""

    private fun text(protocol: String, value: String): String = when (protocol) {
        "chat" -> "data: {\"choices\":[{\"delta\":{\"content\":\"$value\"}}]}\n\n"
        "responses" -> "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"text\",\"delta\":\"$value\"}\n\n"
        "claude" -> "event: content_block_delta\ndata: {\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"$value\"}}\n\n"
        else -> "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"$value\"}]}}]}\n\n"
    }

    private suspend fun withStreamServer(block: suspend (String, OkHttpClient, StreamingGateway) -> Unit) {
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val gateway = StreamingGateway()
        try { block(gateway.baseUrl, client, gateway) } finally {
            gateway.close()
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    private class StreamingGateway : AutoCloseable {
        private val server = ServerSocket(0)
        private val ready = CountDownLatch(1)
        private var connection: Socket? = null
        val requests = AtomicInteger()
        val baseUrl = "http://127.0.0.1:${server.localPort}"
        var body: ((send: (String) -> Unit) -> Unit)? = null
            set(value) { field = value; ready.countDown() }
        private val worker = thread(isDaemon = true, name = "idle-timeout-test-gateway") {
            try {
                check(ready.await(5, TimeUnit.SECONDS))
                server.accept().use { socket ->
                    connection = socket
                    val reader = socket.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) {}
                    requests.incrementAndGet()
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                    body!! { value -> output.write(value.toByteArray()); output.flush() }
                }
            } catch (_: java.io.IOException) {
            } catch (_: InterruptedException) {
            }
        }
        override fun close() {
            server.close()
            connection?.close()
            worker.interrupt()
            worker.join(2_000)
            assertFalse("test gateway must stop", worker.isAlive)
        }
    }
}
