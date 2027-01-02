package me.rerere.rikkahub.ui.pages.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.app.Application
import android.util.Log
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.fts.MAX_MESSAGE_SEARCH_QUERY_LENGTH
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import kotlin.uuid.Uuid

private const val SORT_ORDER_PREF_KEY = "search_page_sort_order"

enum class MessageSearchScope {
    CURRENT_ASSISTANT,
    ALL_ASSISTANTS,
}

enum class MessageSearchError {
    QUERY_TOO_LONG,
    SEARCH_FAILED,
    REBUILD_FAILED,
}

private data class SearchRequest(
    val query: String,
    val sort: MessageSearchSort,
    val scope: MessageSearchScope,
    val assistantId: Uuid?,
    val debounce: Boolean,
    val revision: Long,
)

class SearchVM(
    private val context: Application,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    private val searchRequests = Channel<SearchRequest>(Channel.CONFLATED)
    private var currentAssistantId: Uuid? = null
    private var searchRevision = 0L

    var searchScope by mutableStateOf(MessageSearchScope.CURRENT_ASSISTANT)
        private set

    var searchQuery by mutableStateOf("")
        private set
    var sortOrder by mutableStateOf(
        runCatching {
            MessageSearchSort.valueOf(
                context.readStringPreference(SORT_ORDER_PREF_KEY, MessageSearchSort.RELEVANCE.name)!!
            )
        }.getOrDefault(MessageSearchSort.RELEVANCE)
    )
        private set
    var results by mutableStateOf<List<MessageSearchResult>>(emptyList())
        private set
    var error by mutableStateOf<MessageSearchError?>(null)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isRebuilding by mutableStateOf(false)
        private set
    var rebuildProgress by mutableStateOf(0 to 0)
        private set

    init {
        viewModelScope.launch {
            searchRequests.receiveAsFlow().collectLatest { request ->
                if (request.debounce) delay(300L)
                performSearch(request)
            }
        }
        viewModelScope.launch {
            settingsStore.settingsFlow
                .filter { !it.init }
                .map { it.getCurrentAssistant().id }
                .distinctUntilChanged()
                .collect { assistantId ->
                    currentAssistantId = assistantId
                    if (searchScope == MessageSearchScope.CURRENT_ASSISTANT) {
                        requestSearch()
                    }
                }
        }
    }

    fun onQueryChange(query: String) {
        searchQuery = query
        requestSearch(debounce = true)
    }

    fun onSortChange(sort: MessageSearchSort) {
        if (sortOrder == sort) return
        sortOrder = sort
        context.writeStringPreference(SORT_ORDER_PREF_KEY, sort.name)
        requestSearch()
    }

    fun onScopeChange(scope: MessageSearchScope) {
        if (searchScope == scope) return
        searchScope = scope
        requestSearch()
    }

    fun search() {
        requestSearch()
    }

    private fun requestSearch(debounce: Boolean = false) {
        val request = SearchRequest(
            query = searchQuery,
            sort = sortOrder,
            scope = searchScope,
            assistantId = if (searchScope == MessageSearchScope.CURRENT_ASSISTANT) currentAssistantId else null,
            debounce = debounce,
            revision = ++searchRevision,
        )
        results = emptyList()
        error = if (request.query.trim().length > MAX_MESSAGE_SEARCH_QUERY_LENGTH) {
            MessageSearchError.QUERY_TOO_LONG
        } else null
        isLoading = !isRebuilding && error == null && request.query.isNotBlank() &&
            (request.scope == MessageSearchScope.ALL_ASSISTANTS || request.assistantId != null)
        searchRequests.trySend(request)
    }

    fun rebuildIndex() {
        if (isRebuilding) return
        isRebuilding = true
        rebuildProgress = 0 to 0
        requestSearch()
        viewModelScope.launch {
            try {
                conversationRepo.rebuildAllIndexes { current, total ->
                    rebuildProgress = current to total
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e("SearchVM", "Search index rebuild failed", failure)
                error = MessageSearchError.REBUILD_FAILED
                return@launch
            } finally {
                isRebuilding = false
            }
            requestSearch()
        }
    }

    private suspend fun performSearch(request: SearchRequest) {
        if (isRebuilding || request.query.isBlank() ||
            request.query.trim().length > MAX_MESSAGE_SEARCH_QUERY_LENGTH ||
            (request.scope == MessageSearchScope.CURRENT_ASSISTANT && request.assistantId == null)
        ) return
        try {
            val matches = conversationRepo.searchMessages(
                keyword = request.query,
                sort = request.sort,
                assistantId = request.assistantId,
            )
            if (request.revision == searchRevision) results = matches
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.e("SearchVM", "Message search failed", failure)
            if (request.revision == searchRevision) error = MessageSearchError.SEARCH_FAILED
        } finally {
            if (request.revision == searchRevision) isLoading = false
        }
    }
}
