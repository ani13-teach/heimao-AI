package me.rerere.rikkahub.data.ai.mcp

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class McpKeySseIntegrationTest {
    @Test fun `SSE endpoint messages retain selected query key and reuse separate sessions`() = runBlocking {
        val streams = ConcurrentHashMap<String, OutputStream>()
        val messages = CopyOnWriteArrayList<Pair<String, String?>>()
        val calls = CopyOnWriteArrayList<String>()
        val executor = Executors.newCachedThreadPool { runnable -> Thread(runnable).apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        fun params(query: String?) = query.orEmpty().split('&').filter { it.contains('=') }.associate {
            val (name, value) = it.split('=', limit = 2)
            URLDecoder.decode(name, "UTF-8") to URLDecoder.decode(value, "UTF-8")
        }
        server.createContext("/sse") { exchange ->
            val key = params(exchange.requestURI.rawQuery)["tavilyApiKey"] ?: "missing"
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.responseHeaders.add("Cache-Control", "no-cache")
            exchange.sendResponseHeaders(200, 0)
            val stream = exchange.responseBody
            streams[key] = stream
            stream.write("event: endpoint\ndata: /messages?sessionId=$key\n\n".toByteArray())
            stream.flush()
        }
        server.createContext("/messages") { exchange ->
            val query = params(exchange.requestURI.rawQuery)
            val session = query["sessionId"] ?: "missing"
            val key = query["tavilyApiKey"]
            messages.add(session to key)
            if (key != session) {
                exchange.sendResponseHeaders(401, -1)
                exchange.close()
                return@createContext
            }
            val request = Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject
            val method = request["method"]?.jsonPrimitive?.content
            val result = when (method) {
                "initialize" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"local","version":"1"}}"""
                "tools/list" -> """{"tools":[{"name":"tavily_search","inputSchema":{"type":"object","properties":{}}}]}"""
                "tools/call" -> {
                    calls.add(session)
                    """{"content":[{"type":"text","text":"ok"}],"isError":false}"""
                }
                else -> null
            }
            exchange.sendResponseHeaders(202, -1)
            exchange.close()
            if (result != null) {
                val id = request.getValue("id")
                val stream = streams.getValue(session)
                synchronized(stream) {
                    stream.write("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":$result}\n\n".toByteArray())
                    stream.flush()
                }
            }
        }
        server.start()
        val http = HttpClient(OkHttp) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            install(SSE)
        }
        val factory = McpKeyClientFactory(http)
        val config = McpServerConfig.SseTransportServer(commonOptions = McpCommonOptions(name = "sse",
            keyPool = McpKeyPoolConfig(keys = listOf(McpApiKey(secret = "first"), McpApiKey(secret = "second")))),
            url = "http://127.0.0.1:${server.address.port}/sse")
        var active = true
        val pool = McpKeySessionPool(McpKeyRotation(), { if (active) config else null }, factory::create, { _, _ -> }, { _, _ -> }, requestTimeoutMillis = { 5000 })
        try {
            repeat(3) { assertFalse(pool.callTool(config.id, "tavily_search", JsonObject(emptyMap())).isError == true) }
            assertEquals(listOf("first", "second", "first"), calls)
            assertTrue(messages.all { it.first == it.second })
            assertEquals(2, streams.size)
        } finally {
            active = false
            pool.reconcile()
            streams.values.forEach { runCatching { it.close() } }
            http.close()
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
