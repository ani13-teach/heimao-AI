package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import kotlin.uuid.Uuid

const val MCP_MAX_API_KEYS = 20

@Serializable
enum class McpKeyRotationMode { ROUND_ROBIN, FAILOVER }

@Serializable
enum class McpKeyPlacement { QUERY, HEADER }

@Serializable
data class McpApiKey(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val secret: String = "",
    val enabled: Boolean = true,
) {
    override fun toString(): String = "McpApiKey(id=$id, enabled=$enabled, secret=***)"
}

@Serializable
data class McpKeyPoolConfig(
    val keys: List<McpApiKey> = emptyList(),
    val mode: McpKeyRotationMode = McpKeyRotationMode.ROUND_ROBIN,
    val placement: McpKeyPlacement = McpKeyPlacement.QUERY,
    val parameterName: String = "tavilyApiKey",
    val valueTemplate: String = "{key}",
) {
    fun validationError(): String? = when {
        keys.size > MCP_MAX_API_KEYS -> "最多保存 $MCP_MAX_API_KEYS 条密钥"
        keys.map { it.id }.distinct().size != keys.size -> "密钥编号重复"
        keys.any { it.secret.isBlank() || it.secret.any(Char::isWhitespace) || it.secret.any { c -> c.code < 32 || c.code == 127 } } -> "密钥不能为空或包含空白字符"
        keys.map { it.secret }.distinct().size != keys.size -> "存在重复密钥"
        parameterName.isBlank() || parameterName.any { it.code <= 32 || it.code >= 127 } -> "请输入有效的密钥参数名"
        placement == McpKeyPlacement.HEADER && !parameterName.all { it.isLetterOrDigit() || it in "!#$%&'*+-.^_`|~" } -> "请求头名称无效"
        placement == McpKeyPlacement.HEADER && keys.any { key -> key.secret.any { it.code !in 32..126 } } -> "请求头密钥包含无效字符"
        !valueTemplate.contains("{key}") || valueTemplate.any { it == '\r' || it == '\n' } -> "值格式需要包含 {key}，且不能换行"
        else -> null
    }
}

fun McpServerConfig.withServerUrl(url: String): McpServerConfig = when (this) {
    is McpServerConfig.SseTransportServer -> copy(url = url)
    is McpServerConfig.StreamableHTTPServer -> copy(url = url)
}

/** 生成仅用于一个凭据连接的配置；不回写包含密钥的 URL。 */
internal fun McpServerConfig.forApiKey(key: McpApiKey): McpServerConfig {
    val pool = requireNotNull(commonOptions.keyPool)
    require(pool.validationError() == null) { pool.validationError().orEmpty() }
    val value = pool.valueTemplate.replace("{key}", key.secret)
    var options = commonOptions.copy(keyPool = null, oauth = null)
    val url = requireNotNull(serverUrl.toHttpUrlOrNull()) { "服务器地址无效" }
    val resolvedUrl = when (pool.placement) {
        McpKeyPlacement.QUERY -> url.newBuilder().setQueryParameter(pool.parameterName, value).build().toString()
        McpKeyPlacement.HEADER -> {
            options = options.copy(headers = options.headers.filterNot {
                it.first.equals(pool.parameterName, ignoreCase = true)
            } + (pool.parameterName to value))
            url.toString()
        }
    }
    return withServerUrl(resolvedUrl).clone(commonOptions = options)
}

