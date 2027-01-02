package me.rerere.ai.provider

import kotlinx.serialization.json.*
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class CacheSamplePrefix(
    val configurationId: String,
    val configuration: String,
    val affinity: String,
    val messages: List<String>,
    val cachingEnabled: Boolean,
)

internal class CacheSampleFingerprints {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")

    fun digest(value: String): String = Mac.getInstance("HmacSHA256").run {
        init(key)
        doFinal(value.toByteArray(Charsets.UTF_8)).promptCacheHex()
    }

    fun configurationId(request: Request, body: JsonObject, api: PromptCacheApi): String {
        val model = (body["model"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val endpoint = request.url.let { it.scheme + "://" + it.host + ":" + it.port + it.encodedPath }
        val policy = listOf("prompt_cache_retention", "prompt_cache_options").map { body[it]?.canonical() } +
            if (api == PromptCacheApi.CLAUDE) body.claudeCachePolicies().sorted() else emptyList()
        val revision = endpoint + ":" + api.name + ":" + model + ":" + policy
        return MessageDigest.getInstance("SHA-256").digest(revision.toByteArray(Charsets.UTF_8)).promptCacheHex()
    }

    fun prefix(request: Request, body: JsonObject, api: PromptCacheApi, configurationId: String): CacheSamplePrefix? {
        val content = if (api == PromptCacheApi.CLAUDE) body.withoutClaudeCacheControls() else body
        if (listOf("previous_response_id", "conversation", "cachedContent").any {
            content[it] != null && content[it] != JsonNull
        }) return null
        val timeline = when (api) {
            PromptCacheApi.CLAUDE, PromptCacheApi.CHAT_COMPLETIONS -> "messages"
            PromptCacheApi.RESPONSES -> "input"
            PromptCacheApi.GEMINI -> "contents"
        }
        val messages = content[timeline] as? JsonArray ?: return null
        if (messages.isEmpty() || messages.size > 2048) return null
        val configuration = content.prefixConfiguration(api, timeline)
        val affinity = request.headers.toMultimap().mapKeys { it.key.lowercase() }.toSortedMap().toString() +
            request.url.encodedQuery.orEmpty() + listOf(body["prompt_cache_key"], body["promptCacheKey"])
        return CacheSamplePrefix(
            configurationId = configurationId,
            configuration = digest(configuration.canonical().toString()),
            affinity = digest(affinity),
            messages = messages.map { digest(it.canonical().toString()) },
            cachingEnabled = api != PromptCacheApi.CLAUDE || body.claudeCachePolicies().isNotEmpty(),
        )
    }

    private fun JsonObject.prefixConfiguration(api: PromptCacheApi, timeline: String): JsonObject {
        val config = toMutableMap()
        config.keys.removeAll(setOf(timeline, "stream", "stream_options", "metadata"))
        when (api) {
            PromptCacheApi.CHAT_COMPLETIONS -> {
                config.remove("max_tokens")
                config.remove("max_completion_tokens")
            }
            PromptCacheApi.RESPONSES -> config.remove("max_output_tokens")
            PromptCacheApi.CLAUDE -> config.remove("max_tokens")
            PromptCacheApi.GEMINI -> (config["generationConfig"] as? JsonObject)?.let { generation ->
                val remaining = generation - "maxOutputTokens"
                if (remaining.isEmpty()) config.remove("generationConfig")
                else config["generationConfig"] = JsonObject(remaining)
            }
        }
        return JsonObject(config)
    }
}
