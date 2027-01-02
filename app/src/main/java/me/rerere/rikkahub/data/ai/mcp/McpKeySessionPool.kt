package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.datastore.DEFAULT_MCP_REQUEST_TIMEOUT_SECONDS
import me.rerere.rikkahub.data.log.McpIssue
import me.rerere.rikkahub.data.log.McpPhase
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal interface McpKeyClient {
    val sdkClient: Client? get() = null
    suspend fun connect(): List<Tool>
    suspend fun listTools(): List<Tool>
    suspend fun callTool(name: String, args: JsonObject, timeoutMillis: Long): CallToolResult
    suspend fun close()
}

/** 一个 lease 固定一条密钥；正在使用的连接只能在 lease 释放后关闭。 */
internal class McpKeySessionPool(
    private val rotation: McpKeyRotation,
    private val currentConfig: (Uuid) -> McpServerConfig?,
    private val createClient: (McpServerConfig) -> McpKeyClient,
    private val syncTools: suspend (McpServerConfig, List<Tool>) -> Unit,
    private val updateStatus: (Uuid, McpStatus) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val requestTimeoutMillis: () -> Long = { DEFAULT_MCP_REQUEST_TIMEOUT_SECONDS * 1_000L },
) {
    private class Entry(val serverId: Uuid, val keyId: Uuid, val fingerprint: String) {
        val mutex = Mutex()
        var client: McpKeyClient? = null
        var tools: List<Tool>? = null
        var leases: Int = 0
        var lastUsed: Long = 0
        var retired = false
    }

    private val cacheMutex = Mutex()
    private val permits = Semaphore(4)
    private val entries = mutableListOf<Entry>()

    private val clients = ConcurrentHashMap<Uuid, Client>()
    fun getClient(serverId: Uuid): Client? = clients[serverId]

    suspend fun reconcile() {
        val removed = cacheMutex.withLock {
            entries.forEach { entry ->
                val config = currentConfig(entry.serverId)
                val key = config?.commonOptions?.keyPool?.keys?.find { it.id == entry.keyId && it.enabled }
                if (config == null || key == null || config.keyPoolValidationError() != null || config.keyFingerprint(key) != entry.fingerprint) {
                    entry.retired = true
                }
            }
            collectIdle()
        }
        removed.forEach { closeQuietly(it) }
    }

    suspend fun trimIdle() {
        val removed = cacheMutex.withLock { collectIdle() }
        removed.forEach { closeQuietly(it) }
    }

    private fun collectIdle(): List<Entry> {
        val expired = entries.filter { it.leases == 0 && (it.retired || now() - it.lastUsed >= 300_000) }
        entries.removeAll(expired.toSet())
        return expired
    }

    suspend fun connect(serverId: Uuid, refreshTools: Boolean = false) {
        if (currentConfig(serverId) == null) return
        updateStatus(serverId, McpStatus.Connecting)
        try {
            execute(serverId, null, JsonObject(emptyMap()), refreshTools)
            if (currentConfig(serverId) != null) updateStatus(serverId, McpStatus.Connected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (currentConfig(serverId) != null) updateStatus(serverId, McpStatus.Error(e.message ?: "MCP 连接失败"))
        }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): CallToolResult =
        requireNotNull(execute(serverId, toolName, args))

    private suspend fun execute(serverId: Uuid, toolName: String?, args: JsonObject, refreshTools: Boolean = false): CallToolResult? {
        val trace = mcpTrace()
        val timeoutMillis = requestTimeoutMillis()
        return withMcpRequestTimeout(timeoutMillis) {
                permits.withPermit {
                    val tried = mutableSetOf<Uuid>()
                    var lastMessage: String? = null
                    repeat(3) {
                        val config = currentConfig(serverId) ?: throw McpClientUnavailableException("MCP 服务已关闭或删除")
                        config.keyPoolValidationError()?.let { throw McpClientUnavailableException(it) }
                        val key = (if (refreshTools && tried.isEmpty()) config.commonOptions.keyPool?.keys?.firstOrNull { it.enabled } else null)
                            ?: rotation.select(config, tried, advance = toolName != null)
                            ?: run {
                                if (tried.isEmpty() && nextRecovery(config) != null) {
                                    trace?.enter(McpPhase.COOLDOWN)
                                    trace?.issue = McpIssue.BLOCKED
                                }
                                throw McpClientUnavailableException(lastMessage ?: unavailableMessage(config))
                            }
                        trace?.beginAttempt()
                        tried.add(key.id)
                        val retryTool = config.commonOptions.tools.find { it.name == toolName }?.retryOnKeyFailure == true
                        var submitted = false
                        var retryFailure: McpKeyFailure? = null
                        var result: CallToolResult? = null
                        try {
                            withEntry(config, key) { entry ->
                                val client = entry.mutex.withLock {
                                    entry.client ?: createClient(config.forApiKey(key)).let { created ->
                                        try {
                                            trace?.enter(McpPhase.CONNECT)
                                            val tools = created.connect()
                                            val latest = requireCurrent(config, key)
                                            if (!refreshTools) validateTools(latest, tools)
                                            syncTools(latest, tools)
                                            entry.tools = tools
                                            entry.client = created
                                            created.sdkClient?.let { clients[config.id] = it }
                                            created
                                        } catch (e: Throwable) {
                                            withContext(NonCancellable) { runCatching { created.close() } }
                                            throw e
                                        }
                                    }
                                }
                                val latest = requireCurrent(config, key)
                                if (refreshTools) {
                                    val tools = client.listTools()
                                    syncTools(latest, tools)
                                    entry.tools = tools
                                } else if (entry.tools != null) {
                                    try { validateTools(latest, entry.tools!!) }
                                    catch (_: McpIncompatibleToolsException) {
                                        trace?.enter(McpPhase.INITIALIZE)
                                        val freshTools = client.listTools()
                                        validateTools(latest, freshTools)
                                        entry.tools = freshTools
                                    }
                                }
                                if (toolName != null) {
                                    trace?.enter(McpPhase.RESPONSE)
                                    submitted = true
                                    result = client.callTool(toolName, args, timeoutMillis)
                                    retryFailure = classifyMcpKeyFailure(requireNotNull(result), now(), toolName)
                                }
                            }
                            if (retryFailure == null) {
                                // 普通参数/业务错误不改变密钥的可用状态或成功次数。
                                recordIfCurrent(config, key, countCall = toolName != null && result?.let { !isMcpToolError(it, toolName) } == true)
                                if (currentConfig(serverId) != null) updateStatus(serverId, McpStatus.Connected)
                                return@withPermit result?.let { sanitizeResult(config, it, toolName.orEmpty()) }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            retryFailure = if (e is McpIncompatibleToolsException) {
                                McpKeyFailure(McpApiKeyStatus.INCOMPATIBLE, "工具列表不一致，请使用同一服务的密钥")
                            } else classifyMcpKeyFailure(e, now())
                            if (retryFailure == null) {
                                throw McpClientUnavailableException(config.redactKeyError(e.message ?: "MCP 请求失败"), timedOut = e.isMcpTimeout())
                            }
                        }
                        val failure = requireNotNull(retryFailure)
                        trace?.endAttempt(failure.issue())
                        recordIfCurrent(config, key, failure, countCall = toolName != null)
                        lastMessage = "${key.name.ifBlank { "密钥" }}：${failure.message}"
                        if (submitted && !retryTool) {
                            return@withPermit result?.let { sanitizeResult(config, it, toolName.orEmpty()) }
                                ?: throw McpClientUnavailableException(lastMessage)
                        }
                    }
                    throw McpClientUnavailableException("已尝试 3 条密钥。${lastMessage.orEmpty()}")
                }
        }
    }

    private suspend fun recordIfCurrent(config: McpServerConfig, key: McpApiKey, failure: McpKeyFailure? = null, countCall: Boolean) {
        val latest = currentConfig(config.id) ?: return
        val freshKey = latest.commonOptions.keyPool?.keys?.find { it.id == key.id } ?: return
        if (latest.keyPoolValidationError() == null && latest.keyFingerprint(freshKey) == config.keyFingerprint(key)) {
            rotation.record(latest, freshKey, failure, countCall) {
                val current = currentConfig(config.id)
                val currentKey = current?.commonOptions?.keyPool?.keys?.find { it.id == key.id }
                current != null && currentKey != null && current.keyPoolValidationError() == null &&
                    current.keyFingerprint(currentKey) == config.keyFingerprint(key)
            }
        }
    }

    private fun requireCurrent(config: McpServerConfig, key: McpApiKey): McpServerConfig {
        val latest = currentConfig(config.id) ?: throw McpClientUnavailableException("MCP 服务已关闭或删除")
        val freshKey = latest.commonOptions.keyPool?.keys?.find { it.id == key.id && it.enabled }
        if (freshKey == null || latest.keyPoolValidationError() != null || latest.keyFingerprint(freshKey) != config.keyFingerprint(key)) {
            throw McpClientUnavailableException("密钥设置已修改，请重新调用")
        }
        return latest
    }

    private suspend fun <T> withEntry(config: McpServerConfig, key: McpApiKey, block: suspend (Entry) -> T): T {
        val fingerprint = config.keyFingerprint(key)
        val toClose = mutableListOf<Entry>()
        val entry = cacheMutex.withLock {
            entries.filter { it.serverId == config.id && it.keyId == key.id && it.fingerprint != fingerprint }
                .forEach { it.retired = true }
            toClose.addAll(collectIdle())
            val found = entries.find { it.serverId == config.id && it.keyId == key.id && it.fingerprint == fingerprint && !it.retired }
            (found ?: Entry(config.id, key.id, fingerprint).also { created ->
                if (entries.size >= MCP_MAX_API_KEYS) {
                    entries.filter { it.leases == 0 }.minByOrNull { it.lastUsed }?.let { old ->
                        entries.remove(old)
                        toClose.add(old)
                    }
                }
                entries.add(created)
            }).also { it.leases++ }
        }
        return try {
            toClose.forEach { closeQuietly(it) }
            block(entry)
        } catch (e: Throwable) {
            cacheMutex.withLock { entry.retired = true }
            throw e
        } finally {
            withContext(NonCancellable) {
                val close = cacheMutex.withLock {
                    entry.leases--
                    entry.lastUsed = now()
                    if (entry.leases == 0 && entry.retired) entries.remove(entry) else false
                }
                if (close) closeQuietly(entry)
            }
        }
    }

    private suspend fun closeQuietly(entry: Entry) = withContext(NonCancellable) {
        entry.client?.sdkClient?.let { clients.remove(entry.serverId, it) }
        runCatching { entry.client?.close() }
        entry.client = null
    }

    private fun nextRecovery(config: McpServerConfig): Long? = config.commonOptions.keyPool?.keys.orEmpty()
        .filter { it.enabled }.map { rotation.runtime(config, it) }
        .filter { it.retryAt > now() && it.status in setOf(McpApiKeyStatus.COOLING, McpApiKeyStatus.QUOTA) }.minOfOrNull { it.retryAt }

    private fun unavailableMessage(config: McpServerConfig): String {
        val retryAt = nextRecovery(config)
        val recovery = retryAt?.let { "，最近恢复时间：" + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(it)) }.orEmpty()
        return "暂无可用密钥$recovery，请到密钥管理查看状态"
    }
}

internal class McpIncompatibleToolsException : IllegalStateException("MCP 工具列表不一致")

internal fun validateTools(config: McpServerConfig, tools: List<Tool>) {
    val stored = config.commonOptions.tools
    if (stored.isEmpty()) return
    val discovered = tools.associate { it.name to it.inputSchema.toInputSchema() }
    if (stored.map { it.name }.toSet() != discovered.keys ||
        stored.any { it.inputSchema != null && it.inputSchema != discovered[it.name] }) throw McpIncompatibleToolsException()
}

private fun sanitizeResult(config: McpServerConfig, result: CallToolResult, toolName: String): CallToolResult {
    if (!isMcpToolError(result, toolName)) return result
    fun sanitizeJson(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { sanitizeJson(it.value) })
        is JsonArray -> JsonArray(value.map { sanitizeJson(it) })
        is JsonPrimitive -> if (value.isString) JsonPrimitive(config.redactKeyError(value.content)) else value
    }
    return result.copy(
        content = result.content.map { if (it is TextContent) it.copy(text = config.redactKeyError(it.text)) else it },
        structuredContent = result.structuredContent?.let { sanitizeJson(it) as JsonObject },
        meta = result.meta?.let { sanitizeJson(it) as JsonObject },
    )
}
