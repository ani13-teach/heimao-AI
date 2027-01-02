package me.rerere.ai.provider

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import okhttp3.Request
import okhttp3.Response

internal fun TextGenerationParams.beginCacheRequest(
    request: Request,
    body: JsonObject,
    provider: ProviderSetting,
    api: PromptCacheApi,
    streaming: Boolean,
): CacheRequestCapture? {
    val diagnostics = cacheDiagnostics?.begin(request, body, provider, api, this, streaming)
    val sampling = runCatching { cacheSamplingObserver?.begin(request, body, api) }.getOrNull()
    return if (diagnostics == null && sampling == null) null else CacheRequestCapture(diagnostics, sampling)
}

internal class CacheRequestCapture(
    private val diagnostics: CacheRequestCall?,
    private val sampling: CacheSamplingCall?,
) {
    fun response(response: Response) { diagnostics?.response(response) }
    fun wireEvent(data: String, event: String? = null, id: String? = null) { diagnostics?.wireEvent(data, event, id) }
    fun message(message: UIMessage) { diagnostics?.message(message) }
    fun usage(value: TokenUsage?) {
        diagnostics?.usage(value)
        runCatching { sampling?.usage(value) }
    }
    fun chunks(chunks: Iterable<StreamChunk>) {
        diagnostics?.chunks(chunks)
        chunks.filterIsInstance<StreamChunk.Usage>().forEach { runCatching { sampling?.usage(it.usage) } }
    }
    fun finish(outcome: CacheRequestOutcome, error: Throwable? = null) {
        diagnostics?.finish(outcome, error)
        runCatching { sampling?.finish(outcome) }
    }
}

internal suspend fun <T> CacheRequestCapture?.observe(block: suspend () -> T): T = try {
    block().also { this?.finish(CacheRequestOutcome.SUCCESS) }
} catch (error: Throwable) {
    this?.finish(if (error is CancellationException) CacheRequestOutcome.CANCELLED else CacheRequestOutcome.FAILED, error)
    throw error
}
