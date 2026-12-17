package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.TextGenerationParams
import okhttp3.Request

internal fun JsonObject.withOpenAIPromptCacheKey(params: TextGenerationParams): JsonObject {
    if (!params.model.openAiPromptCacheKeyEnabled || "prompt_cache_key" in this || "promptCacheKey" in this) return this
    val sessionId = params.openAiSessionId ?: return this
    return JsonObject(this + ("prompt_cache_key" to JsonPrimitive(sessionId)))
}

internal fun Request.Builder.withOpenAISessionAffinity(
    params: TextGenerationParams,
    responses: Boolean,
): Request.Builder {
    if (!params.model.openAiSessionAffinityEnabled) return this
    val sessionId = params.openAiSessionId ?: return this
    val sessionHeader = if (responses) "session-id" else "session_id"
    val headers = if (responses) listOf(sessionHeader, "x-client-request-id")
    else listOf(sessionHeader, "x-client-request-id", "x-session-affinity")
    val existing = build().headers
    for (name in headers) {
        if (existing[name] != null) continue
        if (name == sessionHeader && otherSessionHeaders.any { existing[it] != null }) continue
        header(name, sessionId)
    }
    return this
}

private val otherSessionHeaders = listOf("session-id", "session_id", "x-session-id")
