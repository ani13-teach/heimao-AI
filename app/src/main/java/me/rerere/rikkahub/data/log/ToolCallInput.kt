package me.rerere.rikkahub.data.log

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
enum class ToolFailureStage { VALIDATION, PARSING, EXECUTION, MCP_CONNECTION, MCP_RESULT }

@Serializable
data class ToolCallInput(
    val rawInput: String,
    val executedInput: String? = null,
    val callId: String? = null,
    val conversationId: String? = null,
    val assistantId: String? = null,
    val modelId: String? = null,
    val providerId: String? = null,
    val serverId: String? = null,
    val stage: ToolFailureStage = ToolFailureStage.EXECUTION,
    val modelToolName: String? = null,
    val mcpTiming: McpTiming? = null,
)

/** Each invocation owns its context, including parallel calls and downstream MCP normalization. */
internal class ToolCallInputContext(var input: ToolCallInput, val managed: Boolean = false) : AbstractCoroutineContextElement(Key) {
    private val started = System.nanoTime()
    val elapsedMs: Long get() = (System.nanoTime() - started) / 1_000_000
    var returnedFailure: Throwable? = null
    companion object Key : CoroutineContext.Key<ToolCallInputContext>
}

private val jsonString = Regex("\"(?:\\\\.|[^\"\\\\])*+\"")
private val secretNames = setOf(
    "key", "apikey", "accesskey", "accesskeyid", "accesskeysecret", "token", "accesstoken", "authtoken",
    "refreshtoken", "idtoken", "password", "passwd", "pwd", "secret", "clientsecret", "privatekey",
    "authorization", "proxyauthorization", "cookie", "setcookie", "xapikey", "xauthtoken",
)
private fun isSecretName(name: String): Boolean = name.lowercase().filter { it.isLetterOrDigit() } in secretNames

/** Locate values without reserializing the input: whitespace, escapes and malformed JSON stay visible. */
private fun secretRanges(text: String): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    for (match in jsonString.findAll(text)) {
        if (ranges.lastOrNull()?.let { match.range.first <= it.last } == true) continue
        val key = runCatching { Json.parseToJsonElement(match.value).jsonPrimitive.content }.getOrNull() ?: continue
        if (!isSecretName(key)) continue
        var start = match.range.last + 1
        while (start < text.length && text[start].isWhitespace()) start++
        if (text.getOrNull(start) != ':') continue
        start++
        while (start < text.length && text[start].isWhitespace()) start++
        if (start == text.length) continue
        var end = start
        var quoted = false
        var escaped = false
        var depth = 0
        while (end < text.length) {
            val c = text[end]
            if (quoted) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> {
                        quoted = false
                        if (depth == 0) { end++; break }
                    }
                }
            } else when {
                c == '"' -> quoted = true
                c == '[' || c == '{' -> depth++
                c == ']' || c == '}' -> {
                    if (depth == 0) break
                    depth--
                    if (depth == 0) { end++; break }
                }
                depth == 0 && (c == ',' || c.isWhitespace()) -> break
            }
            end++
        }
        if (end > start) ranges += start until end
    }
    return ranges
}

private val secretAssignment = Regex(
    """(?i)\b(?:api[_-]?key|access[_-]?key|access[_-]?token|auth[_-]?token|refresh[_-]?token|password|passwd|pwd|secret|client[_-]?secret|token|authorization|cookie)\s*[:=]\s*(?:"(?:\\.|[^"\\])*"|'[^']*'|[^\s,;&}"']+)"""
)
private val bearerValue = Regex("""(?i)\bbearer\s+[^\s"'\\,;}]+""")
private val secretHeader = Regex("""(?i)\b(?:authorization|proxy-authorization|cookie|set-cookie)\s*:\s*[^\r\n"'\\]+""")

internal fun sanitizeToolInput(text: String): String = sanitizeToolInput(text, 0)

private fun sanitizeToolInput(text: String, depth: Int): String {
    val redacted = StringBuilder(text)
    secretRanges(text).asReversed().forEach { redacted.replace(it.first, it.last + 1, "\"[REDACTED]\"") }
    val strings = if (depth < 8) jsonString.replace(redacted.toString()) { match ->
        val decoded = runCatching { Json.parseToJsonElement(match.value).jsonPrimitive.content }.getOrNull()
        if (decoded == null) match.value else {
            val clean = sanitizeToolInput(decoded, depth + 1)
            if (clean == decoded) match.value else JsonPrimitive(clean).toString()
        }
    } else redacted.toString()
    return sanitizeLogText(
        secretAssignment.replace(secretHeader.replace(bearerValue.replace(strings, "Bearer [REDACTED]"), "[REDACTED]"), "[REDACTED]"),
        Int.MAX_VALUE,
    )
}

internal fun ToolCallInput.sanitized(): ToolCallInput = copy(
    rawInput = sanitizeToolInput(rawInput),
    executedInput = executedInput?.let(::sanitizeToolInput),
    modelToolName = modelToolName?.let(::sanitizeToolInput),
)

/** Exceptions can echo a credential without its field name. Remove values known from the input too. */
internal fun sanitizeToolFailureMessage(text: String, input: ToolCallInput?): String {
    fun values(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.values.flatMap(::values)
        is JsonArray -> element.flatMap(::values)
        is JsonPrimitive -> listOfNotNull(element.contentOrNull)
    }
    val secrets = listOfNotNull(input?.rawInput, input?.executedInput).flatMap { raw ->
        secretRanges(raw).flatMap { range ->
            val value = raw.substring(range)
            runCatching { values(Json.parseToJsonElement(value)) }.getOrDefault(listOf(value.trim('"')))
        }
    }.filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    val redacted = secrets.fold(text) { result, secret -> result.replace(secret, "[REDACTED]") }
    return sanitizeToolInput(redacted)
}
