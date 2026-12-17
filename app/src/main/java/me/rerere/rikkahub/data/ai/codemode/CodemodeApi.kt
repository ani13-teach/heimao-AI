package me.rerere.rikkahub.data.ai.codemode

import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool

internal fun lookupCodemodeApi(arguments: JsonElement, definitions: List<Tool>): JsonArray {
    val requests = arguments as? JsonArray ?: error("api arguments must be an array")
    require(requests.size <= 20) { "api accepts at most 20 requests" }
    val tools = callableCodemodeTools(definitions)
    if (requests.isEmpty()) return JsonArray(tools.sortedBy { it.name }.map { tool ->
        buildJsonObject { put("name", tool.name); put("description", codemodeToolSummary(tool)) }
    })

    fun text(value: JsonElement?, field: String): String {
        val result = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        require(!result.isNullOrEmpty()) { "$field must be a non-empty string" }
        return result
    }
    fun inNamespace(tool: Tool, namespace: String): Boolean {
        val prefix = namespace.removePrefix("mcp__").trimEnd('_').lowercase()
        val name = tool.name.lowercase().removePrefix("mcp__")
        return name.startsWith("${prefix}_") || name.startsWith("${prefix}.")
    }
    fun search(query: String, candidates: List<Tool>, limit: Int): List<Tool> {
        val words = query.lowercase().split(Regex("\\s+")).distinct()
        return candidates.map { tool -> tool to words.sumOf { word ->
            (if (tool.name.lowercase().contains(word)) 3 else 0) +
                (if (tool.description.lowercase().contains(word)) 1 else 0)
        } }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Tool, Int>> { it.second }.thenBy { it.first.name })
            .take(limit).map { it.first }
    }

    val selected = requests.flatMap { request ->
        when (request) {
            is JsonPrimitive -> {
                val name = text(request, "api request")
                val exact = tools.find { it.name == name } ?: tools.find { codemodeIdentifier(it.name) == name }
                if (exact != null) listOf(exact) else search(name, tools, 6)
            }
            is JsonObject -> {
                require(request.keys.all { it in setOf("query", "namespace", "limit") }) { "Unknown api request field" }
                val namespace = request["namespace"]?.let { text(it, "namespace") }
                val query = request["query"]?.let { text(it, "query") }
                require(query != null || namespace != null) { "api request requires query or namespace" }
                val limit = request["limit"]?.let { value ->
                    (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                        ?: error("limit must be an integer")
                } ?: 6
                require(limit in 1..20) { "limit must be 1..20" }
                val candidates = if (namespace == null) tools else tools.filter { inNamespace(it, namespace) }
                if (query == null) candidates.sortedBy { it.name }.take(limit) else search(query, candidates, limit)
            }
            else -> error("api request must be a tool-name string or {query, namespace?, limit?}")
        }
    }.distinctBy { it.name }
    return JsonArray(selected.map { describeCodemodeTool(it) })
}
