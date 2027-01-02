package me.rerere.rikkahub.ui.pages.stats

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkahub.data.usage.CacheReuseTotals
import me.rerere.rikkahub.data.usage.UsageRow
import me.rerere.rikkahub.data.usage.UsageTotals
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.formatTokenCount
import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun UsageSummaryCard(
    totals: UsageTotals,
    onInfo: () -> Unit,
    cacheReuse: CacheReuseTotals = CacheReuseTotals(),
) {
    Card(colors = CustomColors.cardColorsOnSurfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("用量汇总", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onInfo) { Text("统计说明") }
            }
            UsagePrimaryMetrics(totals)
            UsageCacheReuseMetric(cacheReuse)
        }
    }
}

@Composable
internal fun UsageDetailRow(
    row: UsageRow,
    providerDetail: String? = null,
    cacheReuse: CacheReuseTotals = CacheReuseTotals(),
) {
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
            UsagePrimaryMetrics(row.totals)
            UsageCacheReuseMetric(cacheReuse)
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
            first = { UsageMetric("输入 Token", if (totals.usageReports > 0) usageTokens(totals.inputTokens) else "未上报", secondary = true) },
            second = { UsageMetric("输出 Token", if (totals.usageReports > 0) usageTokens(totals.outputTokens) else "未上报", secondary = true) },
        )
        UsageMetric("缓存读取 Token", if (totals.cacheReports > 0) usageTokens(totals.cacheTokens) else "未上报", secondary = true)
    }
}

@Composable
private fun UsagePrimaryMetrics(totals: UsageTotals) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            UsageMetric("累计 Token", usageTotal(totals), compact = true)
        }
        Column(modifier = Modifier.weight(1f)) {
            UsageMetric("缓存命中率", usageCacheRate(totals), compact = true, color = MaterialTheme.colorScheme.primary)
        }
        Column(modifier = Modifier.weight(1.15f)) {
            UsageMetric("平均首字响应", usageFirstTokenTime(totals), compact = true)
        }
    }
}

@Composable
private fun UsageCacheReuseMetric(totals: CacheReuseTotals) {
    UsageMetricPair(
        first = { UsageMetric("缓存复用效率", usageCacheReuseRate(totals), secondary = true) },
        second = {
            Text(
                "${usageCount(totals.samples)} 次有效请求",
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.End,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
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
internal fun UsageMetric(
    label: String,
    value: String,
    compact: Boolean = false,
    secondary: Boolean = false,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label,
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (compact) 1 else Int.MAX_VALUE,
            autoSize = if (compact) TextAutoSize.StepBased(8.sp, MaterialTheme.typography.bodySmall.fontSize) else null,
        )
        Text(
            value,
            style = (if (secondary) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)
                .copy(fontFeatureSettings = "tnum"),
            fontWeight = if (secondary) FontWeight.Medium else FontWeight.SemiBold,
            color = color,
            maxLines = if (compact) 1 else Int.MAX_VALUE,
            autoSize = if (compact) TextAutoSize.StepBased(12.sp, MaterialTheme.typography.titleLarge.fontSize) else null,
        )
    }
}

@Composable
internal fun UsageMetricPair(first: @Composable () -> Unit, second: @Composable () -> Unit) {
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

internal fun usageFirstTokenTime(totals: UsageTotals): String = totals.averageFirstTokenMs?.let {
    String.format(Locale.getDefault(), "%.2f 秒", it / 1000)
} ?: "暂无样本"

internal fun usageTokens(value: Long): String = value.formatTokenCount(millionThreshold = 100_000) {
    if (it >= 1_000) DecimalFormat("0.##k").format(it / 1_000.0) else usageCount(it)
}

internal fun usageCount(value: Long): String = NumberFormat.getIntegerInstance().format(value)

internal fun usageTotal(totals: UsageTotals): String = if (totals.usageReports > 0) usageTokens(totals.totalTokens) else "未上报"

internal fun usageCacheReuseRate(totals: CacheReuseTotals): String = totals.efficiency?.let {
    String.format(Locale.getDefault(), "%.1f%%", it * 100)
} ?: "暂无样本"

internal fun usageCacheRate(totals: UsageTotals): String = totals.cacheHitRate?.let {
    String.format(Locale.getDefault(), "%.1f%%", it * 100)
} ?: if (totals.cacheReports == 0L) "未上报" else "暂无数据"
