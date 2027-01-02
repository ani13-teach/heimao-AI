package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Test

class McpRequestSettingsTest {
    @Test fun `old settings use a 30 second MCP timeout`() {
        val settings = JsonInstant.decodeFromString<Settings>("{}")
        assertEquals(30, settings.mcpRequestTimeoutSeconds)
        assertEquals(30_000L, settings.mcpRequestTimeoutMillis)
    }

    @Test fun `MCP timeout survives preferences and full backup serialization`() {
        for (seconds in listOf(1, 30, 120, 789, Int.MAX_VALUE)) {
            val settings = Settings(mcpRequestTimeoutSeconds = seconds)
            val restored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(settings))
            assertEquals(seconds, restored.mcpRequestTimeoutSeconds)
            assertEquals(seconds.toLong() * 1_000L, restored.mcpRequestTimeoutMillis)
            val preferences = mutablePreferencesOf()
            preferences.writeSettings(restored)
            assertEquals(seconds, preferences[SettingsStore.MCP_REQUEST_TIMEOUT_SECONDS])
        }
    }

    @Test fun `nonpositive stored timeout is narrowed to a positive duration`() {
        for (seconds in listOf(0, -1, Int.MIN_VALUE)) {
            val settings = Settings(mcpRequestTimeoutSeconds = seconds)
            val preferences = mutablePreferencesOf()
            preferences.writeSettings(settings)
            assertEquals(1, preferences[SettingsStore.MCP_REQUEST_TIMEOUT_SECONDS])
            assertEquals(1_000L, settings.mcpRequestTimeoutMillis)
        }
    }
}
