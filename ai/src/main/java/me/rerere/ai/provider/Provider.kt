package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlin.time.TimeSource
import kotlin.time.TimeMark
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ImageGenSize
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleTextGenerationResult

// 提供商实现
// 采用无状态设计，使用时除了需要传入需要的参数外，还需要传入provider setting作为参数
interface Provider<T : ProviderSetting> {
    suspend fun listModels(providerSetting: T): List<Model>

    suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult

    suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk>

    suspend fun generateEmbedding(
        providerSetting: T,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult {
        error("Embedding generation is not supported")
    }

    suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported")
    }

    suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams,
    ): Flow<ImageGenerationItem> {
        error("Image edit is not supported")
    }
}

/**
 * 重试状态，供调用方提示用户或清除提示。
 *
 * 请求没有进入重试时不会发出任何状态，因此调用方只会清掉自己写过的提示。
 */
sealed interface RetryStatus {
    /** 本次尝试失败，将在 [delayMillis] 毫秒后进行第 [nextAttempt] 次尝试。 */
    data class Waiting(
        val nextAttempt: Int,
        val delayMillis: Long,
        val cause: Throwable,
    ) : RetryStatus

    /** 重试已经恢复，可以清除等待提示。 */
    data object Recovered : RetryStatus

    /** 不再等待（重试用尽或请求被取消），可以清除等待提示。 */
    data object Stopped : RetryStatus
}

/**
 * Generates text using the transport selected on [TextGenerationParams.model].
 *
 * The setting belongs to the model, so two models under the same provider can use
 * different transports. [onUpdateMessages] receives progressive streaming updates
 * and one final update for non-streaming responses.
 *
 * [retryPolicy] is null by default, which attempts one request exactly once — the behavior
 * every caller had before retries existed. With a policy, a retryable failure or an empty
 * response is retried until the policy runs out. By default each attempt starts from
 * [responseMessages]; [resumeOnRetry] retains received text and requests a continuation.
 * [partialResponseMessages] starts a continuation on a newly selected model. [idleTimeoutMillis]
 * limits only time without new payload; completion stops the watchdog before trailing usage.
 */
