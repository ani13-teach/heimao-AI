package me.rerere.ai.provider

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.StreamChunk

class GenerationIdleTimeoutException(val timeoutMillis: Long) :
    IOException("模型连续 ${timeoutMillis / 1_000} 秒没有新输出")

internal suspend fun <R> withGenerationIdleTimeout(
    timeoutMillis: Long?,
    block: suspend (onProgress: () -> Unit, onFinished: () -> Unit) -> R,
): R {
    if (timeoutMillis == null) return block({}, {})
    require(timeoutMillis > 0)
    return coroutineScope {
        val lastProgress = AtomicLong(System.nanoTime())
        val watchdog = launch {
            while (true) {
                val elapsedMillis = (System.nanoTime() - lastProgress.get()) / 1_000_000
                val remaining = timeoutMillis - elapsedMillis
                if (remaining <= 0) throw GenerationIdleTimeoutException(timeoutMillis)
                delay(remaining)
            }
        }
        try {
            block({ lastProgress.set(System.nanoTime()) }, { watchdog.cancel() })
        } finally {
            watchdog.cancel()
        }
    }
}

internal fun StreamChunk.advancesGeneration(): Boolean = when (this) {
    is StreamChunk.TextDelta -> text.isNotEmpty()
    is StreamChunk.ReasoningDelta -> text.isNotEmpty()
    is StreamChunk.ToolCallStart -> toolName.isNotEmpty()
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotEmpty() || inputDelta.isNotEmpty()
    is StreamChunk.ServerToolStart -> toolName.isNotEmpty() || input != null
    is StreamChunk.ServerToolInputDelta -> inputDelta.isNotEmpty()
    is StreamChunk.ServerToolEnd -> input != null || output != null
    is StreamChunk.ImageDelta -> data.isNotEmpty()
    is StreamChunk.ImageSnapshot -> data.isNotEmpty()
    else -> false
}
