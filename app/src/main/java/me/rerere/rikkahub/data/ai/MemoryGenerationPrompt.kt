package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ClaudeMemoryCacheBlock
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.tools.boundedLayeredMemoryError
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.MemoryMode

internal fun layeredMemoryFailureOutput(mode: MemoryMode, toolName: String, error: Throwable): String? =
    if (mode == MemoryMode.LAYERED && toolName in mode.toolNames) boundedLayeredMemoryError(error) else null

/** Apply memory mode to request sections without changing stored conversation messages. */
internal fun buildMemoryGenerationPrompt(
    memoryMode: MemoryMode,
    tools: List<Tool>,
    stableSystems: List<UIMessage>,
    conversationMessages: List<UIMessage>,
    additionalContextMessages: List<UIMessage>,
    memorySnapshot: List<AssistantMemory>,
    claudeMemoryCacheBlocks: List<ClaudeMemoryCacheBlock>?,
    memoryDelta: List<UIMessage>,
    claudeMemoryPatches: List<UIMessage>,
    appendOnlyMemory: Boolean = false,
): LogicalPrompt {
    val ordinary = memoryMode == MemoryMode.ORDINARY
    val stableMemory = ordinary && appendOnlyMemory && claudeMemoryCacheBlocks != null
    val patches = claudeMemoryPatches.ifEmpty { memoryDelta }
    val conversation = projectMemoryMessages(conversationMessages, memoryMode)
    val latestUserIndex = conversation.latestRealUserIndex()
    return LogicalPrompt(
        tools = tools.forMemoryMode(memoryMode),
        system = projectMemoryMessages(stableSystems, memoryMode),
        history = if (latestUserIndex >= 0) {
            conversation.take(latestUserIndex)
        } else {
            conversation
        },
        transientContext = projectMemoryMessages(additionalContextMessages, memoryMode),
        memorySnapshot = if (stableMemory) {
            claudeMemoryCacheBlocks.orEmpty().map { block ->
                UIMessage.system(prompt = block.text).copy(isSynthetic = true)
            }
        } else if (ordinary && memorySnapshot.any { it.content.isNotBlank() }) {
            listOf(UIMessage.system(prompt = buildMemoryPrompt(memorySnapshot)).copy(isSynthetic = true))
        } else {
            emptyList()
        },
        memoryDelta = if (stableMemory) patches else emptyList(),
        claudeMemoryCacheBlocks = if (ordinary) claudeMemoryCacheBlocks else null,
        claudeMemoryDelta = if (ordinary && !stableMemory) {
            patches
        } else {
            emptyList()
        },
        latestUser = conversation.getOrNull(latestUserIndex),
        currentToolLoop = if (latestUserIndex >= 0) {
            conversation.drop(latestUserIndex + 1)
        } else {
            emptyList()
        },
    )
}
