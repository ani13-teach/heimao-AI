package me.rerere.rikkahub.ui.pages.stats

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkahub.data.usage.UsageRow
import me.rerere.rikkahub.data.usage.UsageTotals
import me.rerere.rikkahub.ui.theme.CustomColors
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun UsageSummaryCard(totals: UsageTotals, onInfo: () -> Unit) {
    Card(colors = CustomColors.cardColorsOnSurfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("用量汇总", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onInfo) { Text("统计说明") }
            }
            UsageMetricPair(
                first = { UsageMetric("累计 Token", usageTotal(totals), prominent = true) },
                second = {
                    UsageMetric("缓存命中率", usageCacheRate(totals), prominent = true, color = MaterialTheme.colorScheme.primary)
                },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            UsageSecondaryMetrics(totals)
            UsageSampleCounts(totals)
        }
    }
}

@Composable
internal fun UsageDetailRow(row: UsageRow, providerDetail: String? = null) {
    var expanded by rememberSaveable(row.key) { mutableStateOf(false) }
    Card(
        onClick = { expanded = !expanded },
        colors = CustomColors.cardColorsOnSurfaceContainer,
        modifier = Modifier.fillMaxWidth().semantics { stateDescription = if (expanded) "已展开" else "已折叠" },
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(row.label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        listOfNotNull(providerDetail, row.detail, "${usageCount(row.totals.requests)} 次请求").joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = if (expanded) "收起${row.label}详情" else "展开${row.label}详情",
                    modifier = Modifier.size(20.dp),
                )
            }
            UsageMetricPair(
                first = { UsageMetric("累计 Token", usageTotal(row.totals)) },
                second = { UsageMetric("缓存命中率", usageCacheRate(row.totals), color = MaterialTheme.colorScheme.primary) },
            )
            AnimatedVisibility(visible = expanded, modifier = Modifier.fillMaxWidth()) {
                SelectionContainer(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        UsageSecondaryMetrics(row.totals)
                        UsageSampleCounts(row.totals)
                    }
                }
            }
        }
    }
}

@Composable
private fun UsageSecondaryMetrics(totals: UsageTotals) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        UsageMetricPair(
            first = { UsageMetric("输入 Token", if (totals.usageReports > 0) usageCount(totals.inputTokens) else "未上报", secondary = true) },
            second = { UsageMetric("输出 Token", if (totals.usageReports > 0) usageCount(totals.outputTokens) else "未上报", secondary = true) },
        )
        UsageMetricPair(
            first = { UsageMetric("缓存读取 Token", if (totals.cacheReports > 0) usageCount(totals.cacheTokens) else "未上报", secondary = true) },
            second = {
                UsageMetric(
                    "平均首字响应",
                    totals.averageFirstTokenMs?.let { String.format(Locale.getDefault(), "%.2f 秒", it / 1000) } ?: "暂无样本",
                    secondary = true,
                )
            },
        )
    }
}

@Composable
private fun UsageSampleCounts(totals: UsageTotals) {
    Text(
        "${usageCount(totals.requests)} 次请求 · ${usageCount(totals.usageReports)} 次用量上报\n" +
            "${usageCount(totals.cacheReports)} 次缓存上报 · ${usageCount(totals.firstTokenSamples)} 次首字计时",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun UsageMetric(
    label: String,
    value: String,
    prominent: Boolean = false,
    secondary: Boolean = false,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = when {
                prominent -> MaterialTheme.typography.headlineMedium
                secondary -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.titleLarge
            }.copy(fontFeatureSettings = "tnum"),
            fontWeight = if (secondary) FontWeight.Medium else FontWeight.SemiBold,
            color = color,
        )
    }
}

@Composable
private fun UsageMetricPair(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        if (maxWidth < 280.dp || LocalDensity.current.fontScale > 1.3f) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                first()
                second()
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(modifier = Modifier.weight(1f)) { first() }
                Column(modifier = Modifier.weight(1f)) { second() }
            }
        }
    }
}

internal fun usageCount(value: Long): String = NumberFormat.getIntegerInstance().format(value)

internal fun usageTotal(totals: UsageTotals): String = if (totals.usageReports > 0) usageCount(totals.totalTokens) else "未上报"

internal fun usageCacheRate(totals: UsageTotals): String = totals.cacheHitRate?.let {
    String.format(Locale.getDefault(), "%.1f%%", it * 100)
} ?: if (totals.cacheReports == 0L) "未上报" else "暂无样本"
