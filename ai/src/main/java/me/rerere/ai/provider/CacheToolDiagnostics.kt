package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

@Serializable
data class CacheAssistantContext(
    val assistantId: String,
    val conversationId: String,
    val settings: JsonObject,
)

@Serializable
data class CacheToolParameter(
    val name: String,
    val type: String?,
    val required: Boolean,
    val descriptionPresent: Boolean,
    val allowedValueCount: Int? = null,
)

@Serializable
data class CacheToolSchemaEvidence(
    val parameterCount: Int,
    val requiredCount: Int,
    val undefinedRequiredCount: Int,
    val parameters: List<CacheToolParameter>,
    val truncated: Boolean = false,
)

@Serializable
data class CacheToolEntry(
    val path: String,
    val kind: String,
    val name: String? = null,
    val callId: String? = null,
    val payloadBytes: Int,
    /** Null means this entry was not present in the preceding request. */
    val contentChanged: Boolean? = null,
    val supportsParallelCalls: Boolean? = null,
    val logicalCallId: String? = null,
    val callGroupId: String? = null,
    val resultAvailable: Boolean? = null,
    val approvalStatus: String? = null,
    val parameterSchema: CacheToolSchemaEvidence? = null,
)

@Serializable
data class CacheResponseToolCall(
    val callId: String,
    val name: String,
    val inputBytes: Long,
    val complete: Boolean,
    val serverSide: Boolean = false,
    val wireSequences: List<Int> = emptyList(),
)

@Serializable
data class CacheToolTrace(
    val definitions: List<CacheToolEntry>,
    val history: List<CacheToolEntry>,
    val responseCalls: List<CacheResponseToolCall> = emptyList(),
    val definitionCount: Int,
    val historyCount: Int,
    val responseCallCount: Int = 0,
    val truncated: Boolean = false,
    val requestedParameters: JsonObject = JsonObject(emptyMap()),
    val effectiveParameters: JsonObject = JsonObject(emptyMap()),
)

internal data class CacheToolFingerprint(val entry: CacheToolEntry, val fingerprint: String, val identity: String)

internal data class CacheToolSnapshot(
    val definitions: List<CacheToolFingerprint>,
    val history: List<CacheToolFingerprint>,
    val definitionCount: Int,
    val historyCount: Int,
    val definitionsHash: String,
    val historyHash: String,
    val choiceHash: String,
    val requestedParameters: JsonObject,
    val effectiveParameters: JsonObject,
) {
    fun trace(previous: CacheToolSnapshot?): CacheToolTrace {
        fun compare(current: List<CacheToolFingerprint>, old: List<CacheToolFingerprint>?) = current.map { item ->
            val before = old?.find { it.identity == item.identity }
            item.entry.copy(contentChanged = before?.let { it.fingerprint != item.fingerprint })
        }
        return CacheToolTrace(
            definitions = compare(definitions, previous?.definitions),
            history = compare(history, previous?.history),
            definitionCount = definitionCount,
            historyCount = historyCount,
            truncated = definitionCount > definitions.size || historyCount > history.size,
            requestedParameters = requestedParameters,
            effectiveParameters = effectiveParameters,
        )
    }
}

