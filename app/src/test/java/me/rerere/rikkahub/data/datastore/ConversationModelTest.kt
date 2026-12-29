package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationModelTest {
    private val first = Model(modelId = "first")
    private val second = Model(modelId = "second")
    private val third = Model(modelId = "third")
    private val owner = Assistant(chatModelId = first.id)
    private val other = Assistant(chatModelId = third.id)
    private val settings = Settings(
        assistantId = other.id,
        assistants = listOf(owner, other),
        chatModelId = third.id,
        providers = listOf(ProviderSetting.OpenAI(models = listOf(first, second, third))),
    )
    private val conversation = Conversation(assistantId = owner.id, messageNodes = emptyList())

    @Test fun conversationsKeepIndependentModelsDespiteCurrentAssistantChanges() {
        val a = conversation.copy(chatModelId = first.id)
        val c = conversation.copy(id = Uuid.random(), chatModelId = second.id)
        listOf(settings, settings.copy(assistantId = owner.id)).forEach { current ->
            assertEquals(first, current.getChatModel(a))
            assertEquals(second, current.getChatModel(c))
        }
        assertEquals(first.id, owner.chatModelId)
    }

    @Test fun unselectedConversationUsesItsOwnerThenGlobalDefault() {
        assertEquals(first, settings.getChatModel(conversation))
        assertEquals(third, settings.copy(assistants = listOf(owner.copy(chatModelId = null), other)).getChatModel(conversation))
        assertNull(settings.copy(assistants = listOf(other)).getChatModel(conversation))
    }

    @Test fun deletedSelectionDoesNotSilentlySendToAnotherModel() {
        assertNull(settings.getChatModel(conversation.copy(chatModelId = Uuid.random())))
    }

    @Test fun selectionSurvivesExportAndOldConversationsStillLoad() {
        val json = Json { encodeDefaults = true }
        val selected = conversation.copy(chatModelId = second.id)
        assertEquals(second, settings.getChatModel(json.decodeFromString<Conversation>(json.encodeToString(selected))))
        val old = json.encodeToString(conversation).replace(",\"chatModelId\":null", "")
        assertEquals(first, settings.getChatModel(json.decodeFromString<Conversation>(old)))
    }
}
