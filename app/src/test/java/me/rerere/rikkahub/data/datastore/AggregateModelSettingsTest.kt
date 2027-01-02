package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class AggregateModelSettingsTest {
    private val a = Model(modelId = "first")
    private val b = Model(modelId = "second", abilities = listOf(ModelAbility.TOOL), inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
    private val aggregate = AggregateModel(name = "daily", modelIds = listOf(b.id, a.id))
    private val settings = Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(a, b))), aggregateModels = listOf(aggregate))
    private val json = JsonInstant

    @Test fun `old settings default to no aggregates`() {
        assertTrue(json.decodeFromString<Settings>("{}").aggregateModels.isEmpty())
    }

    @Test fun `name stable identity and order survive backups and preference saves`() {
        val restored = json.decodeFromString<Settings>(json.encodeToString(settings))
        assertEquals(listOf(aggregate), restored.aggregateModels)
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(restored)
        assertEquals(listOf(aggregate), json.decodeFromString<List<AggregateModel>>(preferences[SettingsStore.AGGREGATE_MODELS]!!))
        preferences.writeSettings(restored.copy(aggregateModels = emptyList()))
        assertEquals(emptyList<AggregateModel>(), json.decodeFromString<List<AggregateModel>>(preferences[SettingsStore.AGGREGATE_MODELS]!!))
    }

    @Test fun `saving requires a name and at least two distinct real chat models`() {
        assertNull(aggregate.validationError(settings))
        assertNotNull(aggregate.copy(name = " ").validationError(settings))
        assertNotNull(aggregate.copy(modelIds = listOf(a.id)).validationError(settings))
        assertNotNull(aggregate.copy(modelIds = listOf(a.id, a.id)).validationError(settings))
        assertNotNull(aggregate.copy(modelIds = listOf(a.id, aggregate.id)).validationError(settings))
        assertNotNull(aggregate.copy(modelIds = listOf(a.id, Uuid.random())).validationError(settings))
        val nonChat = settings.copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(a, b.copy(type = ModelType.IMAGE)))))
        assertNotNull(aggregate.validationError(nonChat))
    }

    @Test fun `chat selection resolves aggregate name and combined capabilities without storing a fake supplier`() {
        val selected = settings.findModelById(aggregate.id)!!
        assertEquals("daily", selected.displayName)
        assertTrue(ModelAbility.TOOL in selected.abilities)
        assertTrue(Modality.IMAGE in selected.inputModalities)
        assertEquals(AGGREGATE_PROVIDER_ID, settings.chatModelProviders().first().id)
        assertEquals(listOf(aggregate.id), settings.chatModelProviders().first().models.map { it.id })
        assertFalse(settings.providers.any { it.id == AGGREGATE_PROVIDER_ID })
        assertNull(selected.findProvider(settings.providers))
        assertEquals(a, settings.findModelById(a.id))
    }

    @Test fun `aggregate and ordinary favorites keep their order after preference saves and reloads`() {
        val favorites = listOf(b.id, aggregate.id, a.id)
        val restored = json.decodeFromString<Settings>(
            json.encodeToString(settings.copy(favoriteModels = favorites))
        )
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(restored.copy(favoriteModels = restored.validFavoriteModelIds()))
        val reloaded = restored.copy(
            favoriteModels = json.decodeFromString(preferences[SettingsStore.FAVORITE_MODELS]!!),
            aggregateModels = json.decodeFromString(preferences[SettingsStore.AGGREGATE_MODELS]!!),
        )
        assertEquals(favorites, reloaded.validFavoriteModelIds())
        assertEquals(aggregate.name, reloaded.chatModelProviders().findModelById(aggregate.id)?.displayName)
        preferences.writeSettings(reloaded.copy(favoriteModels = listOf(b.id, a.id)))
        assertEquals(listOf(b.id, a.id), json.decodeFromString<List<Uuid>>(preferences[SettingsStore.FAVORITE_MODELS]!!))
    }

    @Test fun `renamed aggregates and disabled ordinary models keep their favorites`() {
        val renamed = settings.copy(
            favoriteModels = listOf(aggregate.id, a.id),
            aggregateModels = listOf(aggregate.copy(name = "renamed")),
            providers = settings.providers.map { it.copyProvider(enabled = false) },
        )
        assertEquals(listOf(aggregate.id, a.id), renamed.validFavoriteModelIds())
        assertEquals("renamed", renamed.chatModelProviders().findModelById(aggregate.id)?.displayName)
    }

    @Test fun `deleted models are removed from favorites without removing remaining aggregates`() {
        val favorites = settings.copy(favoriteModels = listOf(aggregate.id, a.id, Uuid.random(), b.id))
        assertEquals(listOf(aggregate.id, a.id, b.id), favorites.validFavoriteModelIds())
        assertEquals(listOf(a.id, b.id), favorites.copy(aggregateModels = emptyList()).validFavoriteModelIds())
        assertEquals(listOf(aggregate.id), favorites.copy(providers = emptyList()).validFavoriteModelIds())
        assertTrue(favorites.copy(providers = emptyList(), aggregateModels = emptyList()).validFavoriteModelIds().isEmpty())
    }

    @Test fun `interrupted message keeps actual model and next model through serialization`() {
        val message = UIMessage.assistant("partial").copy(
            modelId = b.id, aggregateModelId = aggregate.id, aggregateNextModelId = a.id,
        )
        assertEquals(message, json.decodeFromString<UIMessage>(json.encodeToString(message)))
    }

    @Test fun `old settings use a 300 second aggregate timeout independently of ordinary retry`() {
        val old = json.decodeFromString<Settings>("{}")
        assertEquals(300, old.aggregateModelTimeoutSeconds)
        val disabled = old.copy(autoRetryEnabled = false, autoRetryResumeEnabled = false)
        assertEquals(300, disabled.aggregateModelTimeoutSeconds)
    }

    @Test fun `aggregate timeout survives preferences and full backup serialization`() {
        for (seconds in listOf(1, 300, 789, Int.MAX_VALUE)) {
            val restored = json.decodeFromString<Settings>(json.encodeToString(settings.copy(aggregateModelTimeoutSeconds = seconds)))
            assertEquals(seconds, restored.aggregateModelTimeoutSeconds)
            val preferences = mutablePreferencesOf()
            preferences.writeSettings(restored)
            assertEquals(seconds, preferences[SettingsStore.AGGREGATE_MODEL_TIMEOUT_SECONDS])
            assertEquals(seconds.toLong() * 1_000L, restored.aggregateModelTimeoutMillis)
        }
    }

    @Test fun `invalid stored timeout is narrowed to a positive duration`() {
        val preferences = mutablePreferencesOf()
        preferences.writeSettings(settings.copy(aggregateModelTimeoutSeconds = 0))
        assertEquals(1, preferences[SettingsStore.AGGREGATE_MODEL_TIMEOUT_SECONDS])
    }

    @Test fun `disabled candidates can stay in configuration for later recovery`() {
        assertNull(aggregate.validationError(settings.copy(providers = settings.providers.map { it.copyProvider(enabled = false) })))
    }
}
