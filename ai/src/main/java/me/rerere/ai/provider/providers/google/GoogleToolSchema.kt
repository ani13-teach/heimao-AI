package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.*

/** Remove unsupported schema keywords without deleting equally named user parameters. */
internal fun googleToolSchema(schema: JsonElement): JsonElement {
    if (schema !is JsonObject) return schema
    return buildJsonObject {
        schema.forEach { (key, value) ->
            when (key) {
                "const" -> if ("enum" !in schema && value is JsonPrimitive && value.isString) put("enum", JsonArray(listOf(value)))
                "exclusiveMinimum", "exclusiveMaximum", "format", "additionalProperties" -> Unit
                "properties", "\$defs", "definitions", "patternProperties" -> put(key,
                    if (value is JsonObject) JsonObject(value.mapValues { googleToolSchema(it.value) }) else value)
                "items", "not" -> put(key, if (value is JsonArray) JsonArray(value.map(::googleToolSchema)) else googleToolSchema(value))
                "anyOf", "oneOf", "allOf", "prefixItems" -> put(key,
                    if (value is JsonArray) JsonArray(value.map(::googleToolSchema)) else value)
                else -> put(key, value)
            }
        }
        val constraints = listOf("const", "exclusiveMinimum", "exclusiveMaximum", "format", "additionalProperties")
            .mapNotNull { key -> schema[key]?.let { "$key: $it" } }
        if (constraints.isNotEmpty()) {
            val description = (schema["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            put("description", listOf(description, constraints.joinToString("; ")).filter { it.isNotEmpty() }.joinToString("\n"))
        }
    }
}
