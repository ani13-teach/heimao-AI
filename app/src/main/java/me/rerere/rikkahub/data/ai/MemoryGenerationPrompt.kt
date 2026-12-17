package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ClaudeMemoryCacheBlock
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.MemoryMode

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
    memoryTimeline: MemoryTimeline? = null,
): LogicalPrompt {
    val ordinary = memoryMode == MemoryMode.ORDINARY
    val anchoredMemory = memoryTimeline.takeIf { ordinary }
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
        memorySnapshot = if (anchoredMemory != null) {
            listOf(UIMessage.system(anchoredMemory.base.text).copy(
                id = anchoredMemory.base.id, isSynthetic = true,
            ))
        } else if (stableMemory) {
            claudeMemoryCacheBlocks.orEmpty().map { block ->
                UIMessage.system(prompt = block.text).copy(isSynthetic = true)
            }
        } else if (ordinary && memorySnapshot.any { it.content.isNotBlank() }) {
            listOf(UIMessage.system(prompt = buildMemoryPrompt(memorySnapshot)).copy(isSynthetic = true))
        } else {
            emptyList()
        },
        memoryDelta = if (anchoredMemory == null && stableMemory) patches else emptyList(),
        claudeMemoryCacheBlocks = when {
            anchoredMemory != null -> listOf(ClaudeMemoryCacheBlock(anchoredMemory.base.text))
            ordinary -> claudeMemoryCacheBlocks
            else -> null
        },
        claudeMemoryDelta = if (anchoredMemory == null && ordinary && !stableMemory) {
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
