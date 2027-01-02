package me.rerere.rikkahub.data.log

import kotlinx.serialization.Serializable

@Serializable
data class McpResultDiagnostic(
    val isError: Boolean?,
    val failureReason: String,
    val contentBlockCount: Int,
    val contentTypes: Map<String, Int>,
    val content: List<McpContentDiagnostic>,
    val structuredContent: McpPayloadDiagnostic?,
    val omittedContentBlocks: Int = 0,
)

@Serializable
data class McpContentDiagnostic(
    val index: Int,
    val type: String,
    val text: McpPayloadDiagnostic? = null,
)

@Serializable
data class McpPayloadDiagnostic(
    val preview: String,
    val originalChars: Int,
    val truncated: Boolean,
)

internal class ToolResultFailure(
    cause: Exception,
    val input: ToolCallInput,
    val result: McpResultDiagnostic,
) : IllegalStateException(cause.message, cause)

internal fun toolFailureEntry(
    categories: Set<ChatLogCategory>,
    toolName: String,
    error: Throwable,
    input: ToolCallInput?,
    timestamp: Long = System.currentTimeMillis(),
): ChatLogEntry.ToolFailure? {
    if (ChatLogCategory.ERROR !in categories) return null
    val failure = error as? ToolResultFailure
    val source = failure?.cause ?: error
    val actualInput = failure?.input?.copy(mcpTiming = input?.mcpTiming ?: failure.input.mcpTiming) ?: input
    return ChatLogEntry.ToolFailure(
        timestamp = timestamp,
        toolName = sanitizeLogText(toolName),
        errorType = source.javaClass.name,
        errorMessage = sanitizeToolFailureMessage(source.message ?: "", actualInput),
        upstreamCode = extractUpstreamCode(source),
        input = actualInput?.sanitized(),
        mcpResult = failure?.result,
    )
}
