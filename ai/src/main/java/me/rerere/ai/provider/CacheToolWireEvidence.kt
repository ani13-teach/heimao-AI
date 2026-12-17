package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class CacheToolWireEvent(
    val sequence: Int,
    val eventIndex: Int,
    val partIndex: Int,
    val serviceCallAlias: String? = null,
    val serviceIndex: Int? = null,
    val namePresent: Boolean,
    val argumentsPresent: Boolean,
    val argumentBytes: Int,
    val thoughtSignaturePresent: Boolean,
    val willContinue: Boolean? = null,
)

internal class CacheToolWireEvidence(private val alias: (String) -> String) {
    private var eventIndex = 0
    var count: Int = 0
        private set
    private val events = mutableListOf<CacheToolWireEvent>()
    fun events(): List<CacheToolWireEvent> = events.toList()
    fun wire(data: String) {
        eventIndex++
        val root = Json.parseToJsonElement(data) as? JsonObject ?: return
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return
        val parts = ((candidate["content"] as? JsonObject)?.get("parts") as? JsonArray).orEmpty()
        parts.forEachIndexed { index, value ->
            val part = value as? JsonObject ?: return@forEachIndexed
            val call = part["functionCall"] as? JsonObject ?: return@forEachIndexed
            count++
            if (events.size >= 128) return@forEachIndexed
            val args = call["args"] ?: call["partialArgs"]
            events += CacheToolWireEvent(count, eventIndex, index,
                (call["id"] as? JsonPrimitive)?.contentOrNull?.let(alias),
                ((call["index"] ?: part["index"]) as? JsonPrimitive)?.intOrNull,
                (call["name"] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true,
                args != null, args?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                (part["thoughtSignature"] as? JsonPrimitive)?.contentOrNull?.isNotEmpty() == true,
                (call["willContinue"] as? JsonPrimitive)?.booleanOrNull)
        }
    }
}
