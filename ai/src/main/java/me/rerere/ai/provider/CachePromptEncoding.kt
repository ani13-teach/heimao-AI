package me.rerere.ai.provider

import kotlinx.serialization.json.*

internal fun JsonObject.withoutClaudeCacheControls(): JsonObject {
    fun strip(value: JsonElement): JsonElement = (value as? JsonObject)?.let { JsonObject(it - "cache_control") } ?: value
    return JsonObject(mapValues { (field, value) ->
        when (field) {
            "tools", "system" -> (value as? JsonArray)?.let { JsonArray(it.map(::strip)) } ?: value
            "messages" -> (value as? JsonArray)?.let { messages -> JsonArray(messages.map { value ->
                val message = value as? JsonObject
                val content = message?.get("content") as? JsonArray
                if (message != null && content != null) JsonObject(message + ("content" to JsonArray(content.map(::strip)))) else value
            }) } ?: value
            else -> value
        }
    } - "cache_control")
}

internal fun JsonElement.canonical(): JsonElement = when (this) {
    is JsonObject -> JsonObject(toSortedMap().mapValues { it.value.canonical() })
    is JsonArray -> JsonArray(map { it.canonical() })
    else -> this
}


internal fun JsonObject.claudeCachePolicies(): Set<String> {
    val policies = linkedSetOf<String>()
    fun inspect(value: JsonElement?) {
        val control = (value as? JsonObject)?.get("cache_control") as? JsonObject ?: return
        policies += JsonObject(control.filterKeys { it == "type" || it == "ttl" }).canonical().toString()
    }
    inspect(this)
    for (field in listOf("tools", "system")) (this[field] as? JsonArray)?.forEach(::inspect)
    (this["messages"] as? JsonArray)?.forEach { message ->
        ((message as? JsonObject)?.get("content") as? JsonArray)?.forEach(::inspect)
    }
    return policies
}
