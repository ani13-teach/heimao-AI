package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsItemOrderTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `older settings and empty preferences use the new default order`() {
        val expected = listOf(
            "providers", "assistants", "default_model", "general", "preferences", "color_mode",
            "search", "extensions", "mcp", "backup", "storage", "logs",
        )
        assertEquals(expected, json.decodeFromString<Settings>("{}").settingsItemOrder)
        assertEquals(expected, mutablePreferencesOf().readSettingsItemOrder())
    }

    @Test
    fun `saved order survives preferences and backup round trips`() {
        val order = DEFAULT_SETTINGS_ITEM_ORDER.reversed()
        val settings = Settings(settingsItemOrder = order)
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(settings)
        assertEquals(order, preferences.readSettingsItemOrder())
        assertEquals(order, json.decodeFromString<Settings>(json.encodeToString(settings)).settingsItemOrder)
    }

    @Test
    fun `unknown and duplicate entries are removed and missing entries appended`() {
        val partial = listOf("logs", "general", "logs", "removed_item")
        val expected = listOf("logs", "general") + DEFAULT_SETTINGS_ITEM_ORDER.filterNot {
            it == "logs" || it == "general"
        }
        assertEquals(expected, partial.normalizedSettingsItemOrder())
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(Settings(settingsItemOrder = partial))
        assertEquals(expected, preferences.readSettingsItemOrder())
    }

    @Test
    fun `restoring defaults replaces an existing custom order`() {
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(Settings(settingsItemOrder = DEFAULT_SETTINGS_ITEM_ORDER.reversed()))
        preferences.writeSettings(Settings(settingsItemOrder = DEFAULT_SETTINGS_ITEM_ORDER))
        assertEquals(DEFAULT_SETTINGS_ITEM_ORDER, preferences.readSettingsItemOrder())
    }
}
