package me.rerere.rikkahub.data.ai

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryMode
import me.rerere.rikkahub.data.model.memoryMode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryModeTest {
    @Test
    fun `memory enablement is independent of shared scope`() {
        for (enabled in listOf(false, true)) {
            for (global in listOf(false, true)) {
                val assistant = Assistant(enableMemory = enabled, useGlobalMemory = global)
                assertEquals(if (enabled) MemoryMode.ORDINARY else MemoryMode.OFF, assistant.memoryMode)
            }
        }
        assertEquals(emptySet<String>(), MemoryMode.OFF.toolNames)
        assertEquals(setOf("memory_tool"), MemoryMode.ORDINARY.toolNames)
    }

    @Test
    fun `legacy layered configuration loads as ordinary memory and preserves scope`() {
        for (enabled in listOf(false, true)) {
            for (global in listOf(false, true)) {
                val assistant = JsonInstant.decodeFromString<Assistant>(
                    """{"name":"existing assistant","enableMemory":$enabled,"useGlobalMemory":$global,"useLayeredMemory":true}""",
                )
                assertEquals("existing assistant", assistant.name)
                assertEquals(enabled, assistant.enableMemory)
                assertEquals(global, assistant.useGlobalMemory)
                assertEquals(if (enabled) MemoryMode.ORDINARY else MemoryMode.OFF, assistant.memoryMode)
                assertFalse(JsonInstant.encodeToString(assistant).contains("useLayeredMemory"))
            }
        }
    }

    @Test
    fun `retired memory tools are excluded from both request modes`() {
        for (mode in MemoryMode.entries) {
            for (name in listOf("memory_read", "memory_write", "memory_consolidate")) {
                assertFalse(mode.allowsMemoryTool(name))
            }
            assertTrue(mode.allowsMemoryTool("workspace_search"))
        }
    }
}
