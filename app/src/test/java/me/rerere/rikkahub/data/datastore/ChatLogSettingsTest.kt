package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.log.ChatLogCategory
import me.rerere.rikkahub.data.log.ChatLogLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatLogSettingsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `old preferences and backups retain their recording scope`() {
        val expectedByLevel = mapOf(
            ChatLogLevel.OFF to emptySet(),
            ChatLogLevel.ERRORS_ONLY to setOf(ChatLogCategory.ERROR),
            ChatLogLevel.ALL to ChatLogCategory.entries.toSet(),
        )
        for ((level, expected) in expectedByLevel) {
            val preferences = mutablePreferencesOf(SettingsStore.CHAT_LOG_LEVEL to level.name)
            assertEquals(expected, preferences.readChatLogCategories())
            val restored = json.decodeFromString<Settings>("""{"chatLogLevel":"${level.name}"}""")
            assertEquals(expected, restored.chatLogCategories)
        }
        assertEquals(ChatLogCategory.entries.toSet(), mutablePreferencesOf().readChatLogCategories())
        assertEquals(ChatLogCategory.entries.toSet(), json.decodeFromString<Settings>("{}").chatLogCategories)
    }

    @Test
    fun `empty partial and full selections survive saving and backup round trips`() {
        val selections = listOf(
            emptySet(),
            setOf(ChatLogCategory.ERROR),
            setOf(ChatLogCategory.CACHE),
            setOf(ChatLogCategory.REASONING),
            setOf(ChatLogCategory.ERROR, ChatLogCategory.CACHE),
            setOf(ChatLogCategory.ERROR, ChatLogCategory.REASONING),
            setOf(ChatLogCategory.CACHE, ChatLogCategory.REASONING),
            ChatLogCategory.entries.toSet(),
        )
        val preferences = mutablePreferencesOf()
        for (selection in selections) {
            val settings = Settings(chatLogCategories = selection)
            preferences.writeSettings(settings)
            assertEquals(selection, preferences.readChatLogCategories())
            val restored = json.decodeFromString<Settings>(json.encodeToString(settings))
            assertEquals(selection, restored.chatLogCategories)
        }
    }

    @Test
    fun `explicit checkbox selection takes priority over the old level`() {
        val preferences = mutablePreferencesOf(
            SettingsStore.CHAT_LOG_LEVEL to ChatLogLevel.ALL.name,
            SettingsStore.CHAT_LOG_CATEGORIES to emptySet<String>(),
        )
        assertEquals(emptySet<ChatLogCategory>(), preferences.readChatLogCategories())
        assertEquals(
            setOf(ChatLogCategory.REASONING),
            json.decodeFromString<Settings>("""{"chatLogLevel":"OFF","chatLogCategories":["REASONING"]}""").chatLogCategories,
        )
        assertEquals(
            emptySet<ChatLogCategory>(),
            json.decodeFromString<Settings>("""{"chatLogLevel":"ALL","chatLogCategories":[]}""").chatLogCategories,
        )
    }
}
