package me.rerere.rikkahub.ui.pages.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.validationError
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.mcp.McpManager
import kotlin.uuid.Uuid

class SettingVM(
    private val settingsStore: SettingsStore,
    private val mcpManager: McpManager
) :
    ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, Settings(init = true, providers = emptyList()))

    fun updateSettings(settings: Settings) {
        viewModelScope.launch {
            settingsStore.transformLatest { current ->
                current.copy(
                    dynamicColor = settings.dynamicColor,
                    themeId = settings.themeId,
                    customThemes = settings.customThemes,
                    displaySetting = settings.displaySetting,
                    autoRetryEnabled = settings.autoRetryEnabled,
                    autoRetryResumeEnabled = settings.autoRetryResumeEnabled,
                    autoRetryIntervalSeconds = settings.autoRetryIntervalSeconds,
                    autoRetryMaxDurationMinutes = settings.autoRetryMaxDurationMinutes,
                    autoRetryMaxAttempts = settings.autoRetryMaxAttempts,
                    favoriteModels = settings.favoriteModels,
                    chatModelId = settings.chatModelId,
                    fastModelId = settings.fastModelId,
                    fastFallbackModelIds = settings.fastFallbackModelIds,
                    titleModelId = settings.titleModelId,
                    titleFallbackModelIds = settings.titleFallbackModelIds,
                    imageGenerationModelId = settings.imageGenerationModelId,
                    titlePrompt = settings.titlePrompt,
                    translateModeId = settings.translateModeId,
                    translateFallbackModelIds = settings.translateFallbackModelIds,
                    translatePrompt = settings.translatePrompt,
                    translateThinkingBudget = settings.translateThinkingBudget,
                    enableSuggestion = settings.enableSuggestion,
                    suggestionModelId = settings.suggestionModelId,
                    suggestionFallbackModelIds = settings.suggestionFallbackModelIds,
                    suggestionPrompt = settings.suggestionPrompt,
                    ocrModelId = settings.ocrModelId,
                    ocrFallbackModelIds = settings.ocrFallbackModelIds,
                    ocrPrompt = settings.ocrPrompt,
                    compressModelId = settings.compressModelId,
                    compressFallbackModelIds = settings.compressFallbackModelIds,
                    compressPrompt = settings.compressPrompt,
                    autoCompressionThresholdTokens = settings.autoCompressionThresholdTokens,
                    autoCompressionTargetTokens = settings.autoCompressionTargetTokens,
                    providers = settings.providers,
                    searchServices = settings.searchServices,
                    searchCommonOptions = settings.searchCommonOptions,
                    searchServiceSelected = settings.searchServiceSelected,
                    mcpServers = settings.mcpServers,
                )
            }
        }
    }

    fun saveAggregateModel(model: me.rerere.rikkahub.data.datastore.AggregateModel) {
        viewModelScope.launch {
            settingsStore.transformLatest { current ->
                require(model.validationError(current) == null) { model.validationError(current).orEmpty() }
                current.copy(aggregateModels = if (current.aggregateModels.any { it.id == model.id }) {
                    current.aggregateModels.map { if (it.id == model.id) model else it }
                } else current.aggregateModels + model)
            }
        }
    }

    fun deleteAggregateModel(id: Uuid) {
        viewModelScope.launch {
            settingsStore.transformLatest { current ->
                current.copy(aggregateModels = current.aggregateModels.filterNot { it.id == id })
            }
        }
    }

    fun updateImageModel(modelId: Uuid) {
        viewModelScope.launch {
            settingsStore.transformLatest { it.copy(imageGenerationModelId = modelId) }
        }
    }

    fun updateImageCapabilities(modelId: Uuid, edit: Boolean? = null, multipleReferences: Boolean? = null) {
        viewModelScope.launch {
            settingsStore.transformLatest { current ->
                current.copy(providers = current.providers.map { provider ->
                    provider.copyProvider(models = provider.models.map { model ->
                        if (model.id == modelId) model.copy(
                            imageEditSupported = edit ?: model.imageEditSupported,
                            imageMultipleReferencesSupported = multipleReferences ?: model.imageMultipleReferencesSupported,
                        ) else model
                    })
                })
            }
        }
    }

    suspend fun updateContextCompressionSettings(triggerTokens: Int, targetTokens: Int) {
        settingsStore.transformLatest { current ->
            current.copy(
                autoCompressionThresholdTokens = triggerTokens,
                autoCompressionTargetTokens = targetTokens,
            )
        }
    }
}