internal fun McpServerConfig.keyFingerprint(key: McpApiKey): String {
    val pool = requireNotNull(commonOptions.keyPool)
    val binding = buildString {
        append(this@keyFingerprint::class.simpleName).append('\u0000')
        append(serverUrl.toHttpUrlOrNull()?.toString() ?: serverUrl).append('\u0000')
        append(commonOptions.name).append('\u0000')
        append(pool.placement.name).append('\u0000').append(pool.parameterName).append('\u0000')
        append(pool.valueTemplate).append('\u0000').append(key.secret).append('\u0000')
        commonOptions.headers.filterNot { pool.placement == McpKeyPlacement.HEADER && it.first.equals(pool.parameterName, true) }
            .forEach { (name, value) ->
                append(name.lowercase()).append('\u0000').append(value).append('\u0000')
            }
    }
    return MessageDigest.getInstance("SHA-256").digest(binding.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** 只识别明确的 API Key 字段，OAuth token 保留在原有授权流程中。 */
fun McpServerConfig.migrateLegacyApiKey(): McpServerConfig {
    if (commonOptions.keyPool != null || commonOptions.oauth?.enabled == true) return this
    val url = serverUrl.toHttpUrlOrNull() ?: return this
    val parameter = url.queryParameterNames.firstOrNull { it.lowercase() in setOf("tavilyapikey", "api_key", "apikey") }
    if (parameter != null) {
        val secret = url.queryParameter(parameter)?.takeIf { it.isNotBlank() } ?: return this
        return withServerUrl(url.newBuilder().removeAllQueryParameters(parameter).build().toString()).clone(
            commonOptions = commonOptions.copy(keyPool = McpKeyPoolConfig(
                keys = listOf(McpApiKey(name = "密钥 01", secret = secret)),
                parameterName = parameter,
            ))
        )
    }
    val header = commonOptions.headers.firstOrNull { it.first.equals("X-API-Key", true) ||
        it.first.equals("Api-Key", true) || (it.first.equals("Authorization", true) && it.second.startsWith("Bearer ", true))
    } ?: return this
    val bearer = header.first.equals("Authorization", true)
    val secret = (if (bearer) header.second.substring(7) else header.second).trim()
    if (secret.isEmpty()) return this
    return clone(commonOptions = commonOptions.copy(
        headers = commonOptions.headers.filterNot { it.first.equals(header.first, true) },
        keyPool = McpKeyPoolConfig(keys = listOf(McpApiKey(name = "密钥 01", secret = secret)),
            placement = McpKeyPlacement.HEADER, parameterName = header.first,
            valueTemplate = if (bearer) "Bearer {key}" else "{key}"),
    ))
}

data class McpKeyImportResult(val secrets: List<String>, val duplicates: Int, val invalid: Int)

fun parseMcpApiKeys(text: String, config: McpServerConfig): McpKeyImportResult {
    val pool = config.commonOptions.keyPool ?: McpKeyPoolConfig()
    val known = pool.keys.mapTo(mutableSetOf()) { it.secret }
    val base = config.serverUrl.toHttpUrlOrNull()
    val added = mutableListOf<String>()
    var duplicates = 0
    var invalid = 0
    text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { line ->
        val secret = if (line.startsWith("http://", true) || line.startsWith("https://", true)) {
            val url = line.toHttpUrlOrNull()
            if (url == null || base == null || url.scheme != base.scheme || url.host != base.host ||
                url.port != base.port || url.encodedPath.trimEnd('/') != base.encodedPath.trimEnd('/')) null
            else url.queryParameter(pool.parameterName)
        } else line
        when {
            secret.isNullOrBlank() || secret.any { it.isWhitespace() || it.code < 32 || it.code == 127 } -> invalid++
            !known.add(secret) -> duplicates++
            else -> added.add(secret)
        }
    }
    return McpKeyImportResult(added, duplicates, invalid)
}

fun McpServerConfig.keyPoolValidationError(): String? {
    val pool = commonOptions.keyPool ?: return null
    pool.validationError()?.let { return it }
    val url = serverUrl.toHttpUrlOrNull() ?: return "服务器地址无效"
    if (commonOptions.oauth?.enabled == true) return "请先关闭 OAuth 授权，再使用 API 密钥"
    if (pool.placement == McpKeyPlacement.QUERY && url.queryParameter(pool.parameterName) != null) {
        return "请将地址中的密钥移到密钥列表"
    }
    if (pool.placement == McpKeyPlacement.HEADER && commonOptions.headers.any { it.first.equals(pool.parameterName, true) }) {
        return "请将同名请求头中的密钥移到密钥列表"
    }
    return null
}

internal fun McpServerConfig.withoutToolMetadata(): McpServerConfig =
    clone(commonOptions = commonOptions.copy(tools = emptyList()))

internal fun McpServerConfig.redactKeyError(message: String): String {
    var clean = message
    commonOptions.keyPool?.keys?.forEach { key ->
        if (key.secret.isNotEmpty()) {
            clean = clean.replace(key.secret, "***")
            clean = clean.replace(java.net.URLEncoder.encode(key.secret, "UTF-8"), "***", ignoreCase = true)
        }
    }
    commonOptions.headers.forEach { (_, value) -> if (value.isNotBlank()) clean = clean.replace(value, "***") }
    return clean
}
