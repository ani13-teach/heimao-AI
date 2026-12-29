package me.rerere.rikkahub.data.ai.codemode

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.tavilyToolError

/** Structured MCP values reach the script directly; failures reject instead of becoming data. */
internal fun codemodeMcpText(result: CallToolResult, toolName: String): List<UIMessagePart>? {
    if (result.isError == true) {
        val message = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
            .ifBlank { result.structuredContent?.toString() ?: "MCP tool returned isError=true" }
        error("MCP tool failed: ${message.take(8192)}")
    }
    tavilyToolError(result, toolName)?.let { error(it.message) }
    val value = if (toolName == "tavily_search") tavilySearchValue(result) else result.structuredContent
    return value?.let { listOf(UIMessagePart.Text(it.toString())) }
}

private fun tavilySearchValue(result: CallToolResult): JsonObject {
    val issues = mutableListOf<String>()
    fun JsonObject.accepted(source: String): Boolean {
        val issue = when {
            (this["error"] ?: JsonNull) != JsonNull -> "error is non-null"
            this["results"] == null -> "results is missing"
            this["results"] !is JsonArray -> "results is not an array"
            else -> return true
        }
        issues += "$source: $issue"
        return false
    }
    result.structuredContent?.takeIf { it.accepted("structuredContent") }?.let { return it }
    val raw = (result.content.singleOrNull() as? TextContent)?.text
    if (raw != null) {
        require(raw.length <= CODEMODE_MAX_RESULT_CHARS) { "tavily_search result exceeds 4 Mi characters" }
        val json = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
        (json as? JsonObject)?.takeIf { it.accepted("JSON text") }?.let { return it }
        parseTavilySearchText(raw)?.let { return it }
        issues += if (json != null && json !is JsonObject) "text JSON is not an object"
            else "text does not match Tavily's Detailed Results format"
    } else {
        issues += "expected one TextContent block, received ${result.content.size} content blocks"
    }
    error("tavily_search returned an unsupported result format; expected a results array or Tavily's Detailed Results text; ${issues.joinToString("; ")}")
}

private const val TAVILY_RESULTS_HEADER = "Detailed Results:"
private val tavilyEntry = Regex("""(?m)^\nTitle: ([^\n]*)\n(?:ID: ([^\n]*)\n)?URL: (https?://\S+)\nContent: """)
private val tavilyFavicon = Regex("""\nFavicon: (https?://\S+)\z""")
private val tavilyImages = Regex("""(?m)^\nImages:\n(?=\[1\] URL: https?://)""")
private val tavilyImage = Regex("""(?m)^\[\d+\] URL: (https?://\S+)""")

// Tavily's published MCP server can send the formatted search response as a single TextContent.
private fun parseTavilySearchText(raw: String): JsonObject? {
    val text = raw.replace("\r\n", "\n").trimEnd('\n')
    val header = when {
        text.startsWith(TAVILY_RESULTS_HEADER) -> 0
        text.startsWith("Answer: ") -> text.indexOf("\n$TAVILY_RESULTS_HEADER").let { if (it < 0) return null else it + 1 }
        else -> return null
    }
    val answer = if (header > 0) text.substring("Answer: ".length, header - 1) else null
    val details = text.substring(header + TAVILY_RESULTS_HEADER.length)
    val imagesHeader = tavilyImages.find(details)
    val rows = details.substring(0, imagesHeader?.range?.first ?: details.length)
    val matches = tavilyEntry.findAll(rows).toList()
    if (!rows.substring(0, matches.firstOrNull()?.range?.first ?: rows.length).isBlank()) return null
    val results = matches.mapIndexed { index, match ->
        val end = matches.getOrNull(index + 1)?.range?.first ?: rows.length
        val body = rows.substring(match.range.last + 1, end).trimEnd('\n')
        val favicon = tavilyFavicon.find(body)
        val content = body.substring(0, favicon?.range?.first ?: body.length).split("\nRaw Content: ", limit = 2)
        buildJsonObject {
            put("title", match.groupValues[1])
            match.groups[2]?.let { put("id", it.value) }
            put("url", match.groupValues[3])
            put("content", content[0])
            content.getOrNull(1)?.let { put("raw_content", it) }
            favicon?.let { put("favicon", it.groupValues[1]) }
        }
    }
    return buildJsonObject {
        answer?.let { put("answer", it) }
        put("results", JsonArray(results))
        imagesHeader?.let { marker ->
            val images = details.substring(marker.range.last + 1)
            val entries = tavilyImage.findAll(images).toList()
            put("images", JsonArray(entries.mapIndexed { index, match ->
                val end = entries.getOrNull(index + 1)?.range?.first ?: images.length
                val description = images.substring(match.range.last + 1, end).trimEnd('\n')
                buildJsonObject {
                    put("url", match.groupValues[1])
                    if (description.startsWith("\n   Description: ")) put("description", description.removePrefix("\n   Description: "))
                }
            }))
        }
    }
}
