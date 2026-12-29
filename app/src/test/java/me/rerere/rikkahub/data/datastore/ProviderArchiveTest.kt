package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.aggregateCandidates
import me.rerere.rikkahub.data.ai.chatRouteCandidates
import me.rerere.rikkahub.data.ai.fallbackCandidates
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.ai.ModelListState
import me.rerere.rikkahub.ui.pages.setting.components.convertTo
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ProviderArchiveTest {
    private val primary = Model(modelId = "same-model")
    private val backup = primary.copy(id = Uuid.random())
    private val third = primary.copy(id = Uuid.random())
    private val providers = listOf(
        ProviderSetting.OpenAI(name = "Primary", apiKey = "test-key", models = listOf(primary)),
        ProviderSetting.OpenAI(name = "Backup", models = listOf(backup)),
        ProviderSetting.OpenAI(name = "Third", models = listOf(third)),
    )
    private val initial = Settings(
        providers = providers,
        chatModelId = primary.id,
        favoriteModels = listOf(primary.id, backup.id),
        assistants = listOf(Assistant(chatModelId = primary.id)),
        aggregateModels = listOf(AggregateModel(name = "Group", modelIds = listOf(primary.id, backup.id, third.id))),
        chatFailoverEnabled = true,
        chatFallbackModelIds = mapOf(primary.id to listOf(backup.id, third.id)),
    )

    @Test
    fun `archiving is reversible without changing order favorites defaults or references`() {
        val archived = initial.setProviderArchived(providers[0].id, true)
        assertEquals(providers.map { it.id }, archived.providers.map { it.id })
        assertEquals(initial.favoriteModels, archived.favoriteModels)
        assertEquals(initial.chatModelId, archived.chatModelId)
        assertEquals(initial.assistants, archived.assistants)
        assertEquals(initial.aggregateModels, archived.aggregateModels)
        assertEquals(initial.chatFallbackModelIds, archived.chatFallbackModelIds)
        assertEquals(primary, archived.findModelById(primary.id))
        assertEquals(providers[0].id, primary.findProvider(archived.providers)!!.id)
        assertEquals(initial, archived.setProviderArchived(providers[0].id, false))
        assertEquals(initial, initial.setProviderArchived(Uuid.random(), true))
    }

    @Test
    fun `preferences reload and backup restore preserve archived built in providers`() {
        val provider = DEFAULT_PROVIDERS.first().copyProvider(enabled = false)
        val archived = Settings(providers = listOf(provider)).setProviderArchived(provider.id, true)
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(archived)
        val reloaded = Settings(providers = JsonInstant.decodeFromString(preferences[SettingsStore.PROVIDERS]!!))
            .resolveDefaultProviders()
        val backupRestored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(archived))
            .resolveDefaultProviders()
        for (settings in listOf(reloaded, backupRestored)) {
            val saved = settings.providers.first { it.id == provider.id }
            assertTrue(saved.archived)
            assertFalse(saved.enabled)
            assertEquals(1, settings.providers.count { it.id == provider.id })
            assertFalse(settings.setProviderArchived(saved.id, false).providers.first { it.id == saved.id }.enabled)
        }
    }

    @Test
    fun `protocol changes preserve archive and enable state`() {
        for (provider in providers.take(1).map { it.copy(archived = true, enabled = false) }) {
            for (type in ProviderSetting.Types) {
                val converted = provider.convertTo(type)
                assertTrue(converted.archived)
                assertFalse(converted.enabled)
                assertEquals(provider.id, converted.id)
                assertEquals(provider.models, converted.models)
            }
        }
    }

    @Test
    fun `requests reject archived owners even when model overrides credentials`() {
        val overridden = primary.copy(providerOverwrite = ProviderSetting.Claude(apiKey = "override"))
        val owner = providers[0].copy(models = listOf(overridden), archived = true)
        val error = runCatching { overridden.findProviderForRequest(listOf(owner)) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(error!!.message!!.contains("Primary"))
        assertTrue(error.message!!.contains("已归档"))
        assertEquals(overridden.providerOverwrite!!.id,
            overridden.findProviderForRequest(listOf(owner.copy(archived = false)))!!.id)
    }

    @Test
    fun `only the owning supplier controls archive even when override was copied earlier`() {
        val model = primary.copy(providerOverwrite = ProviderSetting.Google(archived = true))
        val owner = providers[0].copy(models = listOf(model))
        assertFalse(model.isProviderArchived(listOf(owner)))
        assertEquals(model.providerOverwrite!!.id, model.findProviderForRequest(listOf(owner))!!.id)
    }

    @Test
    fun `background fallbacks and chat routes skip archived primary and backup`() {
        val archived = initial.setProviderArchived(providers[0].id, true).setProviderArchived(providers[1].id, true)
        assertEquals(listOf(third), fallbackCandidates(archived.providers, primary, listOf(backup.id, third.id)) { true })
        assertEquals(listOf(third), archived.chatRouteCandidates(primary))
        assertEquals(listOf(primary, backup, third), initial.chatRouteCandidates(primary))
    }

    @Test
    fun `aggregate skips archived models without deleting their references`() {
        val archived = initial.setProviderArchived(providers[0].id, true)
        val group = archived.aggregateModels.single()
        val plan = aggregateCandidates(group, archived, emptyList(), needsTools = false)
        assertEquals(listOf(backup, third), plan.models)
        assertTrue(plan.skipped.single().contains("供应商已归档"))
        assertEquals(listOf(primary.id, backup.id, third.id), group.modelIds)
    }

    @Test
    fun `model picker hides archive while retaining current selection for display`() {
        val archived = initial.setProviderArchived(providers[0].id, true)
        val picker = ModelListState(primary.id, archived.providers, primary.type)
        assertEquals(primary, picker.currentModel)
        assertFalse(picker.filteredProviders.any { it.id == providers[0].id })
        picker.update(primary.id, initial.providers, primary.type)
        assertTrue(picker.filteredProviders.any { it.id == providers[0].id })
    }

    @Test
    fun `archive confirmation identifies configured defaults assistants aggregates and backups`() {
        assertEquals(listOf("默认模型", "助手默认模型", "聚合模型"), initial.providerArchiveReferences(providers[0]))
        assertEquals(listOf("聚合模型", "备用模型"), initial.providerArchiveReferences(providers[1]))
        assertTrue(initial.providerArchiveReferences(ProviderSetting.Google()).isEmpty())
    }
}
