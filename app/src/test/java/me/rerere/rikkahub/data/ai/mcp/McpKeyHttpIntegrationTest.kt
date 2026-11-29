package me.rerere.rikkahub.data.ai.mcp

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class McpKeyHttpIntegrationTest {
    @Test fun `real MCP HTTP sessions bind query keys and retry HTTP and protocol errors`() = runBlocking {
        val calls = CopyOnWriteArrayList<Pair<String, String?>>()
        val initializes = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp") { exchange ->
            val key = exchange.requestURI.rawQuery?.substringAfter("tavilyApiKey=") ?: exchange.requestHeaders.getFirst("X-API-Key") ?: "missing"
            if (exchange.requestMethod != "POST") {
                exchange.sendResponseHeaders(if (exchange.requestMethod == "DELETE") 200 else 405, -1)
                exchange.close()
                return@createContext
            }
            val request = Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject
            val method = request["method"]?.jsonPrimitive?.content
            if (method == "notifications/initialized") {
                exchange.sendResponseHeaders(202, -1)
                exchange.close()
                return@createContext
            }
            val id = request["id"] ?: JsonNull
            val result = when (method) {
                "initialize" -> {
                    initializes.add(key)
                    exchange.responseHeaders.add("Mcp-Session-Id", "session-$key")
                    """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"local","version":"1"}}"""
                }
                "tools/list" -> """{"tools":[{"name":"tavily_search","inputSchema":{"type":"object","properties":{}}}]}"""
                "tools/call" -> {
                    calls.add(key to exchange.requestHeaders.getFirst("Mcp-Session-Id"))
                    if (key == "key-2") {
                        val body = """{"error":"rate limit exceeded"}""".toByteArray()
                        exchange.responseHeaders.add("Retry-After", "120")
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(429, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                        exchange.close()
                        return@createContext
                    }
                    if (key == "key-3") """{"content":[{"type":"text","text":"invalid api key"}],"isError":true}"""
                    else """{"content":[{"type":"text","text":"ok"}],"isError":false}"""
                }
                else -> "{}"
            }
            val body = """{"jsonrpc":"2.0","id":$id,"result":$result}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        val http = HttpClient(OkHttp) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            install(SSE)
        }
        val factory = McpKeyClientFactory(http)
        val keys = (1..4).map { McpApiKey(name = "密钥 $it", secret = "key-$it") }
        val tool = Tool("tavily_search", ToolSchema())
        var config = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(name = "local",
            tools = listOf(McpTool(name = tool.name, inputSchema = tool.inputSchema.toInputSchema())),
            keyPool = McpKeyPoolConfig(keys = keys)), url = "http://127.0.0.1:${server.address.port}/mcp")
        val rotation = McpKeyRotation()
        var active = true
        val pool = McpKeySessionPool(rotation, { if (active) config else null }, factory::create, { _, _ -> }, { _, _ -> })
        try {
            val first = pool.callTool(config.id, "tavily_search", JsonObject(emptyMap()))
            assertFalse(first.isError == true)
            val retried = pool.callTool(config.id, "tavily_search", JsonObject(emptyMap()))
            assertFalse(retried.isError == true)
            assertEquals(listOf("key-1", "key-2", "key-3", "key-4"), calls.map { it.first })
            assertEquals(calls.map { "session-${it.first}" }, calls.map { it.second })
            assertEquals(McpApiKeyStatus.COOLING, rotation.runtime(config, keys[1]).status)
            assertTrue(rotation.runtime(config, keys[1]).retryAt > System.currentTimeMillis() + 100_000)
            assertEquals(McpApiKeyStatus.INVALID, rotation.runtime(config, keys[2]).status)
            pool.callTool(config.id, "tavily_search", JsonObject(emptyMap()))
            assertEquals(1, initializes.count { it == "key-1" })
            config = config.copy(commonOptions = config.commonOptions.copy(keyPool = config.commonOptions.keyPool!!.copy(
                placement = McpKeyPlacement.HEADER, parameterName = "X-API-Key", keys = listOf(McpApiKey(secret = "header-key")))))
            pool.reconcile()
            pool.callTool(config.id, "tavily_search", JsonObject(emptyMap()))
            assertEquals("header-key", calls.last().first)
        } finally {
            active = false
            pool.reconcile()
            http.close()
            server.stop(0)
        }
    }
}
