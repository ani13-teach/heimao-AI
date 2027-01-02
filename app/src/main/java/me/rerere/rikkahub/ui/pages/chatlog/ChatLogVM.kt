package me.rerere.rikkahub.ui.pages.chatlog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.ChatLogEntry
import me.rerere.rikkahub.data.log.ChatLogCategory
import me.rerere.rikkahub.data.log.ChatLogStore
import me.rerere.rikkahub.data.log.ToolStatistics

class ChatLogVM(
    private val chatLogStore: ChatLogStore,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    val categories: StateFlow<Set<ChatLogCategory>> = settingsStore.settingsFlow
        .map { it.chatLogCategories }
        .distinctUntilChanged()
        // 初值直接取当前设置，免得进页面先闪一下默认值。
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            settingsStore.settingsFlow.value.chatLogCategories,
        )

    private val _entries = MutableStateFlow<List<ChatLogEntry>>(emptyList())
    val entries: StateFlow<List<ChatLogEntry>> = _entries.asStateFlow()

    private val _tools = MutableStateFlow<List<ToolStatistics>>(emptyList())
    val tools = _tools.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _entries.value = chatLogStore.recent()
            _tools.value = chatLogStore.toolStatistics()
        }
    }

    suspend fun exportCacheDiagnostics(versionName: String, versionCode: Int): String =
        chatLogStore.exportCacheDiagnostics(versionName, versionCode)

    fun setCategory(category: ChatLogCategory, enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.transformLatest { settings ->
                settings.copy(
                    chatLogCategories = if (enabled) settings.chatLogCategories + category
                    else settings.chatLogCategories - category,
                )
            }
        }
    }

    fun clear() {
        viewModelScope.launch {
            chatLogStore.clear()
            refresh()
        }
    }
}
