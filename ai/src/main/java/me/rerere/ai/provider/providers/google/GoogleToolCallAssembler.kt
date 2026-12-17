package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.*
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata

/** Unidentified fragments are joined only when exactly one unfinished call can own them. */
internal class GoogleToolCallAssembler(private val responseId: String) {
    private data class Call(
        val id: String,
        val key: String?,
        var name: String,
        var args: JsonElement? = null,
        var signature: String? = null,
        var continuing: Boolean? = null,
        val sequences: MutableList<Int> = mutableListOf(),
    )
    private val calls = mutableListOf<Call>()
    private var sequence = 0
    private var callSequence = 0

    fun append(part: JsonObject) {
        val fragment = part["functionCall"]!!.jsonObject
        val key = (fragment["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { "id:$it" }
            ?: ((fragment["index"] ?: part["index"]) as? JsonPrimitive)?.intOrNull?.let { "index:$it" }
        val name = (fragment["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val args = fragment["args"]
        val candidates = calls.filter { call ->
            call.continuing != false &&
                (name.isBlank() || call.name == name || call.name.isBlank()) &&
                (call.continuing == true || call.args == null || call.args == JsonObject(emptyMap()) || call.name.isBlank())
        }
        val signatureOnly = name.isBlank() && args == null && part.containsKey("thoughtSignature")
        val existing = if (key == null && signatureOnly) calls.singleOrNull()
            else if (key != null) calls.singleOrNull { it.key == key && (name.isBlank() || it.name == name || it.name.isBlank()) }
            else candidates.singleOrNull()?.takeIf { name.isBlank() || it.continuing == true || (it.name.isBlank() && (args == null || args == JsonObject(emptyMap()))) }
        val call = existing ?: Call("$responseId:tool-${++callSequence}", key, name).also(calls::add)
        if (call.name.isBlank()) call.name = name
        call.args = mergeArgs(call.args, args)
        (part["thoughtSignature"] as? JsonPrimitive)?.contentOrNull?.let { call.signature = it }
        (fragment["willContinue"] as? JsonPrimitive)?.booleanOrNull?.let { call.continuing = it }
        sequence++
        if (sequence <= 128) call.sequences += sequence
    }

    fun drain(): List<UIMessagePart.Tool> = calls.map { call ->
        val metadata = GoogleThoughtMetadata(thoughtSignature = call.signature).toMetadata()
        UIMessagePart.Tool(call.id, call.name,
            when (val args = call.args) {
                null -> ""
                is JsonPrimitive -> if (args.isString) args.content else args.toString()
                else -> args.toString()
            }, output = emptyList(), metadata = JsonObject(metadata.orEmpty() +
                ("google_tool_wire_sequences" to JsonArray(call.sequences.map(::JsonPrimitive)))))
    }.also { calls.clear() }

    private fun mergeArgs(previous: JsonElement?, next: JsonElement?): JsonElement? = when {
        next == null -> previous
        previous == null -> next
        previous is JsonObject && next is JsonObject -> JsonObject(previous.toMutableMap().apply {
            next.forEach { (key, value) ->
                put(key, if (get(key) is JsonObject && value is JsonObject) mergeArgs(get(key), value)!! else value)
            }
        })
        previous is JsonPrimitive && previous.isString && next is JsonPrimitive && next.isString ->
            JsonPrimitive(previous.content + next.content)
        else -> next
    }
}
