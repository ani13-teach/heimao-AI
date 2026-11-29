package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ProviderDeletionTest {
    @Test
    fun `deleting a preset survives preferences reload and backup restore`() {
        val provider = DEFAULT_PROVIDERS.first()
        val deleted = Settings().deleteProvider(provider.id)
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(deleted)

        val reloaded = Settings(
            providers = JsonInstant.decodeFromString(preferences[SettingsStore.PROVIDERS]!!),
            deletedDefaultProviderIds = JsonInstant.decodeFromString(
                preferences[SettingsStore.DELETED_DEFAULT_PROVIDER_IDS]!!
            ),
        ).resolveDefaultProviders()
        val restored = JsonInstant.decodeFromString<Settings>(
            JsonInstant.encodeToString(deleted)
        ).resolveDefaultProviders()

        for (settings in listOf(reloaded, restored)) {
            assertFalse(settings.providers.any { it.id == provider.id })
            assertEquals(setOf(provider.id), settings.deletedDefaultProviderIds)
            assertEquals(DEFAULT_PROVIDERS.drop(1).map { it.id }, settings.providers.map { it.id })
        }
    }

    @Test
    fun `deleting every provider leaves the list empty after reload`() {
        val deleted = DEFAULT_PROVIDERS.fold(Settings()) { settings, provider ->
            settings.deleteProvider(provider.id)
        }
        val reloaded = JsonInstant.decodeFromString<Settings>(
            JsonInstant.encodeToString(deleted)
        ).resolveDefaultProviders().resolveDefaultProviders()

        assertTrue(reloaded.providers.isEmpty())
        assertEquals(DEFAULT_PROVIDERS.map { it.id }.toSet(), reloaded.deletedDefaultProviderIds)
    }

    @Test
    fun `deleting custom providers preserves other providers and previous preset deletions`() {
        val preset = DEFAULT_PROVIDERS.first()
        val custom = ProviderSetting.OpenAI(name = "Custom", models = listOf(Model(modelId = "test")))
        val other = ProviderSetting.Google(name = "Other")
        val initial = Settings(providers = listOf(custom, other) + DEFAULT_PROVIDERS)
            .deleteProvider(preset.id)
        val deleted = initial.deleteProvider(custom.id).resolveDefaultProviders()

        assertEquals(initial.providers.filterNot { it.id == custom.id }, deleted.providers)
        assertEquals(setOf(preset.id), deleted.deletedDefaultProviderIds)
        assertEquals(deleted, deleted.deleteProvider(custom.id))
        assertEquals(deleted, deleted.deleteProvider(Uuid.random()))
    }

    @Test
    fun `older settings still receive missing presets and preserve custom configuration`() {
        val preset = DEFAULT_PROVIDERS.first().copyProvider(name = "Renamed", enabled = true)
        val custom = ProviderSetting.OpenAI(name = "Custom")
        val old = JsonInstant.decodeFromString<Settings>(
            """{"providers":${JsonInstant.encodeToString(listOf(custom, preset))}}"""
        )
        val resolved = old.resolveDefaultProviders()

        assertTrue(resolved.deletedDefaultProviderIds.isEmpty())
        assertEquals(listOf(custom.id, preset.id), resolved.providers.take(2).map { it.id })
        assertEquals("Renamed", resolved.providers[1].name)
        assertTrue(resolved.providers[1].enabled)
        assertTrue(resolved.providers[1].builtIn)
        assertTrue(DEFAULT_PROVIDERS.all { expected -> resolved.providers.any { it.id == expected.id } })
        assertEquals(DEFAULT_PROVIDERS.map { it.id }, Settings(providers = emptyList()).resolveDefaultProviders().providers.map { it.id })
    }
}
