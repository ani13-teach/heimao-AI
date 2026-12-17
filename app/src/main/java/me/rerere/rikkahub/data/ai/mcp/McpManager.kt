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
import me.rerere.rikkahub.data.ai.codemode.codemodeMcpText
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.log.ChatLogStore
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
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
    }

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
        engine { preconfigured = okHttpClient.newBuilder().retryOnConnectionFailure(false).build() }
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
        val inputContext = currentCoroutineContext()[ToolCallInputContext]
        val input = (inputContext?.input ?: ToolCallInput(rawInput = args.toString())).copy(
            executedInput = normalizedArgs.toString(), serverId = serverId.toString(),
        )
        inputContext?.input = input
        val result = try {
            val config = settingsStore.settingsFlow.value.mcpServers.find { it.id == serverId }
            if (config?.commonOptions?.keyPool != null) keyPool.callTool(serverId, toolName, normalizedArgs)
            else sessionRegistry.callTool(serverId, toolName, normalizedArgs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            // 这里把异常吞成了文本返回，工具执行层看不到，所以单独记一笔。
            chatLogStore.recordToolFailure(
                toolName = toolName, error = e, input = input.copy(stage = ToolFailureStage.MCP_CONNECTION),
            )
            if (currentCoroutineContext()[CodemodeNestedCall] != null) throw e
            return listOf(UIMessagePart.Text("Failed to execute MCP tool: ${e.message ?: e.javaClass.name}"))
        } catch (e: Exception) {
            if (inputContext == null) chatLogStore.recordToolFailure(toolName, e, input)
            throw e
        }
        if (result.isError == true) {
            chatLogStore.recordToolFailure(
                toolName = toolName,
                error = IllegalStateException("MCP 工具返回错误（isError=true）"),
                input = input.copy(stage = ToolFailureStage.MCP_RESULT),
            )
        }
        if (currentCoroutineContext()[CodemodeNestedCall] != null) {
            codemodeMcpText(result, toolName)?.let { return it }
        }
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
