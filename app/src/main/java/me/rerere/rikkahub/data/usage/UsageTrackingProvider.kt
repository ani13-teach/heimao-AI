package me.rerere.rikkahub.data.usage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage

class TokenUsageStore(private val dao: TokenUsageDao) {
    private val _recordingFailed = MutableStateFlow(false)
    val recordingFailed = _recordingFailed.asStateFlow()

    suspend fun record(record: TokenUsageRecord) {
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                dao.insert(record)
            } catch (error: Exception) {
                _recordingFailed.value = true
                android.util.Log.e("TokenUsageStore", "Token usage write failed", error)
            }
        }
    }

    fun observeGroups(startInclusive: Long, endExclusive: Long) = dao.observeGroups(startInclusive, endExclusive)
}

class UsageTrackingProvider(
    private val delegate: Provider<ProviderSetting>,
    private val record: suspend (TokenUsageRecord) -> Unit,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val cacheStore: CacheUsageStore? = null,
) : Provider<ProviderSetting> by delegate {
    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val startedAt = wallClock()
        val cacheCall = cacheStore?.prepare(providerSetting, params)
        var usage: TokenUsage? = null
        try {
            return delegate.generateText(providerSetting, messages, cacheCall?.params ?: params).also {
                usage = it.usage ?: it.message.usage
            }
        } finally {
            record(tokenUsageRecord(providerSetting, params.model, startedAt, usage, null))
            cacheCall?.save?.invoke()
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val startedAt = wallClock()
        val cacheCall = cacheStore?.prepare(providerSetting, params)
        val startedNanos = monotonicNanos()
        var usage: TokenUsage? = null
        var firstTokenMs: Long? = null
        try {
            delegate.streamText(providerSetting, messages, cacheCall?.params ?: params).collect { chunk ->
                if (chunk is StreamChunk.Usage) {
                    val merged = usage.merge(chunk.usage)
                    usage = merged.copy(totalTokens = chunk.usage.totalTokens.takeIf { it > 0 } ?: merged.totalTokens)
                }
                if (firstTokenMs == null && chunk.hasResponseContent()) {
                    firstTokenMs = ((monotonicNanos() - startedNanos) / 1_000_000).coerceAtLeast(0)
                }
                emit(chunk)
            }
        } finally {
            record(tokenUsageRecord(providerSetting, params.model, startedAt, usage, firstTokenMs))
            cacheCall?.save?.invoke()
        }
    }
}

private fun StreamChunk.hasResponseContent(): Boolean = when (this) {
    is StreamChunk.TextDelta -> text.isNotEmpty()
    is StreamChunk.ReasoningDelta -> text.isNotEmpty()
    is StreamChunk.ToolCallStart -> toolName.isNotEmpty()
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotEmpty() || inputDelta.isNotEmpty()
    is StreamChunk.ServerToolStart -> true
    is StreamChunk.ImageDelta -> data.isNotEmpty()
    is StreamChunk.ImageSnapshot -> data.isNotEmpty()
    else -> false
}
