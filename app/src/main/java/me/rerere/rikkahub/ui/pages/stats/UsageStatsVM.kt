package me.rerere.rikkahub.ui.pages.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.usage.TokenUsageStore
import me.rerere.rikkahub.data.usage.UsageDateRange
import me.rerere.rikkahub.data.usage.UsageFilter
import me.rerere.rikkahub.data.usage.UsageGroup
import me.rerere.rikkahub.data.usage.UsageGrouping
import me.rerere.rikkahub.data.usage.UsageOption
import me.rerere.rikkahub.data.usage.UsageRow
import me.rerere.rikkahub.data.usage.UsageTotals
import me.rerere.rikkahub.data.usage.filterUsageGroups
import me.rerere.rikkahub.data.usage.usageRows
import me.rerere.rikkahub.data.usage.usageModelKey
import me.rerere.rikkahub.data.usage.usageProviderOptions
import java.net.URI

data class UsageStatsState(
    val loading: Boolean = true,
    val error: Boolean = false,
    val recordingFailed: Boolean = false,
    val filter: UsageFilter = UsageFilter(),
    val providers: List<UsageOption> = emptyList(),
    val models: List<UsageOption> = emptyList(),
    val totals: UsageTotals = UsageTotals(),
    val rows: List<UsageRow> = emptyList(),
)

private data class UsageQueryResult(
    val range: UsageDateRange,
    val groups: List<UsageGroup> = emptyList(),
    val loading: Boolean = false,
    val error: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class UsageStatsVM(store: TokenUsageStore, settingsStore: SettingsStore) : ViewModel() {
    private val filters = MutableStateFlow(UsageFilter())
    private val refresh = MutableStateFlow(0)
    private val periods = combine(filters.map { it.range }.distinctUntilChanged(), refresh) { range, _ -> range }
        .flatMapLatest { range ->
            flow {
                emit(UsageQueryResult(range, loading = true))
                val (start, end) = range.bounds()
                store.observeGroups(start, end).collect { emit(UsageQueryResult(range, groups = it)) }
            }.catch { emit(UsageQueryResult(range, error = true)) }
        }

    val state = combine(periods, filters, settingsStore.settingsFlow, store.recordingFailed) { result, filter, settings, failed ->
        val names = settings.providers.associateBy { it.id.toString() }
        val groups = result.groups.map { group ->
            val provider = names[group.providerId]
            val model = provider?.models?.find { it.id.toString() == group.modelId && it.modelId == group.apiModelId }
            group.copy(
                providerName = provider?.name ?: group.providerName,
                modelName = model?.displayName?.ifBlank { model.modelId } ?: group.modelName,
            )
        }
        val selected = filterUsageGroups(groups, filter)
        val providers = usageProviderOptions(configuredProviderOptions(settings.providers), groups)
        val configuredModels = settings.providers.filter { filter.providerId == null || it.id.toString() == filter.providerId }
            .flatMap { provider -> provider.models.map {
                UsageOption(usageModelKey(provider.id.toString(), it.id.toString()), "${it.displayName.ifBlank { it.modelId }} · ${provider.name}")
            } }
        val models = (configuredModels + groups.filter { filter.providerId == null || it.providerId == filter.providerId }
            .map { UsageOption(usageModelKey(it.providerId, it.modelId), "${it.modelName} · ${it.providerName}") })
            .distinctBy { it.id }.sortedBy { it.label }
        UsageStatsState(
            loading = result.loading || result.range != filter.range,
            error = result.error && result.range == filter.range,
            recordingFailed = failed, filter = filter,
            providers = providers, models = models,
            totals = selected.fold(UsageTotals()) { total, group -> total + group.totals },
            rows = usageRows(selected, filter.grouping),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UsageStatsState())

    fun selectRange(range: UsageDateRange) { filters.update { it.copy(range = range) } }
    fun selectProvider(id: String?) { filters.update { it.copy(providerId = id, modelKey = null) } }
    fun selectModel(key: String?) { filters.update { it.copy(modelKey = key) } }
    fun selectGrouping(grouping: UsageGrouping) { filters.update { it.copy(grouping = grouping) } }
    fun resetFilters() { filters.update { UsageFilter(grouping = it.grouping) } }
    fun retry() { refresh.update { it + 1 } }
}

internal fun configuredProviderOptions(providers: List<ProviderSetting>): List<UsageOption> {
    val duplicates = providers.groupingBy { it.name }.eachCount()
    return providers.mapIndexed { index, provider ->
        val url = when (provider) {
            is ProviderSetting.OpenAI -> provider.baseUrl
            is ProviderSetting.Google -> provider.baseUrl
            is ProviderSetting.Claude -> provider.baseUrl
        }
        val host = runCatching { URI(url).host }.getOrNull()
        val detail = listOfNotNull(
            host,
            if (duplicates.getValue(provider.name) > 1) "配置 ${index + 1}" else null,
        ).joinToString(" · ").ifBlank { null }
        UsageOption(provider.id.toString(), provider.name, detail)
    }
}
