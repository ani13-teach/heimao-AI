package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.plugins.ResponseException
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

@Serializable
enum class McpApiKeyStatus { UNCHECKED, AVAILABLE, COOLING, INVALID, QUOTA, INCOMPATIBLE }

@Serializable
data class McpApiKeyRuntime(
    val fingerprint: String = "",
    val status: McpApiKeyStatus = McpApiKeyStatus.UNCHECKED,
    val retryAt: Long = 0,
    val successes: Long = 0,
    val failures: Long = 0,
    val lastError: String? = null,
    val consecutiveFreeLimits: Int = 0,
) {
    fun effectiveStatus(now: Long): McpApiKeyStatus =
        if ((status == McpApiKeyStatus.COOLING || (status == McpApiKeyStatus.QUOTA && retryAt > 0)) && retryAt <= now) McpApiKeyStatus.UNCHECKED else status

    fun canUse(now: Long): Boolean = effectiveStatus(now) in setOf(McpApiKeyStatus.UNCHECKED, McpApiKeyStatus.AVAILABLE)
}

@Serializable
data class McpKeyServerRuntime(
    val lastKeyId: Uuid? = null,
    val keys: Map<Uuid, McpApiKeyRuntime> = emptyMap(),
)

/** 只持久化摘要和状态，不保存密钥、地址或请求头。 */
internal class McpKeyRotation(
    initial: Map<Uuid, McpKeyServerRuntime> = emptyMap(),
    private val persist: suspend (Map<Uuid, McpKeyServerRuntime>) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(initial)
    val state = mutableState.asStateFlow()

    fun runtime(config: McpServerConfig, key: McpApiKey): McpApiKeyRuntime {
        val saved = state.value[config.id]?.keys?.get(key.id)
        val fingerprint = config.keyFingerprint(key)
        return saved?.takeIf { it.fingerprint == fingerprint } ?: McpApiKeyRuntime(fingerprint = fingerprint)
    }

    suspend fun select(config: McpServerConfig, excluded: Set<Uuid> = emptySet(), advance: Boolean = true): McpApiKey? = mutex.withLock {
        val pool = config.commonOptions.keyPool ?: return@withLock null
        val lastId = state.value[config.id]?.lastKeyId
        val start = if (pool.mode == McpKeyRotationMode.ROUND_ROBIN && pool.keys.isNotEmpty()) {
            (pool.keys.indexOfFirst { it.id == lastId } + 1) % pool.keys.size
        } else 0
        val key = pool.keys.indices.asSequence().map { pool.keys[(start + it) % pool.keys.size] }
            .firstOrNull { it.enabled && it.id !in excluded && runtime(config, it).canUse(now()) }
        if (key != null && advance) {
            val server = state.value[config.id] ?: McpKeyServerRuntime()
            publish(state.value + (config.id to server.copy(lastKeyId = key.id)))
        }
        key
    }

    suspend fun record(config: McpServerConfig, key: McpApiKey, failure: McpKeyFailure? = null, countCall: Boolean = true,
        shouldRecord: () -> Boolean = { true }) = mutex.withLock {
        if (!shouldRecord()) return@withLock
        val server = state.value[config.id] ?: McpKeyServerRuntime()
        val old = runtime(config, key)
        val next = if (failure == null) old.copy(status = McpApiKeyStatus.AVAILABLE, retryAt = 0,
            successes = old.successes + if (countCall) 1 else 0, lastError = null, consecutiveFreeLimits = 0)
        else old.copy(status = failure.status, retryAt = failure.recoveryTime(now(), old.consecutiveFreeLimits),
            consecutiveFreeLimits = if (failure.freeTier) (old.consecutiveFreeLimits + 1).coerceAtMost(4) else 0,
            failures = old.failures + if (countCall) 1 else 0, lastError = failure.message)
        publish(state.value + (config.id to server.copy(keys = server.keys + (key.id to next))))
    }

    suspend fun reconcile(configs: List<McpServerConfig>) = mutex.withLock {
        val active = configs.filter { it.commonOptions.keyPool != null }.associateBy { it.id }
        val next = state.value.filterKeys { it in active }.mapValues { (id, server) ->
            val config = active.getValue(id)
            val keys = config.commonOptions.keyPool!!.keys.associateBy { it.id }
            server.copy(keys = server.keys.filter { (keyId, value) ->
                keys[keyId]?.let { config.keyFingerprint(it) == value.fingerprint } == true
            })
        }
        if (next != state.value) publish(next)
    }

    private suspend fun publish(next: Map<Uuid, McpKeyServerRuntime>) = withContext(NonCancellable) {
        persist(next)
        mutableState.value = next
    }
}

