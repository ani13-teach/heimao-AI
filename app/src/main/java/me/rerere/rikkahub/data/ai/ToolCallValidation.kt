package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.validateToolArguments
import me.rerere.rikkahub.data.ai.tools.normalizeWorkspaceToolArguments
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.log.sanitizeToolInput
import me.rerere.ai.ui.validationFailure
import me.rerere.ai.ui.withValidationFailure

internal fun validateToolCallForExecution(
    call: UIMessagePart.Tool,
    tools: List<Tool>,
    parse: (UIMessagePart.Tool) -> JsonElement = { Json.parseToJsonElement(it.input.ifBlank { "{}" }) },
): UIMessagePart.Tool {
    if (call.validationFailure != null) return call
    val definition = tools.firstOrNull { it.name == call.toolName }
    val schema = definition?.parameters() as? InputSchema.Obj
    fun failure(reason: String): UIMessagePart.Tool = call.withValidationFailure(reason, buildJsonObject {
        if (definition == null) {
            put("available_tools", JsonArray(tools.take(32).map { JsonPrimitive(it.name) }))
        } else {
            put("tool", definition.name)
            put("input", sanitizeToolInput(call.input).take(4096))
            if (call.input.length > 4096) put("input_truncated", true)
            schema?.let {
                val requirements = buildJsonObject {
                    put("type", "object")
                    put("properties", it.properties)
                    it.required?.let { fields -> put("required", JsonArray(fields.map(::JsonPrimitive))) }
                }
                val safeRequirements = sanitizeToolInput(requirements.toString())
                put("requirements", safeRequirements.take(8192))
                if (safeRequirements.length > 8192) put("requirements_truncated", true)
            }
        }
    })
    if (definition == null) return failure("工具名称不在当前可用工具列表中，请使用已提供的工具名称")
    val arguments = try {
        parse(call)
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        return failure("参数格式无法解析，请重新生成完整的 JSON 对象")
    }
    val normalized = try {
        normalizeWorkspaceToolArguments(definition.name, arguments)
    } catch (error: IllegalArgumentException) {
        return failure(error.message ?: "工具参数冲突，请按参数定义重新提交")
    }
    val error = validateToolArguments(normalized, schema) ?: return call
    return failure(error)
}
