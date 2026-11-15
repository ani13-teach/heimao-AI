package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ChatFailoverSettingsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun `old backups leave failover disabled`() {
        val settings = json.decodeFromString<Settings>("{}")
        assertFalse(settings.chatFailoverEnabled)
        assertTrue(settings.chatFallbackModelIds.isEmpty())
    }

    @Test fun `switch and ordered routes survive backups and preference saves`() {
        val primary = Uuid.random()
        val otherPrimary = Uuid.random()
        val routes = mapOf(primary to listOf(Uuid.random(), Uuid.random()), otherPrimary to listOf(Uuid.random()))
        val settings = Settings(chatFailoverEnabled = true, chatFallbackModelIds = routes)
        val restored = json.decodeFromString<Settings>(json.encodeToString(settings))
        assertTrue(restored.chatFailoverEnabled)
        assertEquals(routes, restored.chatFallbackModelIds)
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(restored)
        assertEquals(true, preferences[SettingsStore.CHAT_FAILOVER_ENABLED])
        assertEquals(routes, json.decodeFromString<Map<Uuid, List<Uuid>>>(preferences[SettingsStore.CHAT_FALLBACK_MODELS]!!))
        preferences.writeSettings(restored.copy(chatFailoverEnabled = false))
        assertEquals(false, preferences[SettingsStore.CHAT_FAILOVER_ENABLED])
        assertEquals(routes, json.decodeFromString<Map<Uuid, List<Uuid>>>(preferences[SettingsStore.CHAT_FALLBACK_MODELS]!!))
    }
}