/** Reads only protocol locations. Tool arguments and result bodies are never traversed or persisted. */
internal fun captureCacheTools(
    body: JsonObject, params: TextGenerationParams, tracker: CacheWireTracker, safe: (String) -> String,
): CacheToolSnapshot {
    val definitions = mutableListOf<CacheToolFingerprint>()
    val history = mutableListOf<CacheToolFingerprint>()
    val allHistory = StringBuilder()
    var definitionCount = 0
    var historyCount = 0
    val logicalCalls = if (params.customBody.any { it.key in setOf("messages", "input", "contents") }) emptyList() else {
        params.logicalPrompt?.toMessages().orEmpty().flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
    }
    val logicalPositions = mutableMapOf<Pair<String, String>, Int>()
    fun addDefinition(value: JsonObject, path: String) {
        definitionCount++
        if (definitions.size >= 512) return
        val function = value["function"] as? JsonObject ?: value
        val name = (function["name"] as? JsonPrimitive)?.contentOrNull
            ?: (value["type"] as? JsonPrimitive)?.contentOrNull
            ?: value.keys.singleOrNull()
        definitions += CacheToolFingerprint(
            CacheToolEntry(path, "DEFINITION", name?.let(safe), payloadBytes = value.toString().toByteArray(Charsets.UTF_8).size,
                supportsParallelCalls = params.tools.find { it.name == name }?.supportsParallelCalls,
                parameterSchema = ((function["parameters"] ?: function["input_schema"]) as? JsonObject)?.let { schema ->
                    val properties = (schema["properties"] as? JsonObject).orEmpty()
                    val required = (schema["required"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
                    val types = setOf("string", "number", "integer", "boolean", "object", "array", "null")
                    CacheToolSchemaEvidence(properties.size, required.size, required.count { it !in properties },
                        properties.entries.take(128).map { (field, value) ->
                            val rule = value as? JsonObject
                            val type = rule?.get("type")
                            val labels = if (type is JsonArray) type.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                                else listOfNotNull((type as? JsonPrimitive)?.contentOrNull)
                            CacheToolParameter(safe(field).take(120), labels.filter { it in types }.joinToString(" / ").ifEmpty { null },
                                field in required, (rule?.get("description") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true,
                                (rule?.get("enum") as? JsonArray)?.size)
                        }, properties.size > 128)
                }),
            tracker.digest(value.toString()), path,
        )
    }
    (body["tools"] as? JsonArray)?.forEachIndexed { index, element ->
        val tool = element as? JsonObject ?: return@forEachIndexed
        val declarations = tool["functionDeclarations"] as? JsonArray ?: tool["function_declarations"] as? JsonArray
        if (declarations != null) declarations.forEachIndexed { j, declaration ->
            (declaration as? JsonObject)?.let { addDefinition(it, "tools[$index].functionDeclarations[$j]") }
        } else addDefinition(tool, "tools[$index]")
    }
    fun addHistory(value: JsonObject, path: String, kind: String, id: JsonElement?, name: JsonElement?, payload: JsonElement?) {
        historyCount++
        allHistory.append(path).append(':').append(tracker.digest(value.toString())).append('\n')
        if (history.size >= 2048) return
        val rawId = (id as? JsonPrimitive)?.contentOrNull
        val rawName = (name as? JsonPrimitive)?.contentOrNull
        val logicalCall = if (rawId != null) logicalCalls.find { it.toolCallId == rawId } else rawName?.let { toolName ->
            val key = kind to toolName
            val position = logicalPositions[key] ?: 0
            logicalPositions[key] = position + 1
            logicalCalls.filter { it.toolName == toolName && (kind != "RESULT" || it.isExecuted) }.getOrNull(position)
        }
        val approval = logicalCall?.approvalState?.let {
            when (it) {
                ToolApprovalState.Auto -> "AUTO"
                ToolApprovalState.Pending -> "PENDING"
                ToolApprovalState.Approved -> "APPROVED"
                is ToolApprovalState.Denied -> "DENIED"
                is ToolApprovalState.Answered -> "ANSWERED"
            }
        }
        val payloadText = if (payload is JsonPrimitive && payload.isString) payload.content else payload?.toString()
        history += CacheToolFingerprint(
            CacheToolEntry(path, kind, rawName?.let(safe), rawId?.let(safe),
                payloadText?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                logicalCallId = logicalCall?.toolCallId?.let(safe), callGroupId = logicalCall?.callGroupId?.let(safe),
                resultAvailable = logicalCall?.isExecuted, approvalStatus = approval),
            tracker.digest(value.toString()), "$kind:${rawId ?: logicalCall?.toolCallId ?: path}",
        )
    }
    (body["messages"] as? JsonArray)?.forEachIndexed { i, element ->
        val message = element as? JsonObject ?: return@forEachIndexed
        (message["tool_calls"] as? JsonArray)?.forEachIndexed { j, call ->
            val value = call as? JsonObject ?: return@forEachIndexed
            val function = value["function"] as? JsonObject
            addHistory(value, "messages[$i].tool_calls[$j]", "CALL", value["id"], function?.get("name"), function?.get("arguments"))
        }
        if ((message["role"] as? JsonPrimitive)?.contentOrNull == "tool") {
            addHistory(message, "messages[$i]", "RESULT", message["tool_call_id"], message["name"], message["content"])
        }
        (message["content"] as? JsonArray)?.forEachIndexed { j, content ->
            val value = content as? JsonObject ?: return@forEachIndexed
            val type = (value["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            when {
                type == "tool_use" || type == "server_tool_use" || type.endsWith("_tool_use") ->
                    addHistory(value, "messages[$i].content[$j]", "CALL", value["id"], value["name"], value["input"])
                type == "tool_result" || type.endsWith("_tool_result") ->
                    addHistory(value, "messages[$i].content[$j]", "RESULT", value["tool_use_id"], null, value["content"])
            }
        }
    }
    (body["input"] as? JsonArray)?.forEachIndexed { i, element ->
        val value = element as? JsonObject ?: return@forEachIndexed
        when ((value["type"] as? JsonPrimitive)?.contentOrNull) {
            "function_call" -> addHistory(value, "input[$i]", "CALL", value["call_id"], value["name"], value["arguments"])
            "function_call_output" -> addHistory(value, "input[$i]", "RESULT", value["call_id"], null, value["output"])
        }
    }
    (body["contents"] as? JsonArray)?.forEachIndexed { i, element ->
        ((element as? JsonObject)?.get("parts") as? JsonArray)?.forEachIndexed { j, part ->
            val value = part as? JsonObject ?: return@forEachIndexed
            for ((key, kind) in listOf("functionCall" to "CALL", "functionResponse" to "RESULT")) {
                val function = value[key] as? JsonObject ?: continue
                addHistory(function, "contents[$i].parts[$j].$key", kind, function["id"], function["name"],
                    function[if (kind == "CALL") "args" else "response"])
            }
        }
    }
    // Only known numeric and Boolean controls can be copied from caller-overridable request fields.
    fun controls(value: JsonObject, prefix: String = ""): Map<String, JsonElement> = buildMap {
        value.forEach { (key, item) ->
            val primitive = item as? JsonPrimitive
            if (key in setOf("temperature", "top_p", "topP", "top_k", "topK", "max_tokens", "max_completion_tokens",
                    "max_output_tokens", "maxOutputTokens", "parallel_tool_calls", "stream", "seed", "thinkingBudget", "budget_tokens") &&
                primitive != null && !primitive.isString && (primitive.doubleOrNull?.isFinite() == true || primitive.booleanOrNull != null)) {
                put(prefix + key, primitive)
            }
            if (key in setOf("generationConfig", "thinkingConfig", "thinking") && item is JsonObject) putAll(controls(item, "$prefix$key."))
        }
    }
    val requested = buildJsonObject {
        params.temperature?.let { put("temperature", it) }
        params.topP?.let { put("topP", it) }
        params.maxTokens?.let { put("maxTokens", it) }
        params.model.streamOutput?.let { put("streamOutput", it) }
        put("reasoningLevel", params.reasoningLevel.name)
        put("customHeaderCount", params.customHeaders.size)
        put("customBodyCount", params.customBody.size)
    }
    val choice = buildJsonObject {
        listOf("tool_choice", "parallel_tool_calls", "toolConfig").forEach { key -> body[key]?.let { put(key, it) } }
    }
    val effective = buildJsonObject {
        controls(body).forEach { (key, value) -> put(key, value) }
        val choice = body["tool_choice"]
        val choiceObject = choice as? JsonObject
        val choiceMode = (choice as? JsonPrimitive)?.contentOrNull
            ?: (choiceObject?.get("type") as? JsonPrimitive)?.contentOrNull
        if (choiceMode in setOf("auto", "none", "required", "any", "tool", "function")) put("toolChoice", choiceMode)
        val choiceName = (choiceObject?.get("name") as? JsonPrimitive)?.contentOrNull
            ?: ((choiceObject?.get("function") as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
        choiceName?.let { put("toolChoiceName", safe(it)) }
        val googleChoice = ((body["toolConfig"] as? JsonObject)?.get("functionCallingConfig") as? JsonObject)
        val googleMode = (googleChoice?.get("mode") as? JsonPrimitive)?.contentOrNull
        if (googleMode in setOf("AUTO", "ANY", "NONE", "VALIDATED")) put("functionCallingMode", googleMode)
        val effort = (body["reasoning_effort"] as? JsonPrimitive)?.contentOrNull
            ?: ((body["reasoning"] as? JsonObject)?.get("effort") as? JsonPrimitive)?.contentOrNull
        if (effort in setOf("none", "minimal", "low", "medium", "high", "xhigh", "max")) put("reasoningEffort", effort)
    }
    return CacheToolSnapshot(definitions, history, definitionCount, historyCount,
        tracker.digest(body["tools"].toString()), tracker.digest(allHistory.toString()), tracker.digest(choice.toString()),
        requested, effective)
}

internal class CacheResponseToolCapture(private val safe: (String) -> String) {
    private data class Call(var name: String = "", var bytes: Long = 0, var complete: Boolean = false, val server: Boolean = false, var wireSequences: List<Int> = emptyList())
    private val calls = linkedMapOf<String, Call>()
    private var truncated = false

    private fun call(id: String, server: Boolean = false): Call? {
        calls[id]?.let { return it }
        if (calls.size >= 512) { truncated = true; return null }
        return Call(server = server).also { calls[id] = it }
    }

    fun chunks(chunks: Iterable<StreamChunk>) {
        chunks.forEach { chunk ->
            when (chunk) {
                is StreamChunk.ToolCallStart -> call(chunk.id)?.let {
                    it.name = chunk.toolName.take(500)
                    it.wireSequences = (chunk.metadata?.get("google_tool_wire_sequences") as? JsonArray)
                        .orEmpty().mapNotNull { value -> (value as? JsonPrimitive)?.intOrNull }
                }
                is StreamChunk.ToolCallDelta -> call(chunk.id)?.let {
                    it.name = (it.name + chunk.toolNameDelta).take(500)
                    it.bytes += chunk.inputDelta.toByteArray(Charsets.UTF_8).size
                }
                is StreamChunk.ToolCallEnd -> call(chunk.id)?.complete = true
                is StreamChunk.ServerToolStart -> call(chunk.id, true)?.let {
                    it.name = chunk.toolName.take(500)
                    it.bytes = chunk.input?.toString()?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0
                }
                is StreamChunk.ServerToolInputDelta -> call(chunk.id, true)?.let { it.bytes += chunk.inputDelta.toByteArray(Charsets.UTF_8).size }
                is StreamChunk.ServerToolInputEnd -> call(chunk.id, true)?.complete = true
                is StreamChunk.ServerToolEnd -> call(chunk.id, true)?.let {
                    chunk.input?.let { input -> it.bytes = input.toString().toByteArray(Charsets.UTF_8).size.toLong() }
                    it.complete = true
                }
                else -> Unit
            }
        }
    }

    fun message(message: UIMessage) {
        message.parts.forEach { part ->
            when (part) {
                is UIMessagePart.Tool -> call(part.toolCallId)?.let {
                    it.name = part.toolName.take(500); it.bytes = part.input.toByteArray(Charsets.UTF_8).size.toLong(); it.complete = true
                }
                is UIMessagePart.ServerTool -> call(part.toolCallId, true)?.let {
                    it.name = part.toolName.take(500); it.bytes = part.input?.toString()?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0
                    it.complete = part.isFinished
                }
                else -> Unit
            }
        }
    }

    fun finish(trace: CacheToolTrace): CacheToolTrace = trace.copy(
        responseCalls = calls.map { (id, value) -> CacheResponseToolCall(safe(id), safe(value.name), value.bytes, value.complete, value.server, value.wireSequences) },
        responseCallCount = calls.size,
        truncated = trace.truncated || truncated,
    )
}
