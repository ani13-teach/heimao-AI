package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.CodemodeStatus
import me.rerere.ai.ui.CodemodeExecution
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.codemodeExecution
import me.rerere.ai.ui.interruptCodemode
import me.rerere.ai.ui.withCodemodeExecution
import me.rerere.rikkahub.data.ai.tools.WorkspaceAptToolCall
import me.rerere.rikkahub.data.log.ToolCallInputContext
import me.rerere.rikkahub.data.log.ToolFailureStage
import me.rerere.rikkahub.data.ai.tools.normalizeWorkspaceToolArguments

internal suspend fun invokeToolRaw(
    tool: Tool,
    arguments: JsonElement,
    callId: String,
): List<UIMessagePart> = withContext(WorkspaceAptToolCall(callId)) {
    val normalized = normalizeWorkspaceToolArguments(tool.name, arguments)
    currentCoroutineContext()[ToolCallInputContext]?.let { context ->
        if (context.input.stage == ToolFailureStage.VALIDATION) {
            context.input = context.input.copy(executedInput = normalized.toString(), stage = ToolFailureStage.EXECUTION)
        }
    }
    tool.execute(normalized)
}

/** Persistence and publication failures abort generation, rather than become tool output. */
internal class ToolCheckpointException(cause: Throwable) :
    IllegalStateException("Failed to update tool checkpoint", cause)

internal suspend fun withToolCheckpoint(update: suspend () -> Unit) {
    try {
        update()
    } catch (error: Throwable) {
        if (error is CancellationException || error is ToolCheckpointException) throw error
        throw ToolCheckpointException(error)
    }
}

internal const val MAX_PARALLEL_TOOL_CALLS = 4

/** Mutating calls are barriers; only adjacent calls explicitly marked safe can overlap. */
internal suspend fun executeToolCalls(
    calls: List<UIMessagePart.Tool>,
    canRunInParallel: (UIMessagePart.Tool) -> Boolean,
    execute: suspend (UIMessagePart.Tool) -> UIMessagePart.Tool,
    onCompleted: suspend (UIMessagePart.Tool) -> Unit,
    onCancelled: suspend (List<UIMessagePart.Tool>) -> Unit = {},
) {
    var index = 0
    while (index < calls.size) {
        currentCoroutineContext().ensureActive()
        val start = index++
        if (!canRunInParallel(calls[start])) {
            val result = execute(calls[start])
            try {
                onCompleted(result)
            } catch (error: CancellationException) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(2_000) { onCancelled(listOf(result)) }
                }
                throw error
            }
            continue
        }
        while (index < calls.size && index - start < MAX_PARALLEL_TOOL_CALLS &&
            canRunInParallel(calls[index])) index++
        val batch = calls.subList(start, index)
        coroutineScope {
            val results = Channel<Result<UIMessagePart.Tool>>(batch.size)
            val workers = batch.map { call ->
                launch(Dispatchers.IO) {
                    val result = runCatching { execute(call) }
                    // Keep finished results available even if cancellation arrives before collection.
                    check(results.trySend(result).isSuccess)
                }
            }
            var pending: UIMessagePart.Tool? = null
            try {
                repeat(batch.size) {
                    val result = results.receive().getOrThrow()
                    pending = result
                    onCompleted(result)
                    pending = null
                }
            } catch (error: CancellationException) {
                withContext(NonCancellable) {
                    workers.forEach { it.cancel() }
                    workers.forEach { it.join() }
                    val completed = buildList {
                        pending?.let { add(it) }
                        while (true) {
                            val result = results.tryReceive().getOrNull() ?: break
                            result.getOrNull()?.let { add(it) }
                        }
                    }
                    if (completed.isNotEmpty()) {
                        withTimeoutOrNull(2_000) { onCancelled(completed) }
                    }
                }
                throw error
            } finally {
                workers.forEach { it.cancel() }
            }
        }
    }
}

internal fun List<UIMessage>.interruptRunningCodemode(): List<UIMessage> = map { message ->
    message.copy(parts = message.parts.map { part ->
        if (part is UIMessagePart.Tool) part.interruptCodemode() else part
    })
}

internal fun UIMessagePart.Tool.cancelRunningCodemode(): UIMessagePart.Tool {
    val execution = codemodeExecution ?: return this
    if (execution.status != CodemodeStatus.RUNNING) return this
    val now = System.currentTimeMillis()
    return withCodemodeExecution(execution.copy(
        status = CodemodeStatus.CANCELLED,
        finishedAt = now,
        error = "Generation cancelled by user",
        operations = execution.operations.map { operation ->
            if (operation.status == CodemodeStatus.RUNNING) operation.copy(
                status = CodemodeStatus.CANCELLED,
                finishedAt = now,
                error = "Operation cancelled; completed writes are retained",
            ) else operation
        },
    )).copy(output = listOf(UIMessagePart.Text(
        "Codemode cancelled. Completed operations are retained; inspect the workspace before retrying."
    )))
}
