package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class HistoricalModelTest {
    private val model = Model(modelId = "claude-test", displayName = "历史模型")
    private val other = Model(modelId = "other", displayName = "另一个模型")
    private val provider = ProviderSetting.OpenAI(name = "历史供应商", models = listOf(model, other))
    private val initial = Settings(providers = listOf(provider))

    @Test
    fun `message label includes its provider before and after deletion and settings reload`() {
        val expected = "历史模型（历史供应商）"
        val deleted = initial.deleteProvider(provider.id).preservingModelHistoryFrom(initial)
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(deleted)
        val reloaded = Settings(
            providers = JsonInstant.decodeFromString(preferences[SettingsStore.PROVIDERS]!!),
            modelHistory = JsonInstant.decodeFromString(preferences[SettingsStore.MODEL_HISTORY]!!),
        )
        val restored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(deleted))

        for (settings in listOf(initial, deleted, reloaded, restored)) {
            val historicalModel = requireNotNull(settings.findModelForHistory(model.id))
            assertEquals(expected, settings.modelLabelForHistory(historicalModel))
        }
    }

    @Test
    fun `same model name from different providers retains each provider after deletion`() {
        val duplicate = model.copy(id = Uuid.random())
        val secondProvider = provider.copy(id = Uuid.random(), name = "另一供应商", models = listOf(duplicate))
        val before = initial.copy(providers = listOf(provider, secondProvider))
        val deleted = before.copy(providers = emptyList()).preservingModelHistoryFrom(before)

        assertEquals("历史模型（历史供应商）", deleted.modelLabelForHistory(
            requireNotNull(deleted.findModelForHistory(model.id))
        ))
        assertEquals("历史模型（另一供应商）", deleted.modelLabelForHistory(
            requireNotNull(deleted.findModelForHistory(duplicate.id))
        ))
    }

    @Test
    fun `unknown or blank provider names leave the model label readable`() {
        assertEquals(model.displayName, Settings(providers = emptyList()).modelLabelForHistory(model))
        val blankName = initial.copy(providers = listOf(provider.copy(name = " ")))
        assertEquals(model.displayName, blankName.modelLabelForHistory(model))
    }

    @Test
    fun `deleting one model preserves its historical label without making it available`() {
        val deleted = initial.copy(providers = listOf(provider.copy(models = listOf(other))))
            .preservingModelHistoryFrom(initial)

        assertHistory(deleted)
        assertEquals(other, deleted.findModelById(other.id))
        assertEquals(listOf(model.id), deleted.modelHistory.map { it.id })
        assertTrue(deleted.providers.single().models.none { it.id == model.id })
        assertEquals(deleted, deleted.preservingModelHistoryFrom(deleted))
    }

    @Test
    fun `deleting provider preserves all labels through preferences reload and backup restore`() {
        val deleted = initial.deleteProvider(provider.id).preservingModelHistoryFrom(initial)
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(deleted)
        val reloaded = Settings(
            providers = JsonInstant.decodeFromString(preferences[SettingsStore.PROVIDERS]!!),
            modelHistory = JsonInstant.decodeFromString(preferences[SettingsStore.MODEL_HISTORY]!!),
        )
        val restored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(deleted))

        for (settings in listOf(deleted, reloaded, restored)) {
            assertHistory(settings)
            assertEquals(other.displayName, settings.findModelForHistory(other.id)?.displayName)
            assertTrue(settings.providers.isEmpty())
        }
    }

    @Test
    fun `deleting aggregate and its candidates retains aggregate name and actual provider`() {
        val aggregate = AggregateModel(name = "组合模型", modelIds = listOf(model.id, other.id))
        val before = initial.copy(aggregateModels = listOf(aggregate))
        val deleted = before.copy(providers = emptyList(), aggregateModels = emptyList())
            .preservingModelHistoryFrom(before)

        assertHistory(deleted)
        assertEquals(aggregate.name, deleted.findModelForHistory(aggregate.id)?.displayName)
        assertEquals("聚合模型", deleted.findModelProviderNameForHistory(aggregate.id))
        assertNull(deleted.findModelById(aggregate.id))
        assertTrue(deleted.chatModelProviders().isEmpty())
    }

    @Test
    fun `later deletions retain earlier history and unrelated changes add no history`() {
        val first = initial.copy(providers = listOf(provider.copy(models = listOf(other))))
            .preservingModelHistoryFrom(initial)
        val second = first.copy(providers = emptyList(), modelHistory = emptyList())
            .preservingModelHistoryFrom(first)

        assertHistory(second)
        assertEquals(setOf(model.id, other.id), second.modelHistory.map { it.id }.toSet())
        assertTrue(initial.copy(dynamicColor = !initial.dynamicColor)
            .preservingModelHistoryFrom(initial).modelHistory.isEmpty())
    }

    @Test
    fun `active configuration takes precedence and a second deletion remembers its latest name`() {
        val deleted = initial.deleteProvider(provider.id).preservingModelHistoryFrom(initial)
        val renamed = model.copy(displayName = "新名称")
        val recreated = deleted.copy(providers = listOf(provider.copy(name = "新供应商", models = listOf(renamed))))
            .preservingModelHistoryFrom(deleted)

        assertEquals(renamed, recreated.findModelForHistory(model.id))
        assertEquals(renamed, recreated.modelsForHistoryById()[model.id])
        assertEquals("新供应商", recreated.findModelProviderNameForHistory(model.id))
        val deletedAgain = recreated.deleteProvider(provider.id).preservingModelHistoryFrom(recreated)
        assertEquals("新名称", deletedAgain.findModelForHistory(model.id)?.displayName)
        assertEquals("新供应商", deletedAgain.findModelProviderNameForHistory(model.id))
        assertEquals(1, deletedAgain.modelHistory.count { it.id == model.id })
    }

    @Test
    fun `history stores display metadata without provider credentials or request configuration`() {
        val secretModel = model.copy(providerOverwrite = ProviderSetting.OpenAI(apiKey = "override-secret"))
        val before = initial.copy(providers = listOf(provider.copy(apiKey = "provider-secret", models = listOf(secretModel))))
        val deleted = before.copy(providers = emptyList()).preservingModelHistoryFrom(before)
        val encoded = JsonInstant.encodeToString(deleted.modelHistory)

        assertFalse(encoded.contains("provider-secret"))
        assertFalse(encoded.contains("override-secret"))
        assertNull(deleted.findModelForHistory(model.id)?.providerOverwrite)
    }

    @Test
    fun `completed messages keep model identity usage and route attribution after deletion`() {
        val message = UIMessage.assistant("已完成的回答").copy(
            modelId = model.id,
            aggregateModelId = Uuid.random(),
            chatRoutePrimaryModelId = other.id,
            finishedAt = UIMessage.assistant("").createdAt,
            usage = TokenUsage(promptTokens = 123, completionTokens = 45),
        )
        val encoded = JsonInstant.encodeToString(message)
        val deleted = initial.deleteProvider(provider.id).preservingModelHistoryFrom(initial)
        val restored = JsonInstant.decodeFromString<UIMessage>(encoded)

        assertEquals(message, restored)
        assertEquals(model.displayName, deleted.findModelForHistory(restored.modelId)?.displayName)
        assertEquals(message.usage, restored.usage)
        assertEquals(message.chatRoutePrimaryModelId, restored.chatRoutePrimaryModelId)
    }

    @Test
    fun `older settings and unknown model references remain readable`() {
        val old = JsonInstant.decodeFromString<Settings>("{}")
        assertTrue(old.modelHistory.isEmpty())
        assertNull(old.findModelForHistory(null))
        assertNull(old.findModelForHistory(Uuid.random()))
        assertNull(old.findModelProviderNameForHistory(null))
    }

    private fun assertHistory(settings: Settings) {
        assertEquals(model.modelId, settings.findModelForHistory(model.id)?.modelId)
        assertEquals(model.displayName, settings.findModelForHistory(model.id)?.displayName)
        assertEquals(provider.name, settings.findModelProviderNameForHistory(model.id))
        assertEquals(model.displayName, settings.modelsForHistoryById()[model.id]?.displayName)
        assertNull(settings.findModelById(model.id))
    }
}
