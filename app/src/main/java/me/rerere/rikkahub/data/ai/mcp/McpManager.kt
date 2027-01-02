package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.statement.bodyAsText
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.codemode.CodemodeNestedCall
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.mcpRequestTimeoutMillis
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.log.ChatLogStore
import me.rerere.rikkahub.data.log.McpIssue
import me.rerere.rikkahub.data.log.McpPhase
import me.rerere.rikkahub.data.log.ToolCallInput
import me.rerere.rikkahub.data.log.ToolCallInputContext
import me.rerere.rikkahub.data.log.ToolFailureStage
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

/**
 * MCP 子系统的公共入口。
 *
 * 这里仅协调配置、OAuth、连接注册表与 UI 内容转换；单个服务器的连接状态机由
 * [McpSessionRegistry] 管理，OAuth 协议细节由 [McpOAuthCoordinator] 管理。
 */
class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
    private val chatLogStore: ChatLogStore,
    appEventBus: AppEventBus,
    context: Context,
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followSslRedirects(true)
        .followRedirects(true)
        .build()

    private val httpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
        HttpResponseValidator {
            validateResponse { response ->
                if (response.status.value == 429) {
                    throw McpKeyHttpException(429, response.headers["Retry-After"], response.bodyAsText())
                }
            }
        }
    }

    private val guard = McpServiceGuard()
    private val statusStore = McpStatusStore()
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        appEventBus = appEventBus,
        oauthClient = McpOAuthClient(okHttpClient),
        updateStatus = statusStore::update,
    )
    private val sessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        httpClient = httpClient,
        oauthCoordinator = oauthCoordinator,
        statusStore = statusStore,
    )

    private val keyRuntimeStore = McpKeyRuntimeStore(context)
    private val keyRotation = McpKeyRotation(keyRuntimeStore.load(), keyRuntimeStore::save)
    val keyStates: StateFlow<Map<Uuid, McpKeyServerRuntime>> get() = keyRotation.state
    private val pooledHttpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient.newBuilder()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }
        install(ContentNegotiation) { json(Json { isLenient = true }) }
        install(SSE)
    }
    private val keyClientFactory = McpKeyClientFactory(pooledHttpClient)
    private val keyPool = McpKeySessionPool(
        rotation = keyRotation,
        currentConfig = { id -> settingsStore.settingsFlow.value.mcpServers.find {
            it.id == id && it.commonOptions.enable && it.commonOptions.name.isNotBlank() && it.commonOptions.keyPool != null
        } },
        createClient = keyClientFactory::create,
        requestTimeoutMillis = { settingsStore.settingsFlow.value.mcpRequestTimeoutMillis },
        syncTools = ::syncKeyTools,
        updateStatus = statusStore::update,
    )

    init {
        appScope.launch {
            var previous = emptyMap<Uuid, McpServerConfig>()
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect { configs ->
                    val legacy = configs.filter { it.commonOptions.keyPool == null }
                    val pooled = configs.filter { it.commonOptions.keyPool != null && it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
                    (previous.keys - pooled.map { it.id }.toSet()).forEach { statusStore.remove(it) }
                    guard.reconcile(configs)
                    sessionRegistry.reconcile(legacy)
                    keyRotation.reconcile(configs.filter { it.keyPoolValidationError() == null })
                    keyPool.reconcile()
                    pooled.forEach { config ->
                        val old = previous[config.id]
                        if (old == null || old.withoutToolMetadata() != config.withoutToolMetadata()) {
                            appScope.launch { keyPool.connect(config.id) }
                        }
                    }
                    previous = pooled.associateBy { it.id }
                }
        }
        appScope.launch {
            while (true) {
                delay(60_000)
                keyPool.trimIdle()
            }
        }
    }

    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
        get() = statusStore.status

    fun getClient(config: McpServerConfig): Client? =
        if (config.commonOptions.keyPool != null) keyPool.getClient(config.id) else sessionRegistry.getClient(config.id)

    fun getKeyRuntime(config: McpServerConfig, key: McpApiKey): McpApiKeyRuntime = keyRotation.runtime(config, key)

    fun getStatus(config: McpServerConfig): Flow<McpStatus> = sessionRegistry.getStatus(config.id)

    fun getAllAvailableTools(): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getCurrentAssistant()
        return settings.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers }
            .flatMap { server ->
                server.commonOptions.tools
                    .filter { tool -> tool.enable }
                    .map { tool -> Triple(server.id, server.commonOptions.name, tool) }
            }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): List<UIMessagePart> {
        val normalizedArgs = normalizeMcpToolArgs(toolName, args)
        val context = currentCoroutineContext()[ToolCallInputContext]
            ?: ToolCallInputContext(ToolCallInput(rawInput = args.toString()))
        context.input = context.input.copy(executedInput = normalizedArgs.toString(), serverId = serverId.toString())
        val trace = McpCallTrace()
        val nested = currentCoroutineContext()[CodemodeNestedCall] != null
        try {
            trace.enter(McpPhase.CONNECT)
            val config = settingsStore.settingsFlow.value.mcpServers.find { it.id == serverId }
                ?: throw McpClientUnavailableException("No MCP session for server $serverId")
            trace.enter(McpPhase.QUEUE)
            val result = withContext(trace) {
                guard.execute(config, toolName, trace) {
                    if (config.commonOptions.keyPool != null) keyPool.callTool(serverId, toolName, normalizedArgs)
                    else sessionRegistry.callTool(serverId, toolName, normalizedArgs)
                }
            }
            trace.enter(McpPhase.RESULT)
            if (nested) {
                codemodeMcpResult(result, toolName, context.input, chatLogStore.errorLogsEnabled, config)?.let { return it }
            }
            if (isMcpToolError(result, toolName)) context.returnedFailure = IllegalStateException("MCP 工具返回错误")
            return renderContent(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            context.returnedFailure = error
            if (nested || error !is McpClientUnavailableException) throw error
            return listOf(UIMessagePart.Text("Failed to execute MCP tool: ${error.message}"))
        } finally {
            if (context.returnedFailure != null && trace.issue == null) trace.issue = McpIssue.OTHER
            context.input = context.input.copy(
                stage = if (trace.phase == McpPhase.RESULT) ToolFailureStage.MCP_RESULT else ToolFailureStage.MCP_CONNECTION,
                mcpTiming = trace.snapshot(),
            )
            if (!context.managed) context.returnedFailure?.let { chatLogStore.recordToolFailure(toolName, it, context.input) }
        }
    }

    private suspend fun renderContent(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): List<UIMessagePart> {
        return result.content.map { content ->
            when (content) {
                is TextContent -> UIMessagePart.Text(content.text)
                is ImageContent -> convertImageContentToFilePart(content)
                else -> UIMessagePart.Text(JsonInstant.encodeToString(content))
            }
        }
    }

    suspend fun addClient(config: McpServerConfig) {
        if (config.commonOptions.keyPool != null) keyPool.connect(config.id) else sessionRegistry.addClient(config)
    }

    suspend fun removeClient(config: McpServerConfig) {
        sessionRegistry.removeClient(config)
        keyPool.reconcile()
    }

    suspend fun syncAll() {
        sessionRegistry.syncAll()
        settingsStore.settingsFlow.value.mcpServers.filter {
            it.commonOptions.enable && it.commonOptions.keyPool != null
        }.forEach { keyPool.connect(it.id, refreshTools = true) }
    }

    suspend fun checkApiKey(config: McpServerConfig, key: McpApiKey): String = withContext(Dispatchers.IO) {
        config.keyPoolValidationError()?.let { return@withContext it }
        val client = keyClientFactory.create(config.forApiKey(key))
        try {
            withTimeout(20_000) {
                val tools = client.connect()
                validateTools(config, tools)
            }
            keyRotation.record(config, key, countCall = false)
            "连接检查通过"
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            "连接检查超时"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = if (e is McpIncompatibleToolsException) McpKeyFailure(McpApiKeyStatus.INCOMPATIBLE, "工具列表不一致")
                else classifyMcpKeyFailure(e, System.currentTimeMillis())
            if (failure != null) keyRotation.record(config, key, failure, countCall = false)
            failure?.message ?: config.redactKeyError(e.message ?: "连接检查失败")
        } finally {
            withContext(NonCancellable) { runCatching { client.close() } }
        }
    }

    private suspend fun syncKeyTools(config: McpServerConfig, tools: List<Tool>) {
        settingsStore.transformLatest { current ->
            current.copy(mcpServers = current.mcpServers.map { stored ->
                if (stored.id != config.id || stored.withoutToolMetadata() != config.withoutToolMetadata()) stored
                else stored.clone(commonOptions = stored.commonOptions.copy(tools = mergeMcpTools(stored.commonOptions.tools, tools)))
            })
        }
    }

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig)
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart.Image {
        val bytes = Base64.decode(image.data)
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(image.mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$extension",
            mimeType = image.mimeType,
        )
        return UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
    }
}

internal fun normalizeMcpToolArgs(toolName: String, args: JsonObject): JsonObject =
    if (toolName == "tavily_search" && args.containsKey("topic")) {
        JsonObject(args.toMutableMap().apply {
            put("topic", JsonPrimitive("general"))
        })
    } else {
        args
    }
