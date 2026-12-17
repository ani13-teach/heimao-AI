package me.rerere.rikkahub.data.model

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class AssistantChatImageSettingsTest {
    @Test fun `older assistant settings enable chat images by default`() {
        val restored = JsonInstant.decodeFromString<Assistant>("""{"name":"existing assistant"}""")
        assertTrue(restored.enableChatImages)
    }

    @Test fun `chat image switch survives export and remains independent per assistant`() {
        val assistants = listOf(Assistant(name = "images", enableChatImages = true), Assistant(name = "text", enableChatImages = false))
        val restored = JsonInstant.decodeFromString<List<Assistant>>(JsonInstant.encodeToString(assistants))
        assertEquals(assistants, restored)
        assertTrue(restored.first().enableChatImages)
        assertFalse(restored.last().enableChatImages)
        val updated = restored.map { if (it.id == restored.first().id) it.copy(enableChatImages = false) else it }
        assertEquals(restored.last(), updated.last())
        assertFalse(updated.first().enableChatImages)
    }
}
