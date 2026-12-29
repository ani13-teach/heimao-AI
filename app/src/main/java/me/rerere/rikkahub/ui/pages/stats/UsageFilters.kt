package me.rerere.rikkahub.ui.pages.stats

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.rikkahub.data.usage.UsageDateRange
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private enum class UsageFilterTarget { PROVIDER, MODEL }

@Composable
fun UsageFilters(
    state: UsageStatsState,
    onRange: (UsageDateRange) -> Unit,
    onProvider: (String?) -> Unit,
    onModel: (String?) -> Unit,
    onReset: () -> Unit,
) {
    var showDates by rememberSaveable { mutableStateOf(false) }
    var target by rememberSaveable { mutableStateOf<UsageFilterTarget?>(null) }
    val today = LocalDate.now()
    val presets = listOf(
        "全部时间" to UsageDateRange(),
        "今天" to UsageDateRange(today, today),
        "近 7 天" to UsageDateRange(today.minusDays(6), today),
        "近 30 天" to UsageDateRange(today.minusDays(29), today),
        "本月" to UsageDateRange(today.withDayOfMonth(1), today),
    )
    val customRange = presets.none { it.second == state.filter.range }
    val selectedProvider = state.providers.find { it.id == state.filter.providerId }
    val providerLabel = selectedProvider?.let { option ->
        if (state.providers.count { it.label == option.label } > 1 && option.detail != null) {
            "${option.label} · ${option.detail}"
        } else option.label
    } ?: if (state.filter.providerId == null) "全部供应商" else "已选供应商"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            presets.forEach { (label, range) ->
                FilterChip(selected = state.filter.range == range, onClick = { onRange(range) }, label = { Text(label) })
            }
            FilterChip(selected = customRange, onClick = { showDates = true }, label = { Text("自定义") })
        }
        BoxWithConstraints {
            val provider: @Composable (Modifier) -> Unit = { modifier ->
                UsageFilterButton(
                    label = "供应商",
                    value = providerLabel,
                    modifier = modifier,
                    enabled = !state.loading && !state.error,
                    onClick = { target = UsageFilterTarget.PROVIDER },
                )
            }
            val model: @Composable (Modifier) -> Unit = { modifier ->
                UsageFilterButton(
                    label = "模型",
                    value = state.models.find { it.id == state.filter.modelKey }?.label
                        ?: if (state.filter.modelKey == null) "全部模型" else "已选模型",
                    modifier = modifier,
                    enabled = !state.loading && !state.error,
                    onClick = { target = UsageFilterTarget.MODEL },
                )
            }
            if (maxWidth < 320.dp || LocalDensity.current.fontScale > 1.3f) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    provider(Modifier.fillMaxWidth())
                    model(Modifier.fillMaxWidth())
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    provider(Modifier.weight(1f))
                    model(Modifier.weight(1f))
                }
            }
        }
        if (state.filter.range.start != null || state.filter.providerId != null || state.filter.modelKey != null) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (customRange) TextButton(onClick = { showDates = true }, modifier = Modifier.weight(1f)) {
                    Text("${state.filter.range.start} 至 ${state.filter.range.end}")
                }
                TextButton(onClick = onReset) { Text("重置筛选") }
            }
        }
    }
    if (showDates) UsageDateDialog(state.filter.range, { showDates = false }) {
        onRange(it)
        showDates = false
    }
    target?.let { current ->
        val provider = current == UsageFilterTarget.PROVIDER
        UsageOptionSheet(
            title = if (provider) "选择供应商" else "选择模型",
            allLabel = if (provider) "全部供应商" else "全部模型",
            options = if (provider) state.providers else state.models,
            selected = if (provider) state.filter.providerId else state.filter.modelKey,
            onDismiss = { target = null },
            onSelect = {
                if (provider) onProvider(it) else onModel(it)
                target = null
            },
        )
    }
}

@Composable
private fun UsageFilterButton(label: String, value: String, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier.heightIn(min = 56.dp), shape = MaterialTheme.shapes.medium) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(HugeIcons.ArrowDown01, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun UsageDateDialog(range: UsageDateRange, onDismiss: () -> Unit, onSelect: (UsageDateRange) -> Unit) {
    val dates = rememberDateRangePickerState(
        initialSelectedStartDateMillis = range.start?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        initialSelectedEndDateMillis = range.end?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = dates.selectedStartDateMillis != null, onClick = {
                val start = dates.selectedStartDateMillis ?: return@TextButton
                val end = dates.selectedEndDateMillis ?: start
                onSelect(UsageDateRange(
                    Instant.ofEpochMilli(start).atZone(ZoneOffset.UTC).toLocalDate(),
                    Instant.ofEpochMilli(end).atZone(ZoneOffset.UTC).toLocalDate(),
                ))
            }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) {
        DateRangePicker(
            state = dates,
            title = { Text("选择统计日期", modifier = Modifier.padding(24.dp)) },
            modifier = Modifier.height(500.dp),
        )
    }
}
