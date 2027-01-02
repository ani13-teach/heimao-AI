package me.rerere.rikkahub.ui.pages.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.validationError
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.deleteProvider
import me.rerere.rikkahub.data.datastore.setProviderArchived
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.migrateLegacyApiKey
import me.rerere.rikkahub.data.ai.mcp.serverUrl
import me.rerere.rikkahub.data.datastore.normalizedSettingsItemOrder
import me.rerere.rikkahub.utils.reorderedByKeys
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

    suspend fun saveSettingsItemOrder(order: List<String>) {
        val normalized = order.normalizedSettingsItemOrder()
        settingsStore.transformLatest { current ->
            current.copy(settingsItemOrder = normalized)
        }
        settings.first { !it.init && it.settingsItemOrder == normalized }
    }

    suspend fun reorderProviders(order: List<Uuid>) {
        settingsStore.transformLatest { current ->
            current.copy(providers = current.providers.reorderedByKeys(order) { it.id })
        }
    }

    suspend fun reorderProviderModels(providerId: Uuid, order: List<Uuid>) {
        settingsStore.transformLatest { current ->
            current.copy(providers = current.providers.map { provider ->
                if (provider.id == providerId) {
                    provider.copyProvider(models = provider.models.reorderedByKeys(order) { it.id })
                } else {
                    provider
                }
            })
        }
    }

    suspend fun reorderSearchServices(order: List<Uuid>) {
        settingsStore.transformLatest { current ->
            current.copy(searchServices = current.searchServices.reorderedByKeys(order) { it.id })
        }
    }

    fun saveMcpServer(config: me.rerere.rikkahub.data.ai.mcp.McpServerConfig) {
        viewModelScope.launch {
            val migrated = config.migrateLegacyApiKey()
            settingsStore.transformLatest { current ->
                val stored = current.mcpServers.find { it.id == migrated.id }?.migrateLegacyApiKey()
                val sameService = stored != null && stored.serverUrl == migrated.serverUrl && stored::class == migrated::class
                val editedTools = migrated.commonOptions.tools.associateBy { it.name }
                val tools = if (sameService) stored!!.commonOptions.tools.map { tool ->
                    editedTools[tool.name]?.let { tool.copy(enable = it.enable, needsApproval = it.needsApproval, retryOnKeyFailure = it.retryOnKeyFailure) } ?: tool
                } else if (stored == null) migrated.commonOptions.tools else emptyList()
                val saved = migrated.clone(commonOptions = migrated.commonOptions.copy(tools = tools))
                current.copy(mcpServers = if (stored == null) current.mcpServers + saved else current.mcpServers.map {
                    if (it.id == saved.id) saved else it
                })
            }
        }
    }

    fun deleteMcpServer(id: Uuid) {
        viewModelScope.launch {
            settingsStore.transformLatest { current -> current.copy(mcpServers = current.mcpServers.filterNot { it.id == id }) }
        }
    }

    fun importMcpServers(configs: List<me.rerere.rikkahub.data.ai.mcp.McpServerConfig>) {
        viewModelScope.launch {
            settingsStore.transformLatest { current ->
                val names = current.mcpServers.mapTo(mutableSetOf()) { it.commonOptions.name }
                current.copy(mcpServers = current.mcpServers + configs.filter { names.add(it.commonOptions.name) }.map { it.migrateLegacyApiKey() })
            }
        }
    }

    fun setProviderArchived(id: Uuid, archived: Boolean) {
        viewModelScope.launch {
            settingsStore.transformLatest { it.setProviderArchived(id, archived) }
        }
    }

    fun deleteProvider(id: Uuid, onDeleted: () -> Unit = {}) {
        viewModelScope.launch {
            settingsStore.transformLatest { it.deleteProvider(id) }
            onDeleted()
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

    fun updateAggregateModelTimeout(seconds: Int) {
        require(seconds > 0)
        viewModelScope.launch {
            settingsStore.transformLatest { current -> current.copy(aggregateModelTimeoutSeconds = seconds) }
        }
    }

    fun updateMcpRequestTimeout(seconds: Int) {
        require(seconds > 0)
        viewModelScope.launch {
            settingsStore.transformLatest { current -> current.copy(mcpRequestTimeoutSeconds = seconds) }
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
