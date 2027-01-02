package me.rerere.rikkahub.data.usage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.CacheSamplingTracker
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams

class CacheUsageStore(private val dao: CacheSampleDao) {
    private val tracker = CacheSamplingTracker()
    private val _recordingFailed = MutableStateFlow(false)
    val recordingFailed = _recordingFailed.asStateFlow()

    internal fun prepare(provider: ProviderSetting, params: TextGenerationParams): CacheUsageCall? {
        val context = params.cacheSamplingContext ?: return null
        val pending = mutableListOf<CacheSampleRecord>()
        val scope = provider.id.toString() + ":" + params.model.id
        val observer = tracker.observer(scope, context, params.cacheAttempt) { sample ->
            synchronized(pending) { pending += sample.toRecord(provider, params.model) }
        }
        return CacheUsageCall(params.copy(cacheSamplingObserver = observer)) {
            val records = synchronized(pending) { pending.toList().also { pending.clear() } }
            if (records.isNotEmpty()) record(records)
        }
    }

    private suspend fun record(records: List<CacheSampleRecord>) = withContext(NonCancellable + Dispatchers.IO) {
        try {
            dao.insert(records)
        } catch (error: Exception) {
            _recordingFailed.value = true
            android.util.Log.e("CacheUsageStore", "Cache sample write failed", error)
        }
    }

    fun observeReuseGroups(start: Long, end: Long) = dao.observeReuseGroups(start, end)

    fun observeSummary(filter: UsageFilter): kotlinx.coroutines.flow.Flow<CacheRateMetrics> {
        val (start, end) = filter.range.bounds()
        return dao.observeChanges(start, end, filter.providerId, filter.modelKey).map {
            withContext(Dispatchers.IO) {
                dao.loadSummary(start, end, filter.providerId, filter.modelKey)
            }
        }
    }
}

internal class CacheUsageCall(val params: TextGenerationParams, val save: suspend () -> Unit)
