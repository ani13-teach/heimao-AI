package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class TavilyToolError(val status: Int?, val reason: String) {
    val message: String
        get() = "Tavily 工具调用失败${status?.let { "（状态码 $it）" }.orEmpty()}：$reason"
}

internal fun tavilyToolError(result: CallToolResult, toolName: String): TavilyToolError? {
    if (toolName !in setOf("tavily_search", "tavily_extract")) return null
    result.structuredContent?.let { structured ->
        structured.tavilyError()?.let { return it }
        if (structured["results"] is JsonArray) return null
    }
    val text = (result.content.singleOrNull() as? TextContent)?.text ?: return null
    if (text.length > 4 * 1024 * 1024) return null
    return (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject)?.tavilyError()
}

internal fun isMcpToolError(result: CallToolResult, toolName: String): Boolean =
    result.isError == true || tavilyToolError(result, toolName) != null

private fun JsonObject.tavilyError(): TavilyToolError? {
    val error = this["error"]
    val reason = when (error) {
        is JsonObject -> error.takeIf { it.isNotEmpty() }?.toString()
        is JsonPrimitive -> error.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
        else -> null
    } ?: return null
    val detail = this["detail"]
    val detailError = if (detail is JsonObject) detail["error"] else detail
    val detailReason = when (detailError) {
        null, JsonNull -> null
        is JsonPrimitive -> detailError.contentOrNull
        else -> detailError.toString()
    }
    val status = sequenceOf(this["status_code"], this["status"])
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }.firstOrNull()
    return TavilyToolError(status, listOfNotNull(reason, detailReason?.takeIf { it.isNotBlank() }).distinct().joinToString("；"))
}
