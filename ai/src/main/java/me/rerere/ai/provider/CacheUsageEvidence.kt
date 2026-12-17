package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class CacheUsageEvent(
    val sequence: Int,
    val elapsedMillis: Long,
    val source: String,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val cacheReadTokens: Int? = null,
    val cacheWriteTokens: Int? = null,
    val responseModel: String? = null,
)

@Serializable
data class CacheUsageObservation(
    val eventCount: Int = 0,
    val firstInputTokens: Int? = null,
    val lastInputTokens: Int? = null,
    val minInputTokens: Int? = null,
    val maxInputTokens: Int? = null,
    val inputDecreaseCount: Int = 0,
    val cacheReadReported: Boolean = false,
    val cacheWriteReported: Boolean = false,
)

/** Only numeric counters and bounded model identifiers are retained from response events. */
internal class CacheUsageEvidence(
    private val api: PromptCacheApi,
    private val secrets: List<String>,
) {
    private val started = System.nanoTime()
    private val events = mutableListOf<CacheUsageEvent>()
    private var observation = CacheUsageObservation()
    fun observation(): CacheUsageObservation = observation
    var eventCount: Int = 0
        private set
    var responseModel: String? = null
        private set

    fun events(): List<CacheUsageEvent> = events.toList()

    fun wire(data: String, event: String?) {
        val root = Json.parseToJsonElement(data) as? JsonObject ?: return
        val payload = when (api) {
            PromptCacheApi.CLAUDE -> root["message"] as? JsonObject ?: root
            PromptCacheApi.RESPONSES -> root["response"] as? JsonObject ?: root
            else -> root
        }
        val modelField = if (api == PromptCacheApi.GEMINI) "modelVersion" else "model"
        val model = (payload[modelField] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.length <= 200 && it.matches(Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}._:/@+\\[\\]-]*")) }
            ?.takeUnless { value -> redactReasoningLogText(value) != value || secrets.any { it.isNotEmpty() && value.contains(it) } }
        if (model != null) responseModel = model
        val usage = payload[if (api == PromptCacheApi.GEMINI) "usageMetadata" else "usage"] as? JsonObject ?: return
        fun JsonObject.count(name: String): Int? = (this[name] as? JsonPrimitive)?.intOrNull
        val input: Int?
        val output: Int?
        val read: Int?
        val write: Int?
        when (api) {
            PromptCacheApi.CLAUDE -> {
                input = usage.count("input_tokens")
                output = usage.count("output_tokens")
                read = usage.count("cache_read_input_tokens")
                write = usage.count("cache_creation_input_tokens")
            }
            PromptCacheApi.CHAT_COMPLETIONS -> {
                input = usage.count("prompt_tokens")
                output = usage.count("completion_tokens")
                read = (usage["prompt_tokens_details"] as? JsonObject)?.count("cached_tokens")
                    ?: usage.count("cached_tokens") ?: usage.count("prompt_cache_hit_tokens")
                write = usage.count("cache_creation_input_tokens")
            }
            PromptCacheApi.RESPONSES -> {
                input = usage.count("input_tokens")
                output = usage.count("output_tokens")
                read = (usage["input_tokens_details"] as? JsonObject)?.count("cached_tokens")
                write = usage.count("cache_creation_input_tokens")
            }
            PromptCacheApi.GEMINI -> {
                input = usage.count("promptTokenCount")
                output = usage.count("candidatesTokenCount")
                read = usage.count("cachedContentTokenCount")
                write = null
            }
        }
        if (listOf(input, output, read, write).all { it == null }) return
        val source = when (event ?: (root["type"] as? JsonPrimitive)?.contentOrNull) {
            "message_start" -> "MESSAGE_START"
            "message_delta" -> "MESSAGE_DELTA"
            "response.completed" -> "RESPONSE_COMPLETED"
            "response.incomplete" -> "RESPONSE_INCOMPLETE"
            "response.failed" -> "RESPONSE_FAILED"
            null -> "RESPONSE"
            else -> "USAGE_EVENT"
        }
        eventCount++
        observation = observation.copy(
            eventCount = eventCount,
            firstInputTokens = observation.firstInputTokens ?: input,
            lastInputTokens = input ?: observation.lastInputTokens,
            minInputTokens = input?.let { minOf(observation.minInputTokens ?: it, it) } ?: observation.minInputTokens,
            maxInputTokens = input?.let { maxOf(observation.maxInputTokens ?: it, it) } ?: observation.maxInputTokens,
            inputDecreaseCount = observation.inputDecreaseCount + if (input != null && observation.lastInputTokens?.let { input < it } == true) 1 else 0,
            cacheReadReported = observation.cacheReadReported || read != null,
            cacheWriteReported = observation.cacheWriteReported || write != null,
        )
        // Preserve the initial evidence and the latest events when a provider reports usage repeatedly.
        if (events.size == 64) events.removeAt(32)
        events += CacheUsageEvent(eventCount, (System.nanoTime() - started) / 1_000_000,
            source, input, output, read, write, responseModel)
    }
}
