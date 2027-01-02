package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.time.Duration.Companion.milliseconds

internal class McpKeyClientFactory(httpClient: HttpClient) {
    private val client = httpClient.config {
        HttpResponseValidator {
            validateResponse { response ->
                if (response.status.value in 400..499) {
                    throw McpKeyHttpException(response.status.value, response.headers["Retry-After"], response.bodyAsText())
                }
            }
        }
    }

    fun create(config: McpServerConfig): McpKeyClient {
        val sdk = Client(Implementation(name = config.commonOptions.name, version = "1.0"))
        val requestHeaders: HttpRequestBuilder.() -> Unit = {
            config.commonOptions.headers.forEach { (name, value) -> header(name, value) }
            if (config is McpServerConfig.SseTransportServer) {
                val base = config.url.toHttpUrl()
                base.queryParameterNames.forEach { name ->
                    url.parameters.remove(name)
                    base.queryParameterValues(name).forEach { value -> url.parameters.append(name, value.orEmpty()) }
                }
            }
        }
        val transport: AbstractTransport = when (config) {
            is McpServerConfig.SseTransportServer -> SseClientTransport(urlString = config.url, client = client, requestBuilder = requestHeaders)
            is McpServerConfig.StreamableHTTPServer -> StreamableHttpClientTransport(url = config.url, client = client, requestBuilder = requestHeaders)
        }
        return object : McpKeyClient {
            override val sdkClient: Client get() = sdk
            override suspend fun connect(): List<Tool> {
                sdk.connect(transport.timedStart())
                return sdk.listTools().tools
            }
            override suspend fun listTools(): List<Tool> = sdk.listTools().tools
            override suspend fun callTool(name: String, args: JsonObject, timeoutMillis: Long): CallToolResult = sdk.callTool(
                CallToolRequest(params = CallToolRequestParams(name = name, arguments = args)),
                RequestOptions(timeout = timeoutMillis.milliseconds),
            )
            override suspend fun close() { sdk.close() }
        }
    }
}
