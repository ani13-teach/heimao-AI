package me.rerere.rikkahub.data.log

import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class CacheAssistantContextTest {
    @Test
    fun `snapshot records cache relevant switches and selected identities without private values`() {
        val mode = Uuid.random()
        val mcp = Uuid.random()
        val assistant = Assistant(
            name = "private name", systemPrompt = "private prompt", messageTemplate = "private template",
            temperature = 0.5f, topP = 0.9f, maxTokens = 4096,
            enableMemory = true, enableWebSearch = true, enableChatImages = false,
            mcpServers = setOf(mcp), localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.AskUser),
            modeInjectionIds = setOf(mode), enabledSkills = setOf("private skill"),
            customHeaders = listOf(me.rerere.ai.provider.CustomHeader("Authorization", "private-key")),
        )
        val context = cacheAssistantContext(assistant, "conversation", Settings(), "private conversation prompt", emptySet())
        assertEquals(assistant.id.toString(), context.assistantId)
        assertEquals("conversation", context.conversationId)
        assertEquals(true, context.settings["enableMemory"]!!.jsonPrimitive.boolean)
        assertFalse(context.settings.containsKey("useLayeredMemory"))
        assertEquals(false, context.settings["enableChatImages"]!!.jsonPrimitive.boolean)
        assertEquals(listOf(mode.toString()), context.settings["modeInjectionIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf(mcp.toString()), context.settings["mcpServerIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("time_info", "ask_user"), context.settings["localTools"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(context.settings["conversationSystemPromptUsed"]!!.jsonPrimitive.boolean)
        assertFalse(context.toString().contains("private"))
    }

    @Test
    fun `conversation overrides record effective injection selection including an empty selection`() {
        val assistant = Assistant(modeInjectionIds = setOf(Uuid.random()), allowConversationSystemPrompt = true, allowConversationPromptInjection = true)
        val selected = Uuid.random()
        val withOverride = cacheAssistantContext(assistant, "c", Settings(), "override", setOf(selected))
        assertEquals(listOf(selected.toString()), withOverride.settings["modeInjectionIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(withOverride.settings["conversationSystemPromptUsed"]!!.jsonPrimitive.boolean)
        val empty = cacheAssistantContext(assistant, "c", Settings(), null, emptySet())
        assertTrue(empty.settings["modeInjectionIds"]!!.jsonArray.isEmpty())
        assertFalse(empty.settings["conversationSystemPromptUsed"]!!.jsonPrimitive.boolean)
    }
}
