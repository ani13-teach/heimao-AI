package me.rerere.rikkahub.ui.pages.chatlog

import android.content.ClipData
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import me.rerere.rikkahub.data.log.ToolCallInput
import me.rerere.rikkahub.data.log.ToolFailureStage
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.ui.context.LocalToaster
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.ChatLogEntry
import me.rerere.rikkahub.data.log.ChatLogCategory
import me.rerere.rikkahub.data.log.CacheLogSummary
import me.rerere.rikkahub.data.log.summarizeCacheLogs
import me.rerere.ai.provider.CacheBoundary
import me.rerere.ai.provider.PromptCacheApi
import me.rerere.ai.provider.PromptCacheChange
import me.rerere.ai.provider.PromptCacheSection
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.formatCompactTokens
import me.rerere.rikkahub.utils.formatTokenCount
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

@Composable
fun ChatLogPage(vm: ChatLogVM = koinViewModel()) {
    val categories by vm.categories.collectAsStateWithLifecycle()
    val entries by vm.entries.collectAsStateWithLifecycle()
    val tools by vm.tools.collectAsStateWithLifecycle()
    var logView by remember { mutableIntStateOf(0) }
    val visibleEntries = remember(entries, logView) {
        if (logView == 1) entries.filter { it is ChatLogEntry.ReasoningRequest || it is ChatLogEntry.ReasoningResult } else entries
    }
    val summaries = remember(entries) { summarizeCacheLogs(entries) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var exporting by remember { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            exporting = true
            try {
                val content = vm.exportCacheDiagnostics(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toInt())
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(content) }
                        ?: error("无法写入所选文件")
                }
                toaster.show("运行诊断日志已导出", type = ToastType.Success)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                toaster.show("导出失败：${error.message.orEmpty()}", type = ToastType.Error)
            } finally {
                exporting = false
            }
        }
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.chat_log_page_title)) },
                navigationIcon = { BackButton() },
                actions = {
                    TextButton(enabled = !exporting, onClick = { exportLauncher.launch("runtime-diagnostics-${System.currentTimeMillis()}.json") }) {
                        Text(if (exporting) "导出中" else "导出")
                    }
                    IconButton(onClick = { vm.refresh() }) {
                        Icon(HugeIcons.Refresh01, stringResource(R.string.chat_log_refresh))
                    }
                    IconButton(onClick = { vm.clear() }) {
                        Icon(HugeIcons.Delete01, stringResource(R.string.chat_log_clear))
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                CategoriesCard(
                    categories = categories,
                    onCategoryChange = vm::setCategory,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            item {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                    val tabs = listOf("明细", "思考", "缓存", "工具")
                    tabs.forEachIndexed { index, label ->
                        SegmentedButton(
                            selected = logView == index,
                            onClick = { logView = index },
                            shape = SegmentedButtonDefaults.itemShape(index, tabs.size),
                        ) { Text(label) }
                    }
                }
            }
            if (logView == 3) {
                toolStatisticsList(tools, ChatLogCategory.ERROR in categories)
            } else if (logView == 2) {
                if (summaries.isEmpty()) {
                    item { Text("暂无缓存用量记录", modifier = Modifier.padding(16.dp)) }
                }
                items(summaries) { summary ->
                    CacheSummaryCard(summary, Modifier.padding(horizontal = 8.dp))
                }
            } else if (visibleEntries.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                        colors = CustomColors.cardColorsOnSurfaceContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.chat_log_empty),
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            } else {
                items(visibleEntries) { entry ->
                    LogEntryCard(entry = entry, modifier = Modifier.padding(horizontal = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun CategoriesCard(
    categories: Set<ChatLogCategory>,
    onCategoryChange: (ChatLogCategory, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_log_level_title),
                style = MaterialTheme.typography.titleMedium,
            )
            val options = listOf(
                ChatLogCategory.ERROR to R.string.chat_log_category_error,
                ChatLogCategory.CACHE to R.string.chat_log_category_cache,
                ChatLogCategory.REASONING to R.string.chat_log_category_reasoning,
            )
            Column(modifier = Modifier.fillMaxWidth()) {
                options.forEach { (category, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = category in categories,
                                role = Role.Checkbox,
                                onValueChange = { onCategoryChange(category, it) },
                            )
                            .heightIn(min = 48.dp)
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = category in categories, onCheckedChange = null)
                        Text(stringResource(label))
                    }
                }
            }
            Text(
                text = stringResource(R.string.chat_log_retention_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LogEntryCard(entry: ChatLogEntry, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (entry.isError) HugeIcons.Alert01 else HugeIcons.ChartColumn,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (entry.isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
                Text(
                    text = when (entry) {
                        is ChatLogEntry.ReasoningRequest -> "思考请求诊断"
                        is ChatLogEntry.ReasoningResult -> "思考显示结果"
                        is ChatLogEntry.CacheRequest -> "缓存请求诊断"
                        is ChatLogEntry.RequestUsage -> stringResource(R.string.chat_log_type_usage)
                        is ChatLogEntry.ToolFailure -> stringResource(R.string.chat_log_type_tool_failure)
                        is ChatLogEntry.MemoryFailure -> stringResource(R.string.chat_log_type_memory_failure)
                        is ChatLogEntry.Crash -> stringResource(R.string.chat_log_type_crash)
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = TIME_FORMATTER.format(
                        Instant.ofEpochMilli(entry.timestamp).atZone(ZoneId.systemDefault())
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when (entry) {
                is ChatLogEntry.ReasoningRequest -> ReasoningRequestBody(entry)
                is ChatLogEntry.ReasoningResult -> ReasoningResultBody(entry)
                is ChatLogEntry.CacheRequest -> CacheRequestBody(entry)
                is ChatLogEntry.RequestUsage -> RequestUsageBody(entry)
                is ChatLogEntry.ToolFailure -> ToolFailureBody(entry)
                is ChatLogEntry.MemoryFailure -> MemoryFailureBody(entry)
                is ChatLogEntry.Crash -> CrashBody(entry)
            }
        }
    }
}

@Composable
private fun RequestUsageBody(entry: ChatLogEntry.RequestUsage) {
    DetailRow(stringResource(R.string.chat_log_model), entry.modelId)
    DetailRow(stringResource(R.string.chat_log_provider), "${entry.providerName} · ${entry.providerId}")
    entry.sessionKey?.let { DetailRow("会话", it.takeLast(10)) }
    when (entry.usageReported) {
        false -> DetailRow("用量", "服务商未报告")
        null -> DetailRow("用量", "历史记录")
        true -> Unit
    }
    if (entry.usageReported != false) {
        DetailRow(stringResource(R.string.chat_log_prompt_tokens), entry.promptTokens.formatCompactTokens())
        DetailRow(stringResource(R.string.chat_log_completion_tokens), entry.completionTokens.formatCompactTokens())
        val missingCache = entry.cacheUsageReported == false
        DetailRow(stringResource(R.string.chat_log_cache_read), if (missingCache || entry.cacheReadReported == false) "未报告" else entry.cacheReadTokens.formatCompactTokens())
        DetailRow(stringResource(R.string.chat_log_cache_write), if (entry.cacheWriteReported == true || entry.cacheWriteTokens > 0) entry.cacheWriteTokens.formatCompactTokens() else "未报告")
        DetailRow(stringResource(R.string.chat_log_total_tokens), entry.totalTokens.formatCompactTokens())
        DetailRow(stringResource(R.string.chat_log_cache_hit_rate), entry.cacheHitRate.toPercentText())
    }
    entry.cacheDiagnostic?.let { diagnostic ->
        val changes = if (diagnostic.baseline) "首次记录" else diagnostic.changes.entries.joinToString("、") { (section, change) ->
            "${section.displayName()}（${if (change == PromptCacheChange.APPENDED) "追加" else "变化"}）"
        }.ifEmpty { "未变化" }
        DetailRow("逻辑提示词分区", changes)
        if (diagnostic.api == PromptCacheApi.CLAUDE) {
            val boundaries = when {
                diagnostic.layoutSkipped -> "自定义结构，已跳过"
                diagnostic.appliedBoundaries.isEmpty() -> "未添加"
                else -> diagnostic.appliedBoundaries.joinToString("、") {
                    when (it) {
                        CacheBoundary.SYSTEM_END -> "系统"
                        CacheBoundary.MEMORY_END -> "记忆"
                        CacheBoundary.HISTORY_END -> "历史"
                        CacheBoundary.CURRENT_END -> "最新消息"
                    }
                }
            }
            DetailRow("请求缓存断点", boundaries)
        }
    }
}

private fun PromptCacheSection.displayName(): String = when (this) {
    PromptCacheSection.TOOLS -> "工具"
    PromptCacheSection.SYSTEM -> "系统"
    PromptCacheSection.MEMORY -> "记忆"
    PromptCacheSection.HISTORY -> "历史"
    PromptCacheSection.TRANSIENT -> "临时材料"
    PromptCacheSection.MEMORY_DELTA -> "记忆补丁"
    PromptCacheSection.CURRENT -> "当前轮"
    PromptCacheSection.CUSTOM_PROMPT -> "自定义请求"
}

@Composable
private fun CacheSummaryCard(summary: CacheLogSummary, modifier: Modifier = Modifier) {
    Card(modifier = modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(summary.modelId, style = MaterialTheme.typography.titleSmall)
            DetailRow("渠道", "${summary.providerName} · ${summary.providerId}")
            DetailRow("会话", summary.sessionKey?.takeLast(10) ?: "历史记录")
            DetailRow("生成步骤", summary.steps.toString())
            DetailRow("报告用量", "${summary.usageReports}/${summary.steps}")
            DetailRow("报告缓存读取量", "${summary.cacheReports}/${summary.steps}")
            DetailRow("有缓存读取", "${summary.hitSteps}/${summary.cacheReports}")
            DetailRow("已报缓存请求的输入", summary.inputTokens.formatTokenCount())
            DetailRow("缓存读取", summary.cacheReadTokens.formatTokenCount())
            DetailRow("缓存写入", if (summary.cacheWriteReports > 0) summary.cacheWriteTokens.formatTokenCount() else "未报告")
            DetailRow("缓存读取为零", summary.zeroReadSteps.toString())
            DetailRow("缓存读取未报告", summary.unreportedReadSteps.toString())
            DetailRow("输入用量回落请求", summary.inputDecreaseRequests.toString())
            DetailRow("工具名缺失 / 缺必填参数", "${summary.missingToolNames} / ${summary.missingRequiredArguments}")
            DetailRow("缓存命中率", summary.cacheHitRate.toPercentText())
        }
    }
}

@Composable
private fun ToolFailureBody(entry: ChatLogEntry.ToolFailure) {
    DetailRow(stringResource(R.string.chat_log_tool_name), entry.toolName)
    DetailRow(stringResource(R.string.chat_log_error_type), entry.errorType)
    if (entry.errorMessage.isNotBlank()) {
        DetailRow(stringResource(R.string.chat_log_reason), entry.errorMessage)
    }
    entry.input?.mcpTiming?.let { McpTimingRows(it) }
    if (entry.upstreamCode != null) {
        DetailRow(stringResource(R.string.chat_log_upstream_code), entry.upstreamCode)
    }
    entry.input?.let { ToolCallInputBody(it) }
}

@Composable
private fun MemoryFailureBody(entry: ChatLogEntry.MemoryFailure) {
    DetailRow(stringResource(R.string.chat_log_tool_name), entry.toolName)
    entry.action?.let { DetailRow(stringResource(R.string.chat_log_memory_action), it) }
    entry.recordId?.let { DetailRow(stringResource(R.string.chat_log_memory_record_id), it.toString()) }
    DetailRow(stringResource(R.string.chat_log_error_type), entry.errorType)
    if (entry.errorMessage.isNotBlank()) {
        DetailRow(stringResource(R.string.chat_log_reason), entry.errorMessage)
    }
    entry.input?.let { ToolCallInputBody(it) }
}

@Composable
internal fun ToolCallInputBody(input: ToolCallInput) {
    var expanded by remember(input) { mutableStateOf(false) }
    DetailRow("失败阶段", when (input.stage) {
        ToolFailureStage.VALIDATION -> "参数校验"
        ToolFailureStage.PARSING -> "参数解析"
        ToolFailureStage.EXECUTION -> "工具执行"
        ToolFailureStage.MCP_CONNECTION -> "MCP 连接"
        ToolFailureStage.MCP_RESULT -> "MCP 工具报错"
    })
    input.callId?.let { DetailRow("调用编号", it) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起调用参数" else "展开调用参数")
    }
    if (expanded) {
        input.modelToolName?.let { DetailRow("模型工具名称", it) }
        input.conversationId?.let { DetailRow("对话编号", it) }
        input.assistantId?.let { DetailRow("助手编号", it) }
        input.modelId?.let { DetailRow("模型", it) }
        input.providerId?.let { DetailRow("渠道编号", it) }
        input.serverId?.let { DetailRow("MCP 服务编号", it) }
        ToolInputText("模型原始输入", input.rawInput)
        if (input.executedInput != null) ToolInputText("处理后参数", input.executedInput)
        else Text("未取得处理后参数", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ToolInputText(label: String, value: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = {
            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, value))) }
        }) { Text("复制$label") }
    }
    SelectionContainer {
        Text(
            text = value.ifEmpty { "（空字符串）" },
            modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = JetbrainsMono,
        )
    }
}

@Composable
private fun CrashBody(entry: ChatLogEntry.Crash) {
    DetailRow(stringResource(R.string.chat_log_crash_thread), entry.threadName)
    DetailRow(stringResource(R.string.chat_log_error_type), entry.errorType)
    Text(
        text = entry.stackTrace,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = JetbrainsMono,
        maxLines = 12,
        overflow = TextOverflow.Ellipsis,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.End,
        )
    }
}

private fun Double?.toPercentText(): String =
    if (this == null) "—" else String.format(Locale.US, "%.1f%%", this * 100)
