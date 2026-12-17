package me.rerere.ai.provider

import kotlinx.serialization.json.*

/** Keep function definitions stable while preventing another tool step, including custom overrides. */
internal fun JsonObject.enforceToolCallPolicy(params: TextGenerationParams, api: PromptCacheApi): JsonObject {
    if (params.allowToolCalls) return this
    return JsonObject(toMutableMap().apply {
        when (api) {
            PromptCacheApi.CHAT_COMPLETIONS, PromptCacheApi.RESPONSES -> put("tool_choice", JsonPrimitive("none"))
            PromptCacheApi.CLAUDE -> put("tool_choice", buildJsonObject { put("type", "none") })
            PromptCacheApi.GEMINI -> {
                // Built-in Google tools do not obey functionCallingConfig, so remove those declarations.
                val functions = (get("tools") as? JsonArray).orEmpty().mapNotNull { tool ->
                    (tool as? JsonObject)?.get("functionDeclarations")?.let {
                        buildJsonObject { put("functionDeclarations", it) }
                    }
                }
                if (functions.isEmpty()) remove("tools") else put("tools", JsonArray(functions))
                put("toolConfig", buildJsonObject {
                    put("functionCallingConfig", buildJsonObject { put("mode", "NONE") })
                })
            }
        }
    })
}
