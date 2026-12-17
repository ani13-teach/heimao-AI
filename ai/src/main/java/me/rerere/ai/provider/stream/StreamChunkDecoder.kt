package me.rerere.ai.provider.stream

import java.io.IOException
import kotlinx.coroutines.CancellationException
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.HttpException

/**
 * 一次 Provider 响应流所使用的有状态、传输无关解码器。
 * 每条响应流必须创建独立实例。
 */
interface StreamChunkDecoder {
    /** 将单个原始 SSE 事件转换为通用流事件。解析失败时直接抛出异常。 */
    fun accept(event: SseEvent): DecodeResult

    /** Malformed upstream events are transport failures; preserve HTTP and cancellation semantics. */
    fun decode(event: SseEvent): DecodeResult = try {
        accept(event)
    } catch (error: Exception) {
        throw error.asStreamFailure()
    }

    /** 连接关闭时校验协议已结束，再收尾；提前关闭应抛出 IOException。Finish 必须幂等。 */
    fun onClosed(): List<StreamChunk>
}

internal fun Throwable.asStreamFailure(): Throwable = when (this) {
    is CancellationException, is IOException -> this
    is HttpException -> if (status != null && status in 200..299) IOException(message, this) else this
    is Exception -> IOException("Invalid response stream: $message", this)
    else -> this
}

data class DecodeResult(
    val chunks: List<StreamChunk> = emptyList(),
    /** Provider 协议已经明确结束，传输层可以主动关闭连接。 */
    val completed: Boolean = false,
)
