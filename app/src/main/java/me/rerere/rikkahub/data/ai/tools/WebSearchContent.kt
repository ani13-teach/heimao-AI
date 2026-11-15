package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal fun isWebContentTool(name: String): Boolean = name == "search_web" || name == "scrape_web" ||
    (name.startsWith("mcp__") && (name.endsWith("__tavily_search") || name.endsWith("__tavily_extract")))

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun webContent(root: JsonObject): JsonArray? {
    if (root["error"] != null || root["isError"] == JsonPrimitive(true)) return null
    val items = (root["items"] ?: root["results"] ?: root["urls"]) as? JsonArray
    if (items != null) {
        val content = items.map { element ->
            val item = element as? JsonObject ?: return null
            val url = item.string("url")?.takeIf { it.isNotBlank() } ?: return null
            val fields = listOf("raw_content", "rawContent", "text", "content")
            if (fields.none { item.string(it) != null }) return null
            val body = fields.firstNotNullOfOrNull { key -> item.string(key)?.takeIf { it.isNotBlank() } } ?: ""
            buildJsonObject {
                put("title", item.string("title") ?: (item["metadata"] as? JsonObject)?.string("title") ?: "")
                put("url", url)
                put("content", body)
            }
        }
        val failures = root["failed_results"] as? JsonArray ?: JsonArray(emptyList())
        val errors = failures.map { element ->
            val failure = element as? JsonObject ?: return null
            val error = failure.string("error") ?: return null
            buildJsonObject {
                failure.string("url")?.let { put("url", it) }
                put("error", error)
            }
        }
        return JsonArray(content + errors)
    }
    (root["structuredContent"] as? JsonObject)?.let { return webContent(it) }
    val parts = root["content"] as? JsonArray ?: return null
    return JsonArray(parts.flatMap { element ->
        val part = element as? JsonObject ?: return null
        if (part.string("type") != "text") return null
        val value = part.string("text") ?: return null
        val nested = runCatching { Json.parseToJsonElement(value) as? JsonObject }.getOrNull() ?: return null
        webContent(nested) ?: return null
    })
}

/** Simplify only the request copy; stored tool outputs retain their original fields. */
internal fun projectWebSearchContent(messages: List<UIMessage>): List<UIMessage> = messages.map { message ->
    val parts = message.parts.map { part ->
        if (part !is UIMessagePart.Tool || !part.isExecuted || !isWebContentTool(part.toolName)) part
        else part.copy(output = part.output.map { output ->
            if (output !is UIMessagePart.Text) output else {
                val root = runCatching { Json.parseToJsonElement(output.text) as? JsonObject }.getOrNull()
                val content: JsonElement? = root?.let { webContent(it) }
                if (content == null) output else output.copy(text = content.toString())
            }
        })
    }
    if (parts == message.parts) message else message.copy(parts = parts)
}