suspend fun <T : ProviderSetting> Provider<T>.generateTextWithModelTransport(
    providerSetting: T,
    messages: List<UIMessage>,
    params: TextGenerationParams,
    responseMessages: List<UIMessage> = messages,
    retryPolicy: RetryPolicy? = null,
    resumeOnRetry: Boolean = false,
    attemptBudget: GenerationAttemptBudget? = null,
    retryAllowed: () -> Boolean = { true },
    onRetryStatus: (suspend (RetryStatus) -> Unit)? = null,
    idleTimeoutMillis: Long? = null,
    partialResponseMessages: List<UIMessage>? = null,
    onUpdateMessages: suspend (List<UIMessage>) -> Unit = {},
): List<UIMessage> {
    // The explicit model setting is authoritative; a legacy custom body must not
    // force the opposite transport and desynchronize the response parser.
    val transportParams = if (params.customBody.any { it.key.equals("stream", ignoreCase = true) }) {
        params.copy(
            customBody = params.customBody.filterNot { it.key.equals("stream", ignoreCase = true) },
        )
    } else {
        params
    }
    var cacheAttempt = 0
    fun nextAttemptParams(): TextGenerationParams {
        attemptBudget?.beginAttempt()
        return transportParams.copy(cacheAttempt = ++cacheAttempt)
    }
    val initialContinuation = partialResponseMessages?.let { prepareRetryContinuation(responseMessages, it) }
    var retryBase = initialContinuation?.responseMessages ?: responseMessages
    var partialMessages = retryBase
    var requestSuffix = initialContinuation?.requestSuffix.orEmpty()
    fun continuationParams(next: TextGenerationParams) = next.copy(
        logicalPrompt = next.logicalPrompt?.let { prompt ->
            prompt.copy(currentToolLoop = prompt.currentToolLoop + requestSuffix)
        },
    )
    if (params.model.streamOutput == false) {
        val updatedMessages = withRetries(
            policy = retryPolicy,
            budget = attemptBudget,
            retryAllowed = retryAllowed,
            responseMessages = retryBase,
            onRetryStatus = onRetryStatus,
            // 非流式失败不会中途更新界面，没有半截内容需要回退
            onDiscardAttempt = {},
            attempt = {
                retryBase.handleTextGenerationResult(
                    result = withGenerationIdleTimeout(idleTimeoutMillis) { _, _ ->
                        generateText(providerSetting, messages + requestSuffix, continuationParams(nextAttemptParams()))
                    },
                    model = params.model,
                )
            },
        )
        if (initialContinuation != null && !updatedMessages.hasGeneratedContentSince(retryBase)) {
            throw IOException("empty response")
        }
        onUpdateMessages(updatedMessages)
        return updatedMessages
    }

    val result = withRetries(
        policy = retryPolicy,
        budget = attemptBudget,
        retryAllowed = retryAllowed,
        responseMessages = responseMessages,
        attemptBase = { retryBase },
        onRetryStatus = onRetryStatus,
        onDiscardAttempt = {
            val continuation = if (resumeOnRetry) {
                prepareRetryContinuation(responseMessages, partialMessages)
            } else null
            retryBase = continuation?.responseMessages ?: initialContinuation?.responseMessages ?: responseMessages
            requestSuffix = continuation?.requestSuffix ?: initialContinuation?.requestSuffix.orEmpty()
            partialMessages = retryBase
            onUpdateMessages(retryBase)
        },
        attempt = { onContent ->
            val streamChunkHandler = StreamChunkHandler(params.model, continueLastText = requestSuffix.isNotEmpty())
            var attemptMessages = retryBase
            val attemptParams = continuationParams(nextAttemptParams())
            var finished = false
            var contentStarted = false
            try {
                withGenerationIdleTimeout(idleTimeoutMillis) { onProgress, onFinished ->
                    streamText(providerSetting, messages + requestSuffix, attemptParams).collect { chunk ->
                        if (chunk.advancesGeneration()) onProgress()
                        if (chunk is StreamChunk.Finish) {
                            finished = true
                            onFinished()
                        }
                        attemptMessages = streamChunkHandler.handle(attemptMessages, chunk)
                        partialMessages = attemptMessages
                        if (!contentStarted && attemptMessages.hasGeneratedContentSince(retryBase)) {
                            contentStarted = true
                            onContent()
                        }
                        onUpdateMessages(attemptMessages)
                    }
                }
                if (!finished) throw IOException("response stream ended before completion")
            } catch (error: Throwable) {
                if (resumeOnRetry && error !is CancellationException && error !is GenerationIdleTimeoutException) {
                    partialMessages = prepareRetryContinuation(responseMessages, partialMessages)
                        ?.responseMessages ?: responseMessages
                    onUpdateMessages(partialMessages)
                }
                throw error
            }
            attemptMessages
        },
    )
    if (initialContinuation != null && !result.hasGeneratedContentSince(initialContinuation.responseMessages)) {
        throw IOException("empty response")
    }
    return result
}

private suspend fun withRetries(
    policy: RetryPolicy?,
    budget: GenerationAttemptBudget?,
    retryAllowed: () -> Boolean,
    responseMessages: List<UIMessage>,
    attemptBase: () -> List<UIMessage> = { responseMessages },
    onRetryStatus: (suspend (RetryStatus) -> Unit)?,
    onDiscardAttempt: suspend () -> Unit,
    attempt: suspend (onContent: suspend () -> Unit) -> List<UIMessage>,
): List<UIMessage> {
    var firstFailureAt: TimeMark? = null
    var attemptIndex = 1

    // 重试收到新内容就收回等待提示；失败和取消由 finally 收尾。
    var waitingNoticeOutstanding = false
    suspend fun reportRecovery() {
        if (waitingNoticeOutstanding) {
            waitingNoticeOutstanding = false
            onRetryStatus?.invoke(RetryStatus.Recovered)
        }
    }

    try {
        while (true) {
            val base = attemptBase()
            var produced: List<UIMessage>? = null
            var failure: Throwable? = null
            try {
                produced = attempt { reportRecovery() }
            } catch (error: Throwable) {
                if (error is CancellationException || error is GenerationIdleTimeoutException) throw error
                failure = error
            }

            val result = produced
            if (result != null && result.hasGeneratedContentSince(base)) {
                reportRecovery()
                return result
            }

            // 失败的尝试没有异常可用时，用一个空回复异常走同一套重试判断
            val cause = failure ?: IOException("empty response")
            val failureStartedAt = firstFailureAt ?: TimeSource.Monotonic.markNow().also { firstFailureAt = it }
            budget?.recordFailure()
            val delayMillis = policy?.delayBeforeRetry(
                failedAttempt = attemptIndex,
                elapsedMillis = failureStartedAt.elapsedNow().inWholeMilliseconds,
                error = cause,
            )
            if (delayMillis == null || !retryAllowed() || budget?.canAttemptAfter(delayMillis) == false) {
                failure?.let { throw it }
                // 空回复且不再重试：保持加入重试之前的行为，返回拿到的空结果
                println("[generateText] empty response and no retry left")
                return result ?: responseMessages
            }

            onDiscardAttempt()
            waitingNoticeOutstanding = true
            onRetryStatus?.invoke(RetryStatus.Waiting(attemptIndex + 1, delayMillis, cause))
            println("[generateText] retry #${attemptIndex + 1} in ${delayMillis}ms (${cause.message})")
            delay(delayMillis)
            attemptIndex++
        }
    } finally {
        if (waitingNoticeOutstanding) {
            // 这里可能已经在取消状态：通知只是同步写一次界面状态，不挂起，所以仍然发得出去
            onRetryStatus?.invoke(RetryStatus.Stopped)
        }
    }
}

