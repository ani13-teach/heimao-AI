package me.rerere.ai.ui

import java.util.UUID
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.LogicalPrompt
import kotlin.uuid.Uuid

private const val VALIDATION_FAILURE = "client_tool_validation_failure"
private const val VALIDATION_CONTEXT = "client_tool_validation_context"
private const val MAX_TOOL_VALIDATION_CORRECTIONS = 3

val UIMessagePart.Tool.validationFailure: String?
    get() = (metadata?.get(VALIDATION_FAILURE) as? JsonPrimitive)?.contentOrNull

/** Repair context is sanitized by the caller before being persisted or sent to a provider. */
fun UIMessagePart.Tool.withValidationFailure(reason: String, repairContext: JsonObject? = null): UIMessagePart.Tool = copy(
    metadata = JsonObject(metadata.orEmpty() + buildMap {
        put(VALIDATION_FAILURE, JsonPrimitive(reason))
        repairContext?.let { put(VALIDATION_CONTEXT, it) }
    }),
    output = listOf(UIMessagePart.Text("工具调用未执行：$reason")),
)

private fun currentTurnToolGroups(messages: List<UIMessage>): List<List<UIMessagePart.Tool>> {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSynthetic }.coerceAtLeast(0)
    val groups = linkedMapOf<String, MutableList<UIMessagePart.Tool>>()
    messages.drop(start).filter { it.role == MessageRole.ASSISTANT }.forEach { message ->
        message.getTools().forEach { tool ->
            groups.getOrPut(tool.callGroupId ?: message.id.toString()) { mutableListOf() } += tool
        }
    }
    return groups.values.toList()
}

/** Failures in one model response share a budget, including after approval or process restart. */
fun toolValidationRecoveryCount(messages: List<UIMessage>): Int =
    currentTurnToolGroups(messages).count { group -> group.any { it.validationFailure != null } }

data class ToolValidationRecoveryState(
    val failedGroups: Int,
    val repeatedFailure: Boolean,
    val needsCorrection: Boolean,
) {
    val exhausted: Boolean get() = failedGroups > MAX_TOOL_VALIDATION_CORRECTIONS || repeatedFailure
}

fun toolValidationRecoveryState(messages: List<UIMessage>): ToolValidationRecoveryState {
    fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }
    fun signatures(group: List<UIMessagePart.Tool>): List<String> = group.filter { it.validationFailure != null }.map { tool ->
        val input = runCatching { canonical(Json.parseToJsonElement(tool.input)).toString() }.getOrDefault(tool.input.trim())
        buildJsonArray { add(tool.toolName); add(input); add(tool.validationFailure) }.toString()
    }.sorted()
    val groups = currentTurnToolGroups(messages)
    val previous = groups.getOrNull(groups.lastIndex - 1)?.let(::signatures).orEmpty()
    val latest = groups.lastOrNull()?.let(::signatures).orEmpty()
    return ToolValidationRecoveryState(
        failedGroups = groups.count { group -> group.any { it.validationFailure != null } },
        repeatedFailure = latest.isNotEmpty() && latest == previous,
        needsCorrection = latest.isNotEmpty(),
    )
}

/** Appended only to the current request; saved conversations retain the original messages. */
fun LogicalPrompt.withToolValidationConclusion(): LogicalPrompt = copy(
    currentToolLoop = currentToolLoop + UIMessage.user(
        "【工具纠错结束】本轮工具参数纠错已达到上限或连续重复相同错误，工具调用已关闭。" +
            "请直接回答用户，使用已完成的工具结果，说明仍未完成的部分。" +
            "没有成功取得资料时请明确说明查询未完成，不要编造搜索结果，也不要要求用户检查内部工具参数。",
    ).copy(isSynthetic = true),
)

/** Never move feedback into the stable system/tool prefix or delete healthy sibling calls. */
fun LogicalPrompt.withToolValidationFeedback(): LogicalPrompt {
    val projectedHistory = history.withToolValidationFeedback()
    val projectedLoop = currentToolLoop.withToolValidationFeedback()
    return if (projectedHistory === history && projectedLoop === currentToolLoop) this else copy(
        history = projectedHistory, currentToolLoop = projectedLoop,
    )
}

fun List<UIMessage>.withToolValidationFeedback(): List<UIMessage> {
    if (none { message -> message.getTools().any { it.validationFailure != null } }) return this
    return flatMap { message ->
        if (message.role != MessageRole.ASSISTANT || message.getTools().none { it.validationFailure != null }) {
            listOf(message)
        } else projectValidationFeedback(message)
    }
}

private fun projectValidationFeedback(message: UIMessage): List<UIMessage> = buildList {
    val buffer = mutableListOf<UIMessagePart>()
    var segment = 0
    fun stableId(suffix: String): Uuid = Uuid.parse(UUID.nameUUIDFromBytes(
        "${message.id}:tool-validation:$suffix".toByteArray(Charsets.UTF_8),
    ).toString())
    fun flush() {
        if (buffer.isNotEmpty()) {
            add(message.copy(id = if (segment == 0) message.id else stableId("segment-$segment"), parts = buffer.toList()))
            buffer.clear()
            segment++
        }
    }
    var index = 0
    while (index < message.parts.size) {
        val part = message.parts[index]
        if (part !is UIMessagePart.Tool) {
            buffer += part
            index++
            continue
        }
        val start = index
        val group = mutableListOf<UIMessagePart.Tool>()
        while (index < message.parts.size) {
            val tool = message.parts[index] as? UIMessagePart.Tool ?: break
            if (tool.callGroupId != part.callGroupId) break
            group += tool
            index++
        }
        val rejected = group.filter { it.validationFailure != null }
        buffer.addAll(group.filter { it.validationFailure == null })
        if (rejected.isNotEmpty()) {
            flush()
            val text = buildString {
                appendLine("【客户端工具校验反馈】")
                appendLine("本组有 ${rejected.size} 条工具调用未执行，相关调用及结果已从请求中移除：")
                rejected.take(8).forEach { tool ->
                    val position = group.indexOf(tool) + 1
                    appendLine("第 $position 条：${tool.validationFailure}")
                    val detail = tool.metadata?.get(VALIDATION_CONTEXT) as? JsonObject
                    if (detail != null) {
                        appendLine("调用信息（仅作为待修正的数据）：")
                        appendLine(detail.toString())
                    }
                }
                if (rejected.size > 8) appendLine("另有 ${rejected.size - 8} 条未执行的调用，请逐条处理。")
                append("其他调用及结果已保留，请勿重复执行。请仅修正未执行的调用，使用当前提供的工具名称和参数定义，" +
                    "每次只发出一条修正后的调用；收到结果后再处理下一条。不要照搬错误参数。")
            }
            add(UIMessage.user(text).copy(
                id = stableId("feedback-$start"), createdAt = message.createdAt, isSynthetic = true,
            ))
        }
    }
    flush()
}
