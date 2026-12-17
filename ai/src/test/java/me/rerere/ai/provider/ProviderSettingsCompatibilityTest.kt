package me.rerere.ai.provider

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProviderSettingsCompatibilityTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `legacy OpenAI settings keep credentials endpoint model and custom parameters`() {
        for (mode in listOf("AUTO", "ENABLED", "DISABLED")) {
            for (route in listOf("OFF", "OPENAI", "OPENROUTER")) {
                val saved = """{
                    "type":"openai","name":"Relay","apiKey":"test-only","baseUrl":"https://relay.example/v1",
                    "chatCompletionsPath":"/custom/chat","useResponseApi":true,"includeHistoryReasoning":false,
                    "promptCacheKeyMode":"$mode","sessionAffinity":"$route",
                    "models":[{"modelId":"gpt-test","streamOutput":false,"promptCacheKeyEnabled":true,
                    "customHeaders":[{"name":"X-Session-Id","value":"manual"}],
                    "customBodies":[{"key":"prompt_cache_key","value":"manual"}]}]
                }"""
                val provider = json.decodeFromString<ProviderSetting>(saved) as ProviderSetting.OpenAI
                assertEquals("Relay", provider.name)
                assertEquals("test-only", provider.apiKey)
                assertEquals("https://relay.example/v1", provider.baseUrl)
                assertEquals("/custom/chat", provider.chatCompletionsPath)
                assertTrue(provider.useResponseApi)
                assertFalse(provider.includeHistoryReasoning)
                val model = provider.models.single()
                assertEquals("gpt-test", model.modelId)
                assertEquals(false, model.streamOutput)
                assertEquals(listOf(CustomHeader("X-Session-Id", "manual")), model.customHeaders)
                assertEquals(listOf(CustomBody("prompt_cache_key", JsonPrimitive("manual"))), model.customBodies)
                val encoded = json.encodeToJsonElement(ProviderSetting.serializer(), provider).jsonObject
                assertFalse(encoded.containsKey("promptCacheKeyMode"))
                assertFalse(encoded.containsKey("sessionAffinity"))
                assertFalse(encoded["models"]!!.jsonArray.single().jsonObject.containsKey("promptCacheKeyEnabled"))
                assertEquals(provider, json.decodeFromJsonElement<ProviderSetting>(encoded))
            }
        }
    }

    @Test
    fun `OpenAI per-model cache switches default on and persist independently`() {
        val oldModel = json.decodeFromString<Model>("""{"modelId":"gpt-test"}""")
        assertTrue(oldModel.openAiPromptCacheKeyEnabled)
        assertTrue(oldModel.openAiSessionAffinityEnabled)
        for (model in listOf(oldModel.copy(openAiPromptCacheKeyEnabled = false), oldModel.copy(openAiSessionAffinityEnabled = false))) {
            val provider = ProviderSetting.OpenAI(models = listOf(model))
            val restored = json.decodeFromString<ProviderSetting.OpenAI>(Json.encodeToString(ProviderSetting.OpenAI.serializer(), provider))
            assertEquals(model, restored.models.single())
        }
    }

    @Test
    fun `Claude cache defaults and saved choices survive serialization and copying`() {
        for (provider in listOf(ProviderSetting.Claude(), json.decodeFromString<ProviderSetting.Claude>("{}"))) {
            assertTrue(provider.promptCaching)
            assertEquals(ClaudePromptCacheTtl.FIVE_MINUTES, provider.promptCacheTtl)
        }
        for (caching in listOf(false, true)) {
            for (ttl in ClaudePromptCacheTtl.entries) {
                val saved = """{"promptCaching":$caching,"promptCacheTtl":"${if (ttl == ClaudePromptCacheTtl.ONE_HOUR) "1h" else "5m"}","sessionAffinity":"OPENAI"}"""
                val configured = json.decodeFromString<ProviderSetting.Claude>(saved)
                assertEquals(caching, configured.promptCaching)
                assertEquals(ttl, configured.promptCacheTtl)
                assertEquals(configured, json.decodeFromString<ProviderSetting.Claude>(json.encodeToString(ProviderSetting.Claude.serializer(), configured)))
                val renamed = configured.copyProvider(name = "Renamed") as ProviderSetting.Claude
                assertEquals(caching, renamed.promptCaching)
                assertEquals(ttl, renamed.promptCacheTtl)
            }
        }
    }
}
