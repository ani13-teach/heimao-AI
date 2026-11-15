package me.rerere.rikkahub.data.log

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.CacheRequestDiagnostics
import me.rerere.ai.provider.CacheRequestOutcome
import me.rerere.ai.provider.CacheRequestRecord
import me.rerere.ai.provider.CacheWireTracker
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.PromptCacheApi
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatLogCategoryTest {
    private fun request(): CacheRequestRecord {
        var record: CacheRequestRecord? = null
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session") { record = it }
        diagnostics.captureReasoning = true
        diagnostics.begin(
            Request.Builder().url("https://relay.example").build(),
            Json.parseToJsonElement("""{"reasoning_effort":"high"}""") as JsonObject,
            ProviderSetting.OpenAI(), PromptCacheApi.CHAT_COMPLETIONS, TextGenerationParams(Model()),
        )!!.finish(CacheRequestOutcome.SUCCESS)
        return record!!
    }

    @Test
    fun `every checkbox combination records exactly its selected categories`() {
        val request = request()
        val errors = listOf(
            ChatLogEntry.ToolFailure(1000, "tool", "Error", "failed"),
            ChatLogEntry.MemoryFailure(1000, "memory_write", "edit", 1, "Error", "failed"),
            ChatLogEntry.Crash(1000, "main", "Error", "stack"),
        )
        val cache = listOf(
            ChatLogEntry.CacheRequest(1000, "session", "provider", "Provider", "model", request),
            ChatLogEntry.RequestUsage(1000, "model", "provider", "Provider", 100, 20, 0, 0, 120),
        )
        val reasoning = listOf(
            ChatLogEntry.ReasoningRequest(1000, "session", "provider", "Provider", "model", request),
            ChatLogEntry.ReasoningResult(1000, "session", "provider", "Provider", "model", request.stepId, 1, 20, 40),
        )
        for (errorEnabled in listOf(false, true)) {
            for (cacheEnabled in listOf(false, true)) {
                for (reasoningEnabled in listOf(false, true)) {
                    val selected = buildSet {
                        if (errorEnabled) add(ChatLogCategory.ERROR)
                        if (cacheEnabled) add(ChatLogCategory.CACHE)
                        if (reasoningEnabled) add(ChatLogCategory.REASONING)
                    }
                    val expected = buildList {
                        if (errorEnabled) addAll(errors)
                        if (cacheEnabled) addAll(cache)
                        if (reasoningEnabled) addAll(reasoning)
                    }
                    assertEquals(selected.toString(), expected, (errors + cache + reasoning).filter { selected.allows(it) })
                }
            }
        }
    }
}
