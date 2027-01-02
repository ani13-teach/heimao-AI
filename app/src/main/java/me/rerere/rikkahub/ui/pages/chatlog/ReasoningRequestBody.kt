package me.rerere.rikkahub.ui.pages.chatlog

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.log.ChatLogEntry
import me.rerere.rikkahub.utils.formatTokenCount

@Composable
internal fun ReasoningRequestBody(entry: ChatLogEntry.ReasoningRequest) {
    val request = entry.request
    val trace = request.reasoning ?: return
    DetailRow("模型", entry.modelId)
    trace.requestedModel?.let { DetailRow("实际请求模型", it) }
    entry.versionName?.let { DetailRow("应用版本", "$it (${entry.versionCode ?: "—"})") }
    DetailRow("渠道", entry.providerName)
    DetailRow("接口", request.policy.api.name)
    DetailRow("会话", entry.sessionKey ?: "未记录")
    DetailRow("生成步骤", request.stepId)
    DetailRow("请求编号", request.requestId)
    DetailRow("重试 / 请求序号", "${request.attempt} / ${request.requestIndex}")
    DetailRow("请求状态", request.outcome.name)
    DetailRow("HTTP 状态", request.httpStatus?.toString() ?: "未收到")
    DetailRow("耗时", "${request.durationMillis} ms")
    request.serverRequestId?.let { DetailRow("服务端请求编号", it) }
    request.errorType?.let { DetailRow("错误类型", it) }
    DetailRow("模型推理能力", if (trace.reasoningAbility) "已勾选" else "未勾选")
    DetailRow("思考档位", when (trace.configuredLevel) {
        "OFF" -> "关闭"
        "AUTO" -> "自动"
        "LOW" -> "低"
        "MEDIUM" -> "中"
        "HIGH" -> "高"
        "XHIGH" -> "超高"
        "MAX" -> "最高"
        else -> trace.configuredLevel
    })
    DetailRow("返回方式", if (trace.streaming) "流式" else "完整返回")
    if (trace.customParameterKeys.isNotEmpty()) DetailRow("自定义参数", trace.customParameterKeys.joinToString("、"))
    DiagnosticText("实际请求参数", prettyJson.encodeToString(JsonObject.serializer(), trace.requestParameters))
    DetailRow("返回模型", trace.responseModels.joinToString("、").ifEmpty { "未报告" })
    DetailRow("返回编号", trace.responseIds.joinToString("、").ifEmpty { "未报告" })
    DetailRow("结束原因", trace.finishReasons.joinToString("、").ifEmpty { "未报告" })
    DetailRow("思考 token", trace.thoughtTokens?.formatTokenCount() ?: "未报告")
    DetailRow("应用读到的思考字符数", trace.parsedReasoningChars.toString())
    DetailRow("应用读到的正文长度", trace.parsedTextChars.toString())
    DetailRow("接口思考字段", trace.reasoningFields.joinToString("\n").ifEmpty { "未返回" })
    DetailRow("返回分段数量", trace.eventCount.toString())
    DetailRow("非 JSON 分段数量", trace.malformedEvents.toString())
    DetailRow("返回记录", if (trace.traceTruncated) "已截断" else "完整")
    trace.usage?.let { DiagnosticText("接口用量明细", prettyJson.encodeToString(JsonObject.serializer(), it)) }
    var expanded by remember(entry) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起返回记录" else "查看返回记录") }
    if (expanded) {
        val preview = remember(entry) { buildString {
            for (event in trace.events) {
                appendLine("[${event.index}] +${event.elapsedMillis} ms ${event.event.orEmpty()}")
                appendLine(event.data)
                if (length >= 8000) break
            }
        }.take(8000) }
        DiagnosticText("接口返回预览", preview.ifEmpty { "未收到返回内容" })
        Text("已保存的全部分段可通过页面顶部“导出”查看。", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun ReasoningResultBody(entry: ChatLogEntry.ReasoningResult) {
    DetailRow("模型", entry.modelId)
    DetailRow("渠道", entry.providerName)
    DetailRow("生成步骤", entry.stepId)
    DetailRow("消息中的思考段数", entry.reasoningParts.toString())
    DetailRow("消息中的思考字符数", entry.reasoningChars.toString())
    DetailRow("消息中的正文长度", entry.textChars.toString())
    DetailRow("本步骤开始前的思考字符数", entry.baselineReasoningChars.toString())
    DetailRow("本步骤开始前的正文长度", entry.baselineTextChars.toString())
}

@Composable
private fun DiagnosticText(label: String, value: String) {
    Text(label, style = MaterialTheme.typography.labelMedium)
    SelectionContainer { Text(value, style = MaterialTheme.typography.bodySmall) }
}

private val prettyJson = Json { prettyPrint = true }
