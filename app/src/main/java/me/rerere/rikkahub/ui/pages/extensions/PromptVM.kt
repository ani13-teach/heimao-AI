package me.rerere.rikkahub.ui.pages.extensions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.reorderedByKeys
import kotlin.uuid.Uuid

class PromptVM(
    private val settingsStore: SettingsStore
) : ViewModel() {
    val settings = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, Settings.dummy())

    suspend fun reorderModeInjections(order: List<Uuid>) {
        settingsStore.transformLatest { current ->
            current.copy(modeInjections = current.modeInjections.reorderedByKeys(order) { it.id })
        }
    }

    fun updateSettings(settings: Settings) {
        viewModelScope.launch {
            settingsStore.transformLatest { current ->
                current.copy(modeInjections = settings.modeInjections)
            }
        }
    }
}
