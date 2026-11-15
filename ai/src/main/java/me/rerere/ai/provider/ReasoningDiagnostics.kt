package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

@Serializable
data class ReasoningWireEvent(
    val index: Int,
    val elapsedMillis: Long,
    val event: String?,
    val data: String,
    val id: String? = null,
)

@Serializable
data class ReasoningTrace(
    val configuredLevel: String,
    val reasoningAbility: Boolean,
    val streaming: Boolean,
    val requestParameters: JsonObject,
    val customParameterKeys: List<String>,
    val responseModels: List<String>,
    val responseIds: List<String>,
    val finishReasons: List<String>,
    val reasoningFields: List<String>,
    val thoughtTokens: Long?,
    val usage: JsonObject?,
    val parsedReasoningChars: Long,
    val parsedTextChars: Long,
    val eventCount: Int,
    val events: List<ReasoningWireEvent>,
    val traceTruncated: Boolean,
    val malformedEvents: Int,
    val requestedModel: String? = null,
)

/** Captures wire evidence independently of the provider decoder, including unsupported reasoning shapes. */
internal class ReasoningCapture(
    body: JsonObject,
    params: TextGenerationParams,
    private val streaming: Boolean,
    private val maxTraceChars: Int = 262_144,
    private val maxEvents: Int = 2048,
    private val secrets: List<String> = emptyList(),
) {
    private val started = System.nanoTime()
    private val level = params.reasoningLevel.name
    private val requestedModel = redact((body["model"] as? JsonPrimitive)?.contentOrNull ?: params.model.modelId).take(200)
    private val ability = ModelAbility.REASONING in params.model.abilities
    private val parameters = JsonObject(body.filterKeys { it in REQUEST_FIELDS }.mapValues { (_, value) -> safeJson(value) })
    private val customKeys = params.customBody.map { it.key }.filter { it in REQUEST_FIELDS }.distinct()
    private val models = linkedSetOf<String>()
    private val ids = linkedSetOf<String>()
    private val finishes = linkedSetOf<String>()
    private val fields = linkedSetOf<String>()
    private var tokens: Long? = null
    private var usage: JsonObject? = null
    private var reasoningChars = 0L
    private var textChars = 0L
    private var eventCount = 0
    private var malformed = 0
    private var savedChars = 0
    private var truncated = false
    private val events = mutableListOf<ReasoningWireEvent>()

    fun wire(data: String, event: String?, id: String? = null) {
        eventCount++
        val parsed = if (data == "[DONE]") null else runCatching { Json.parseToJsonElement(data) }.getOrElse {
            malformed++
            null
        }
        if (parsed != null) inspect(parsed)
        val safe = parsed?.let { safeJson(it).toString() } ?: redact(data)
        val remaining = (maxTraceChars - savedChars).coerceAtLeast(0)
        if (events.size < maxEvents && remaining > 0) {
            events += ReasoningWireEvent(eventCount, (System.nanoTime() - started) / 1_000_000,
                event?.let { redact(it).take(200) }, safe.take(remaining), id?.let { redact(it).take(200) })
            savedChars += minOf(safe.length, remaining)
        }
        if (safe.length > remaining || events.size >= maxEvents && events.lastOrNull()?.index != eventCount) truncated = true
    }

    fun chunks(chunks: Iterable<StreamChunk>) {
        chunks.forEach { chunk ->
            when (chunk) {
                is StreamChunk.ReasoningDelta -> reasoningChars += chunk.text.length
                is StreamChunk.TextDelta -> textChars += chunk.text.length
                is StreamChunk.Finish -> chunk.finishReason?.let { if (finishes.size < 32) finishes += redact(it).take(200) }
                else -> Unit
            }
        }
    }

    fun message(message: UIMessage) {
        reasoningChars += message.parts.filterIsInstance<UIMessagePart.Reasoning>().sumOf { it.reasoning.length.toLong() }
        textChars += message.parts.filterIsInstance<UIMessagePart.Text>().sumOf { it.text.length.toLong() }
    }

    fun snapshot() = ReasoningTrace(level, ability, streaming, parameters, customKeys,
        models.toList(), ids.toList(), finishes.toList(), fields.toList(), tokens, usage,
        reasoningChars, textChars, eventCount, events.toList(), truncated, malformed, requestedModel)

    private fun inspect(value: JsonElement, path: String = "", depth: Int = 0) {
        if (depth > 32) return
        when (value) {
            is JsonArray -> value.forEachIndexed { index, item -> inspect(item, "$path[$index]", depth + 1) }
            is JsonObject -> {
                if (path in setOf("", "response", "message")) {
                    for (key in listOf("model", "modelVersion")) addValue(models, value[key])
                    for (key in listOf("id", "responseId")) addValue(ids, value[key])
                    if (value["status"] != null) addValue(finishes, value["status"])
                }
                for (key in listOf("finishReason", "finish_reason", "stop_reason")) addValue(finishes, value[key])
                for (key in listOf("usage", "usageMetadata")) {
                    (value[key] as? JsonObject)?.let { incoming ->
                        val safe = safeJson(incoming) as JsonObject
                        usage = mergeObjects(usage ?: JsonObject(emptyMap()), safe)
                    }
                }
                if (path.contains("usage", ignoreCase = true)) {
                    for (key in listOf("thoughtsTokenCount", "reasoning_tokens")) {
                        (value[key] as? JsonPrimitive)?.longOrNull?.let { tokens = it }
                    }
                }
                value.forEach { (key, item) ->
                    val next = if (path.isEmpty()) key else "$path.$key"
                    if (key in REASONING_FIELDS || key == "thought" && (item as? JsonPrimitive)?.booleanOrNull == true ||
                        key == "type" && (item as? JsonPrimitive)?.contentOrNull in REASONING_TYPES) {
                        if (fields.size < 128) fields += next.take(300)
                    }
                    if (key !in OMITTED_FIELDS) inspect(item, next, depth + 1)
                }
            }
            else -> Unit
        }
    }

    private fun addValue(target: MutableSet<String>, value: JsonElement?) {
        if (target.size < 32) (value as? JsonPrimitive)?.contentOrNull?.let {
            target += redact(it).take(200)
        }
    }

    private fun redact(text: String): String = redactReasoningLogText(
        secrets.filter { it.isNotEmpty() }.fold(text) { safe, secret -> safe.replace(secret, "[REDACTED]") }
    )

    private fun safeJson(value: JsonElement, depth: Int = 0): JsonElement = when {
        depth > 32 -> JsonPrimitive("[OMITTED]")
        value is JsonObject -> JsonObject(value.mapValues { (key, item) ->
            if (key in OMITTED_FIELDS || key.lowercase().replace("-", "_") in setOf("authorization", "api_key", "apikey",
                    "x_api_key", "x_goog_api_key", "access_token", "refresh_token", "password", "secret")) {
                JsonPrimitive("[REDACTED]")
            } else safeJson(item, depth + 1)
        })
        value is JsonArray -> JsonArray(value.map { safeJson(it, depth + 1) })
        value is JsonPrimitive && value.isString -> JsonPrimitive(redact(value.content))
        else -> value
    }

    companion object {
        private val REQUEST_FIELDS = setOf("generationConfig", "reasoning", "reasoning_effort", "thinking",
            "thinking_budget", "thinkingConfig", "includeThoughts", "enable_thinking", "thinking_mode",
            "temperature", "top_p", "max_tokens", "max_completion_tokens", "max_output_tokens", "stream")
        private val REASONING_FIELDS = setOf("reasoning_content", "reasoning", "reasoning_details", "thinking", "thoughtSignature")
        private val REASONING_TYPES = setOf("reasoning", "reasoning.text", "reasoning.summary", "thinking", "thinking_delta",
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta")
        private val OMITTED_FIELDS = setOf("data", "thoughtSignature", "signature", "encrypted_content", "encrypted")

        private fun mergeObjects(old: JsonObject, incoming: JsonObject): JsonObject = JsonObject(old.toMutableMap().apply {
            incoming.forEach { (key, value) ->
                val previous = get(key)
                put(key, if (previous is JsonObject && value is JsonObject) mergeObjects(previous, value) else value)
            }
        })
    }
}

private val reasoningSecrets = listOf(
    Regex("""(?i)bearer\s+[A-Za-z0-9._\-]+"""),
    Regex("""(?i)(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|password|passwd|secret)["']?\s*[:=]\s*["']?[A-Za-z0-9._\-]+"""),
    Regex("""\b(?:sk|pk|rk|ghp|gho|ghu|ghs|glpat|xox[abprs])[-_A-Za-z0-9]{12,}"""),
    Regex("""\bAIza[A-Za-z0-9_\-]{20,}"""),
    Regex("""data:[^\s"']+;base64,[A-Za-z0-9+/=]+"""),
)

internal fun redactReasoningLogText(text: String): String =
    reasoningSecrets.fold(text) { safe, pattern -> pattern.replace(safe, "[REDACTED]") }
