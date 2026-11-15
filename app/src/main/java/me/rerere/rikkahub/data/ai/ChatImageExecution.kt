package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ChatImageRequest
import me.rerere.rikkahub.data.ai.tools.ChatImageResult
import me.rerere.rikkahub.data.ai.tools.ChatImageSource
import me.rerere.rikkahub.data.ai.tools.ChatImageTask
import me.rerere.rikkahub.data.ai.tools.withChatImageTask
import me.rerere.rikkahub.data.datastore.Settings
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ChatImageCall(
    val id: String,
    val checkpoint: suspend (ChatImageTask) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ChatImageCall>
}

private data class ImageCheckpoint(val task: ChatImageTask, val ack: CompletableDeferred<Unit> = CompletableDeferred())

/** Persist on the flow's own coroutine, acknowledging each event before the image request advances. */
internal suspend fun invokeWithChatImageCheckpoints(
    callId: String,
    execute: suspend () -> List<UIMessagePart>,
    checkpoint: suspend (ChatImageTask) -> Unit,
): List<UIMessagePart> = coroutineScope {
    val events = Channel<ImageCheckpoint>(1)
    val invocation = async {
        withContext(ChatImageCall(callId) { task ->
            val event = ImageCheckpoint(task)
            events.send(event)
            event.ack.await()
        }) { execute() }
    }
    try {
        var result: List<UIMessagePart>? = null
        while (result == null) {
            select<Unit> {
                events.onReceive { event ->
                    try {
                        checkpoint(event.task)
                        event.ack.complete(Unit)
                    } catch (error: Throwable) {
                        val failure = if (error is kotlinx.coroutines.CancellationException || error is ToolCheckpointException)
                            error else ToolCheckpointException(error)
                        event.ack.completeExceptionally(failure)
                        throw failure
                    }
                }
                invocation.onAwait { result = it }
            }
        }
        checkNotNull(result)
    } finally {
        events.cancel()
        invocation.cancel()
    }
}

internal suspend fun executeChatImageRequest(
    service: ChatImageBackend,
    settings: Settings,
    request: ChatImageRequest,
    sources: List<ChatImageSource>,
): List<UIMessagePart> {
    val call = checkNotNull(currentCoroutineContext()[ChatImageCall]) { "Missing image tool execution scope" }
    var task = ChatImageTask(call.id, request)
    call.checkpoint(task)
    val paths = request.referenceIds.map { id ->
        val source = sources.firstOrNull { it.id == id } ?: error("参考图片已不在当前聊天中")
        service.referencePath(source.url)
    }
    service.images(settings, request, paths).collect { item ->
        if (!item.partial) {
            val id = "generated_${call.id}_${UUID.randomUUID()}"
            val url = service.saveChatImage(item)
            task = task.copy(images = task.images + ChatImageResult(id, url))
            call.checkpoint(task)
        }
    }
    check(task.images.isNotEmpty()) { "生图服务没有返回图片，请重试或检查所选模型" }
    check(task.images.size >= request.count) { "生图服务只返回了 ${task.images.size}/${request.count} 张图片，已保留收到的图片" }
    task = task.copy(status = "completed", finishedAt = System.currentTimeMillis())
    call.checkpoint(task)
    return UIMessagePart.Tool(call.id, "", "").withChatImageTask(task).output
}
