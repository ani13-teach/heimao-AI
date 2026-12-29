package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderArchiveSettingsTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `old providers default to unarchived for every protocol`() {
        for (type in listOf("openai", "google", "claude")) {
            val provider = json.decodeFromString<ProviderSetting>("""{"type":"$type"}""")
            assertFalse(provider.archived)
            assertTrue(provider.isAvailable)
        }
    }

    @Test
    fun `archive round trip preserves credentials models and enabled state`() {
        val model = Model(modelId = "test-model")
        val providers = listOf(
            ProviderSetting.OpenAI(apiKey = "test-openai", models = listOf(model)),
            ProviderSetting.Google(apiKey = "test-google", models = listOf(model)),
            ProviderSetting.Claude(apiKey = "test-claude", models = listOf(model)),
        )
        for (provider in providers) for (enabled in listOf(false, true)) {
            val configured = provider.copyProvider(enabled = enabled)
            val archived = configured.copyProvider(archived = true)
            val restored = json.decodeFromString<ProviderSetting>(json.encodeToString(ProviderSetting.serializer(), archived))
            assertEquals(archived, restored)
            assertFalse(restored.isAvailable)
            assertEquals(enabled, restored.enabled)
            assertEquals(configured, restored.copyProvider(archived = false))
            assertTrue(archived.copyProvider(name = "Renamed").archived)
        }
    }
}
