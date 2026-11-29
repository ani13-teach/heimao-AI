package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.MEMORY_TOOL_NAMES
import me.rerere.rikkahub.data.model.ContextBlock
import me.rerere.rikkahub.data.model.MemoryMode

internal fun MemoryMode.allowsMemoryTool(name: String): Boolean =
    name !in MEMORY_TOOL_NAMES || name in toolNames

internal fun List<Tool>.forMemoryMode(mode: MemoryMode): List<Tool> =
    if (all { mode.allowsMemoryTool(it.name) }) this else filter { mode.allowsMemoryTool(it.name) }

private val ordinaryInputKeys = setOf("action", "id", "content")
private val ordinaryOutputKeys = setOf("id", "content", "success")

private fun ordinaryMemoryJson(value: JsonElement?, input: Boolean): JsonObject {
    val source = value as? JsonObject
    val keys = if (input) ordinaryInputKeys else ordinaryOutputKeys
    val projected = source?.filter { (key, value) -> key in keys && value is JsonPrimitive }.orEmpty()
    return if (projected.isNotEmpty() || input) JsonObject(projected) else buildJsonObject {
        put("success", false)
        put("error", "Memory operation failed or its historical result is unavailable")
    }
}

private fun parseMemoryJson(text: String): JsonElement? =
    runCatching { Json.parseToJsonElement(text) }.getOrNull()

/** Request copies only; stored messages and tool results remain intact. */
@Suppress("DEPRECATION")
internal fun projectMemoryMessages(messages: List<UIMessage>, mode: MemoryMode): List<UIMessage> {
    fun project(part: UIMessagePart): UIMessagePart? = when (part) {
        is UIMessagePart.Tool -> when {
            part.toolName in MEMORY_TOOL_NAMES && !mode.allowsMemoryTool(part.toolName) -> null
            part.toolName == "memory_tool" && mode == MemoryMode.ORDINARY -> part.copy(
                input = ordinaryMemoryJson(parseMemoryJson(part.input), input = true).toString(),
                output = part.output.map { output ->
                    UIMessagePart.Text(ordinaryMemoryJson(
                        (output as? UIMessagePart.Text)?.text?.let(::parseMemoryJson), input = false,
                    ).toString())
                },
                metadata = null,
            )
            else -> {
                val output = part.output.mapNotNull(::project)
                if (output == part.output) part else part.copy(output = output)
            }
        }
        is UIMessagePart.ToolCall -> when {
            part.toolName in MEMORY_TOOL_NAMES && !mode.allowsMemoryTool(part.toolName) -> null
            part.toolName == "memory_tool" && mode == MemoryMode.ORDINARY -> part.copy(
                arguments = ordinaryMemoryJson(parseMemoryJson(part.arguments), input = true).toString(),
                metadata = null,
            )
            else -> part
        }
        is UIMessagePart.ToolResult -> when {
            part.toolName in MEMORY_TOOL_NAMES && !mode.allowsMemoryTool(part.toolName) -> null
            part.toolName == "memory_tool" && mode == MemoryMode.ORDINARY -> part.copy(
                arguments = ordinaryMemoryJson(part.arguments, input = true),
                content = ordinaryMemoryJson(part.content, input = false),
                metadata = null,
            )
            else -> part
        }
        is UIMessagePart.ServerTool -> when {
            part.toolName in MEMORY_TOOL_NAMES && !mode.allowsMemoryTool(part.toolName) -> null
            part.toolName == "memory_tool" && mode == MemoryMode.ORDINARY -> part.copy(
                input = ordinaryMemoryJson(part.input, input = true),
                output = part.output?.let { ordinaryMemoryJson(it, input = false) },
                metadata = null,
            )
            else -> part
        }
        else -> part
    }
    return messages.map { message ->
        val parts = message.parts.mapNotNull(::project)
        if (parts == message.parts) message else message.copy(parts = parts)
    }
}

/** v3 summaries omit memory tool inputs/results in every mode. Older summaries need source checks. */
internal fun memorySafeContextBlocks(
    messages: List<UIMessage>,
    blocks: List<ContextBlock>,
    mode: MemoryMode,
): List<ContextBlock> {
    val originals = messages.associateBy { it.id }
    return blocks.filter { block ->
        block.formatVersion >= 3 || block.sources.all { source ->
            val message = originals[source.messageId] ?: return@all false
            projectMemoryMessages(listOf(message), mode).single() == message
        }
    }
}
