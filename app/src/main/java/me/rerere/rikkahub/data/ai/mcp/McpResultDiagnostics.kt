package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.codemode.codemodeMcpText
import me.rerere.rikkahub.data.log.McpContentDiagnostic
import me.rerere.rikkahub.data.log.McpPayloadDiagnostic
import me.rerere.rikkahub.data.log.McpResultDiagnostic
import me.rerere.rikkahub.data.log.ToolCallInput
import me.rerere.rikkahub.data.log.ToolFailureStage
import me.rerere.rikkahub.data.log.ToolResultFailure
import me.rerere.rikkahub.data.log.sanitizeToolFailureMessage
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun codemodeMcpResult(
    result: CallToolResult,
    toolName: String,
    input: ToolCallInput,
    errorLogsEnabled: Boolean,
    config: McpServerConfig?,
) = try {
    codemodeMcpText(result, toolName)
} catch (error: CancellationException) {
    throw error
} catch (error: Exception) {
    val failure = if (error is IllegalStateException && (result.isError == true || tavilyToolError(result, toolName) != null)) {
        IllegalStateException(sanitizeMcpResultText(error.message.orEmpty(), input, config?.diagnosticSecrets().orEmpty()).take(8192))
    } else error
    if (!errorLogsEnabled || result.isError == true) throw failure
    throw ToolResultFailure(
        failure,
        input.copy(stage = ToolFailureStage.MCP_RESULT),
        mcpResultDiagnostic(result, failure.message.orEmpty(), input, config),
    )
}

private const val MAX_PREVIEW_CHARS = 8192
private const val MAX_TOTAL_PREVIEW_CHARS = 32768
private const val MAX_CONTENT_BLOCKS = 16

private fun sanitizeMcpResultText(text: String, input: ToolCallInput, secrets: List<String>): String {
    val redacted = secrets.fold(text) { value, secret -> value.replace(secret, "[REDACTED]") }
    return sanitizeToolFailureMessage(redacted, input)
}

internal fun mcpResultDiagnostic(
    result: CallToolResult,
    reason: String,
    input: ToolCallInput,
    config: McpServerConfig?,
): McpResultDiagnostic {
    val secrets = config?.diagnosticSecrets().orEmpty()
    fun sanitize(text: String): String = sanitizeMcpResultText(text, input, secrets)
    var remaining = MAX_TOTAL_PREVIEW_CHARS
    fun preview(raw: String): McpPayloadDiagnostic {
        val clean = sanitize(raw)
        val limit = minOf(MAX_PREVIEW_CHARS, remaining)
        val captured = clean.take(limit)
        remaining -= captured.length
        return McpPayloadDiagnostic(captured, raw.length, clean.length > captured.length)
    }
    fun type(content: Any): String = when (content) {
        is TextContent -> "text"
        is ImageContent -> "image"
        else -> content.javaClass.simpleName
    }
    val structured = result.structuredContent?.let { preview(it.toString()) }
    return McpResultDiagnostic(
        isError = result.isError,
        failureReason = sanitize(reason).take(2048),
        contentBlockCount = result.content.size,
        contentTypes = result.content.groupingBy(::type).eachCount(),
        content = result.content.take(MAX_CONTENT_BLOCKS).mapIndexed { index, content ->
            McpContentDiagnostic(index, type(content), (content as? TextContent)?.let { preview(it.text) })
        },
        structuredContent = structured,
        omittedContentBlocks = (result.content.size - MAX_CONTENT_BLOCKS).coerceAtLeast(0),
    )
}

private fun McpServerConfig.diagnosticSecrets(): List<String> {
    val url = serverUrl.toHttpUrlOrNull()
    val raw = buildList {
        commonOptions.keyPool?.let { pool ->
            pool.keys.forEach { key ->
                add(key.secret)
                add(pool.valueTemplate.replace("{key}", key.secret))
            }
        }
        commonOptions.headers.forEach { (_, value) ->
            add(value)
            add(value.substringAfter(' ', value))
        }
        commonOptions.oauth?.let { oauth ->
            addAll(listOfNotNull(oauth.clientSecret, oauth.accessToken, oauth.refreshToken))
        }
        if (url != null) {
            add(url.username)
            add(url.password)
            url.queryParameterNames.forEach { addAll(url.queryParameterValues(it).filterNotNull()) }
        }
    }.filter(String::isNotBlank)
    return raw.flatMap { secret ->
        listOf(secret, URLEncoder.encode(secret, "UTF-8"),
            JsonPrimitive(secret).toString().removeSurrounding("\""))
    }.distinct().sortedByDescending(String::length)
}