internal data class McpKeyFailure(
    val status: McpApiKeyStatus,
    val message: String,
    val retryAt: Long = 0,
    val freeTier: Boolean = false,
    val explicitRecovery: Boolean = false,
) {
    fun recoveryTime(now: Long, consecutive: Int): Long =
        if (freeTier && !explicitRecovery) now + (60_000L shl consecutive.coerceIn(0, 4)) else retryAt
}

internal class McpKeyHttpException(val status: Int, val retryAfter: String?, val responseText: String) :
    Exception("MCP HTTP $status")

internal fun retryAfterMillis(value: String?, now: Long): Long? {
    if (value == null) return null
    value.trim().toLongOrNull()?.takeIf { it >= 0 }?.let {
        return now + it.coerceAtMost(31_536_000) * 1000
    }
    return runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli().coerceAtLeast(now) }.getOrNull()
}

internal fun classifyMcpKeyFailure(error: Throwable, now: Long): McpKeyFailure? {
    val causes = generateSequence(error) { it.cause }.take(12).toList()
    val http = causes.filterIsInstance<McpKeyHttpException>().firstOrNull()
    val response = causes.filterIsInstance<ResponseException>().firstOrNull()?.response
    val status = http?.status ?: response?.status?.value
        ?: causes.filterIsInstance<StreamableHttpError>().firstOrNull()?.code
    val text = http?.responseText ?: causes.joinToString(" ") { it.message.orEmpty() }
    return classifyMcpKeyFailureText(text, now, status, http?.retryAfter ?: response?.headers?.get("Retry-After"))
}

internal fun classifyMcpKeyFailure(result: CallToolResult, now: Long, toolName: String = ""): McpKeyFailure? {
    tavilyToolError(result, toolName)?.let {
        return classifyMcpKeyFailureText(it.reason, now, it.status)
    }
    if (result.isError != true) return null
    val texts = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
    val structured = result.structuredContent
    val code = (structured?.get("status_code") as? JsonPrimitive)?.content?.toIntOrNull()
    structured?.let { classifyMcpKeyFailureText(it.toString(), now, code)?.let { failure -> return failure } }
    return classifyMcpKeyFailureText(texts, now, code)
}

private fun classifyMcpKeyFailureText(text: String, now: Long, status: Int? = null, retryAfter: String? = null): McpKeyFailure? {
    val lower = text.lowercase()
    val json = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    val nested = json?.get("error") as? JsonObject
    val code = ((json?.get("code") ?: nested?.get("code") ?: json?.get("error")) as? JsonPrimitive)?.content?.lowercase()
    val quota = code in setOf("insufficient_quota", "quota_exceeded", "credits_exhausted") ||
        listOf("insufficient credits", "insufficient quota", "quota exceeded", "quota has been exceeded",
            "usage limit exceeded", "exceeds your plan", "exceeded your plan", "credits exhausted", "credit balance", "额度用尽", "余额不足").any(lower::contains)
    val invalid = code in setOf("invalid_api_key", "invalid_key", "api_key_revoked") ||
        Regex("api[ _-]?key.{0,30}(?:invalid|expired|revoked)").containsMatchIn(lower) ||
        listOf("invalid api key", "invalid api-key", "api key is invalid", "api key has been revoked", "api key is expired", "密钥无效", "密钥已失效").any(lower::contains)
    val freeTier = "free-tier rate limit" in lower || "free tier rate limit" in lower
    val recovery = retryAfterMillis(retryAfter, now)
    val rate = freeTier || code in setOf("rate_limit_exceeded", "too_many_requests") ||
        listOf("rate limit exceeded", "rate limit reached", "too many requests", "请求过于频繁").any(lower::contains)
    return when {
        status != null && status >= 500 -> null
        quota -> McpKeyFailure(McpApiKeyStatus.QUOTA, "额度用尽，补充额度后重新检查", recovery ?: 0)
        invalid || status == 401 -> McpKeyFailure(McpApiKeyStatus.INVALID, "密钥失效，请修改后重新检查")
        rate || status == 429 -> McpKeyFailure(
            McpApiKeyStatus.COOLING, if (freeTier) "免费额度限流" else "请求限流",
            recovery ?: (now + 60_000), freeTier, recovery != null,
        )
        else -> null
    }
}
