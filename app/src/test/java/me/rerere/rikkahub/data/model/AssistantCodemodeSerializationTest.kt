package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantCodemodeSerializationTest {
    @Test
    fun `assistant without legacy setting loads normally`() {
        val assistant = JsonInstant.decodeFromString<Assistant>("""{"name":"legacy","localTools":[]}""")
        assertEquals("legacy", assistant.name)
        assertTrue(assistant.localTools.isEmpty())
    }

    @Test
    fun `legacy codemode setting is ignored and omitted from saved settings`() {
        listOf(true, false).forEach { enabled ->
            val assistant = JsonInstant.decodeFromString<Assistant>(
                """{"name":"configured","enableWorkspaceCodemode":$enabled,"localTools":[]}"""
            )
            val encoded = JsonInstant.encodeToString(assistant)
            assertEquals("configured", assistant.name)
            assertTrue(assistant.localTools.isEmpty())
            assertFalse(encoded.contains("enableWorkspaceCodemode"))
            assertEquals(assistant, JsonInstant.decodeFromString<Assistant>(encoded))
        }
    }
}
