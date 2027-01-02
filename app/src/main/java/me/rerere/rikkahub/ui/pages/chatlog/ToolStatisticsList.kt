package me.rerere.rikkahub.ui.pages.chatlog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.log.McpPhase
import me.rerere.rikkahub.data.log.McpTiming
import me.rerere.rikkahub.data.log.ToolStatistics
import me.rerere.rikkahub.ui.theme.CustomColors

internal fun LazyListScope.toolStatisticsList(tools: List<ToolStatistics>, enabled: Boolean) {
    item {
        val label = when {
            !enabled -> "统计已暂停。勾选“错误日志”后继续记录工具调用。"
            tools.isEmpty() -> "最近 24 小时暂无工具调用"
            else -> "最近 24 小时 · 工具调用 ${tools.sumOf { it.calls }} 次 · 失败 ${tools.sumOf { it.failures }} 次"
        }
        Text(label, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
    }
    items(tools, key = { it.toolName }) { stats ->
        Card(Modifier.fillMaxWidth().padding(horizontal = 8.dp), colors = CustomColors.cardColorsOnSurfaceContainer) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stats.toolName, style = MaterialTheme.typography.titleSmall)
                val percent = "%.1f".format(stats.successes * 100.0 / stats.calls)
                Text("成功率 $percent% · 成功 ${stats.successes} / ${stats.calls} · 失败 ${stats.failures}")
                Text("平均 ${stats.averageMs} ms · P95 ${stats.p95Ms} ms", style = MaterialTheme.typography.bodyMedium)
                if (stats.timeouts + stats.rateLimits + stats.cooldownBlocks > 0) {
                    Text("超时 ${stats.timeouts} · 限流 ${stats.rateLimits} · 冷却拦截 ${stats.cooldownBlocks}")
                }
                if (stats.retries > 0) Text("换钥重试 ${stats.retries} 次 · 恢复 ${stats.recoveredCalls} 次调用")
                if (stats.failureStages.isNotEmpty()) {
                    Text("失败阶段：" + stats.failureStages.entries.joinToString(" · ") { "${stageLabel(it.key)} ${it.value}" },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun stageLabel(name: String): String = when (name) {
    McpPhase.CONNECT.name -> "连接"
    McpPhase.QUEUE.name -> "排队"
    McpPhase.INITIALIZE.name -> "初始化"
    McpPhase.RESPONSE.name -> "等待响应"
    McpPhase.RESULT.name -> "处理结果"
    McpPhase.COOLDOWN.name -> "冷却"
    "EXECUTION" -> "执行"
    else -> name
}

@Composable
internal fun McpTimingRows(timing: McpTiming) {
    DetailRow("结束阶段", stageLabel(timing.finalPhase.name))
    DetailRow("MCP 总耗时", "${timing.totalMs} ms")
    DetailRow("分段耗时", timing.phaseMs.entries.joinToString(" · ") { "${stageLabel(it.key.name)} ${it.value} ms" })
    if (timing.attempts.size > 1) DetailRow("尝试次数", timing.attempts.size.toString())
}
