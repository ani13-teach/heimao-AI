package me.rerere.rikkahub.data.ai.codemode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import me.rerere.rikkahub.data.ai.ToolCheckpointException
import me.rerere.rikkahub.data.log.ChatLogStore
import me.rerere.rikkahub.data.log.ToolCallInput
import me.rerere.rikkahub.data.log.ToolCallInputContext

internal suspend fun ChatLogStore.observeNestedTool(input: ToolCallInput, execute: suspend () -> JsonElement): JsonElement {
    val context = ToolCallInputContext(input, managed = true)
    val name = requireNotNull(input.modelToolName)
    val result = try {
        withContext(context + CodemodeNestedCall()) { execute() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (error !is ToolCheckpointException) finishTool(name, context, error)
        throw error
    }
    finishTool(name, context)
    return result
}
