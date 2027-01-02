package me.rerere.rikkahub.ui.pages.stats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.data.usage.CacheReuseTotals
import me.rerere.rikkahub.data.usage.UsageDateRange
import me.rerere.rikkahub.data.usage.UsageGrouping
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel

@Composable
fun UsageStatsContent(vm: UsageStatsVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    UsageStatsBody(state, vm::selectRange, vm::selectProvider, vm::selectModel, vm::selectGrouping, vm::resetFilters, vm::retry)
}

@Composable
internal fun UsageStatsBody(
    state: UsageStatsState,
    onRange: (UsageDateRange) -> Unit,
    onProvider: (String?) -> Unit,
    onModel: (String?) -> Unit,
    onGrouping: (UsageGrouping) -> Unit,
    onReset: () -> Unit,
    onRetry: () -> Unit,
) {
    var showInfo by rememberSaveable { mutableStateOf(false) }
    val providerDetails = state.providers.associate { it.id to it.detail }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "filters") { UsageFilters(state, onRange, onProvider, onModel, onReset) }
        if (state.recordingFailed) item(key = "recordingFailure") {
            Text("部分请求的统计保存失败，用量可能不完整。", color = MaterialTheme.colorScheme.error)
        }
        when {
            state.loading -> item(key = "loading") {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            state.error -> item(key = "error") {
                Column {
                    Text("无法读取本机用量统计", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = onRetry) { Text("重试") }
                }
            }
            state.totals.requests == 0L -> item(key = "empty") {
                UsageEmptyState(onReset, onInfo = { showInfo = true })
            }
            else -> item(key = "summary") {
                UsageSummaryCard(state.totals, onInfo = { showInfo = true }, cacheReuse = state.cacheReuse)
            }
        }
        if (!state.loading && !state.error && state.totals.requests > 0) {
            item(key = "detailHeading") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("用量明细", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        UsageGrouping.entries.forEach { grouping ->
                            FilterChip(
                                selected = state.filter.grouping == grouping,
                                onClick = { onGrouping(grouping) },
                                label = { Text(if (grouping == UsageGrouping.PROVIDER) "按供应商" else "按模型") },
                            )
                        }
                    }
                }
            }
            items(state.rows, key = { "usage:${state.filter.grouping}:${it.key}" }) { row ->
                UsageDetailRow(
                    row,
                    if (state.filter.grouping == UsageGrouping.PROVIDER) providerDetails[row.key] else null,
                    state.cacheReuseRows[row.key] ?: CacheReuseTotals(),
                )
            }
        }
    }
    if (showInfo) UsageStatsInfo(onDismiss = { showInfo = false })
}

@Composable
private fun UsageEmptyState(onReset: () -> Unit, onInfo: () -> Unit) {
    Card(colors = CustomColors.cardColorsOnSurfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("当前筛选下暂无请求记录", style = MaterialTheme.typography.titleMedium)
            Text(
                "可调整时间范围、供应商或模型查看其他记录。仅统计本设备启用用量统计后的请求。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row {
                TextButton(onClick = onReset) { Text("重置筛选") }
                TextButton(onClick = onInfo) { Text("统计说明") }
            }
        }
    }
}

@Composable
private fun UsageStatsInfo(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("统计说明") },
        text = {
            Text(
                "缓存读取 Token 已包含在输入 Token 中，不应与输入重复相加。缓存命中率 = 所选时间范围内缓存读取 Token 总和 ÷ 全部输入 Token 总和，同时遵循供应商和模型筛选。未上报缓存读取的请求输入也计入分母，缺失的读取量不估算；全部未上报时显示“未上报”。\n\n" +
                    "缓存复用效率 = 有效请求的缓存读取 Token 总和 ÷ 对应前次完整输入 Token 总和，按 Token 量加权。仅纳入已确认前缀完整延续、前次输入量已保存且计数有效的连续聊天请求，包含工具续跑和重试；首次预热、前缀变化或未知、失败、取消及缺失或异常计数不参与。该值是以前次输入量为基准的复用估计；本次还可能缓存上次回复等新增内容，因此可超过 100%，不截断，也不代表服务端故障率。\n\n" +
                    "复用效率遵循当前日期、供应商和模型筛选，使用范围内全部有效历史记录。已有前次输入量的旧记录自动参与；更早缺少关联数据的记录无法可靠回算，不补零，没有有效记录时显示“暂无样本”。\n\n" +
                    "首字计时从流式请求开始到首次正文、思考或工具等响应，仅统计流式响应；没有计时样本时显示“暂无样本”。\n\n" +
                    "仅统计此设备启用本功能后的文本模型请求，包含工具续跑、重试及辅助生成。未上报的用量不估算，删除聊天或清理运行日志不影响统计。“24小时”从当前时间向前滚动计算，其余日期按本地时区计算。",
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}
