package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.*
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*

internal object PromptContextWireTestSupport {
    private val client = OkHttpClient()

    private fun body(api: String, prompt: LogicalPrompt): JsonObject {
        val params = TextGenerationParams(model = Model(modelId = "test", abilities = listOf(ModelAbility.TOOL)), logicalPrompt = prompt)
        return when (api) {
            "chat" -> ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest",
                List::class.java, TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(
                ChatCompletionsAPI(client, KeyRoulette.default()), prompt.toMessages(), params, ProviderSetting.OpenAI(), false) as JsonObject
            "responses" -> ResponseAPI::class.java.declaredMethods.first { it.name.startsWith("buildRequestBody") && it.parameterCount == 4 }
                .apply { isAccessible = true }.invoke(ResponseAPI(client), ProviderSetting.OpenAI(), prompt.toMessages(), params, false) as JsonObject
            "claude" -> ClaudeProvider::class.java.getDeclaredMethod("buildMessageRequest",
                ProviderSetting.Claude::class.java, List::class.java, TextGenerationParams::class.java,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(
                ClaudeProvider(client), ProviderSetting.Claude(promptCaching = true), prompt.toMessages(), params, false) as JsonObject
            "google" -> GoogleProvider::class.java.getDeclaredMethod("buildCompletionRequestBody",
                List::class.java, TextGenerationParams::class.java).apply { isAccessible = true }.invoke(
                GoogleProvider(client), prompt.toMessages(), params) as JsonObject
            else -> error(api)
        }
    }

    private fun clean(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.filterKeys { it != "cache_control" }.mapValues { clean(it.value) })
        is JsonArray -> JsonArray(value.map(::clean))
        else -> value
    }

    fun assertPrefix(previous: LogicalPrompt, current: LogicalPrompt) {
        for (api in listOf("chat", "responses", "claude", "google")) {
            val before = body(api, previous)
            val after = body(api, current)
            val field = when (api) { "responses" -> "input"; "google" -> "contents"; else -> "messages" }
            val old = clean(before.getValue(field)).jsonArray
            val now = clean(after.getValue(field)).jsonArray
            assertEquals("$api rewrote existing input", old, JsonArray(now.take(old.size)))
            for (key in listOf("system", "instructions", "systemInstruction", "tools")) {
                assertEquals("$api changed $key", before[key]?.let(::clean), after[key]?.let(::clean))
            }
            assertFalse(after.toString().contains("promptContextEvents"))
            assertFalse(after.toString().contains("sourceHash"))
        }
    }
}