/** 本次尝试是否产生了内容：新增消息里有内容部件，或已有末条消息的内容发生变化。 */
fun List<UIMessage>.hasGeneratedContentSince(base: List<UIMessage>): Boolean {
    if (size > base.size) {
        return drop(base.size).any { message -> message.parts.any { it.isGeneratedContent() } }
    }
    val baseParts = base.lastOrNull()?.parts.orEmpty()
    return lastOrNull()?.parts.orEmpty()
        .any { part -> part.isGeneratedContent() && baseParts.none { it == part } }
}

private fun UIMessagePart.isGeneratedContent(): Boolean = when (this) {
    is UIMessagePart.Text -> text.isNotBlank()
    is UIMessagePart.Reasoning -> reasoning.isNotBlank()
    is UIMessagePart.Image,
    is UIMessagePart.Video,
    is UIMessagePart.Audio,
    is UIMessagePart.Document,
    is UIMessagePart.Tool,
    is UIMessagePart.ServerTool,
    -> true

    // 已废弃的 part 类型不再由解码器产生，不当作内容处理
    else -> false
}

@Serializable
data class TextGenerationResult(
    val id: String,
    val model: String,
    val message: UIMessage,
    val finishReason: String? = null,
    val usage: TokenUsage? = null,
)

@Serializable
data class TextGenerationParams(
    val model: Model,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val tools: List<Tool> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    /** Logical prompt supplied by the request builder; omitted from serialization. */
    @Transient val logicalPrompt: LogicalPrompt? = null,
    @Transient val onPromptCacheSnapshot: ((PromptCacheSnapshot) -> Unit)? = null,
    @Transient val cacheDiagnostics: CacheRequestDiagnostics? = null,
    @Transient val cacheSamplingContext: CacheSamplingContext? = null,
    @Transient val cacheSamplingObserver: CacheSamplingObserver? = null,
    @Transient val cacheAssistantContext: CacheAssistantContext? = null,
    /** Compared in memory only; never copied into request records or HTTP bodies. */
    @Transient val cacheAssistantSettingsSource: String? = null,
    @Transient val cacheAttempt: Int = 1,
    /** Enforced after custom request fields; used for the final answer after tool correction fails. */
    @Transient val allowToolCalls: Boolean = true,
    /** Opaque identity shared by requests in the same conversation. */
    @Transient val openAiSessionId: String? = null,
)

@Serializable
data class ImageGenerationParams(
    val model: Model,
    val prompt: String,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class ImageEditParams(
    val model: Model,
    val prompt: String,
    val images: List<String>,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationParams(
    val model: Model,
    val input: List<String>,
    val dimensions: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationResult(
    val model: String,
    val embeddings: List<List<Float>>,
)

@Serializable
data class CustomHeader(
    val name: String,
    val value: String
)

@Serializable
data class CustomBody(
    val key: String,
    val value: JsonElement
)
