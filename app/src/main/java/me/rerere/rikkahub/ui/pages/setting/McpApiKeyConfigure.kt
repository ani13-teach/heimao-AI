package me.rerere.rikkahub.ui.pages.setting

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.mcp.MCP_MAX_API_KEYS
import me.rerere.rikkahub.data.ai.mcp.McpApiKey
import me.rerere.rikkahub.data.ai.mcp.McpApiKeyRuntime
import me.rerere.rikkahub.data.ai.mcp.McpApiKeyStatus
import me.rerere.rikkahub.data.ai.mcp.McpKeyPlacement
import me.rerere.rikkahub.data.ai.mcp.McpKeyPoolConfig
import me.rerere.rikkahub.data.ai.mcp.McpKeyRotationMode
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.migrateLegacyApiKey
import me.rerere.rikkahub.data.ai.mcp.parseMcpApiKeys
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Date


@Composable
internal fun McpApiKeySettings(config: McpServerConfig, update: (McpServerConfig) -> Unit, onManage: () -> Unit) {
    val manager = koinInject<McpManager>()
    val states by manager.keyStates.collectAsStateWithLifecycle()
    val now = keyClock()
    val pool = config.commonOptions.keyPool
    val keys = pool?.keys.orEmpty()
    val runtime = remember(config, states) { keys.associate { it.id to manager.getKeyRuntime(config, it) } }
    val available = keys.count { it.enabled && runtime.getValue(it.id).effectiveStatus(now) == McpApiKeyStatus.AVAILABLE }
    val unchecked = keys.count { it.enabled && runtime.getValue(it.id).effectiveStatus(now) == McpApiKeyStatus.UNCHECKED }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("API 密钥", style = MaterialTheme.typography.titleMedium)
        Card(colors = CardDefaults.cardColors(containerColor = CustomColors.listItemColors.containerColor)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${keys.size} / $MCP_MAX_API_KEYS 条密钥", style = MaterialTheme.typography.titleLarge)
                Text("可用 $available · 未检查 $unchecked · 已停用 ${keys.count { !it.enabled }}", style = MaterialTheme.typography.bodySmall)
                val cooling = keys.count { it.enabled && runtime.getValue(it.id).effectiveStatus(now) == McpApiKeyStatus.COOLING }
                val failed = keys.count { it.enabled && runtime.getValue(it.id).effectiveStatus(now) in setOf(McpApiKeyStatus.INVALID, McpApiKeyStatus.QUOTA, McpApiKeyStatus.INCOMPATIBLE) }
                if (cooling > 0 || failed > 0) Text("冷却 $cooling · 失效、额度用尽或不兼容 $failed", style = MaterialTheme.typography.bodySmall)
                val next = previewNextKey(config, runtime, states[config.id]?.lastKeyId, now)
                Text(next?.let { "下次使用：${it.name}" } ?: "暂无可用密钥", style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = config.commonOptions.oauth?.enabled != true, onClick = {
                    val migrated = config.migrateLegacyApiKey()
                    update(if (migrated.commonOptions.keyPool == null) migrated.clone(
                        commonOptions = migrated.commonOptions.copy(keyPool = McpKeyPoolConfig())
                    ) else migrated)
                    onManage()
                }) { Text("管理密钥 ›") }
                if (config.commonOptions.oauth?.enabled == true) Text("正在使用 OAuth 授权", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (pool != null) {
            Text("轮换方式", style = MaterialTheme.typography.labelMedium)
            listOf(McpKeyRotationMode.ROUND_ROBIN to "逐次轮换", McpKeyRotationMode.FAILOVER to "优先首条，失败切换").forEach { (mode, label) ->
                FilterChip(selected = pool.mode == mode, onClick = { update(config.withPool(pool.copy(mode = mode))) }, label = { Text(label) })
            }
            Text(if (pool.mode == McpKeyRotationMode.ROUND_ROBIN) "每次工具调用使用下一条可用密钥" else "按列表顺序优先选择可用密钥", style = MaterialTheme.typography.bodySmall)
            var advanced by remember { mutableStateOf(false) }
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起密钥传递方式" else "密钥传递方式") }
            if (advanced) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    McpKeyPlacement.entries.forEach { placement ->
                        FilterChip(selected = pool.placement == placement, onClick = {
                            update(config.withPool(pool.copy(placement = placement,
                                parameterName = if (placement == McpKeyPlacement.QUERY) "tavilyApiKey" else "Authorization",
                                valueTemplate = if (placement == McpKeyPlacement.HEADER) "Bearer {key}" else "{key}")))
                        }, label = { Text(if (placement == McpKeyPlacement.QUERY) "URL 参数" else "请求头") })
                    }
                }
                OutlinedTextField(value = pool.parameterName, onValueChange = { update(config.withPool(pool.copy(parameterName = it))) },
                    label = { Text("参数名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = pool.valueTemplate, onValueChange = { update(config.withPool(pool.copy(valueTemplate = it))) },
                    label = { Text("值格式") }, supportingText = { Text("用 {key} 代表密钥，例如 Bearer {key}") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun McpKeyRotationSummary(config: McpServerConfig) {
    val manager = koinInject<McpManager>()
    val states by manager.keyStates.collectAsStateWithLifecycle()
    val now = keyClock()
    val pool = config.commonOptions.keyPool ?: return
    val runtime = remember(config, states) { pool.keys.associate { it.id to manager.getKeyRuntime(config, it) } }
    val next = previewNextKey(config, runtime, states[config.id]?.lastKeyId, now)
    Card(colors = CardDefaults.cardColors(containerColor = CustomColors.listItemColors.containerColor), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (pool.mode == McpKeyRotationMode.ROUND_ROBIN) "逐次轮换" else "优先首条，失败切换", style = MaterialTheme.typography.titleSmall)
            Text(next?.let { "下次使用：${it.name}" } ?: "暂无可用密钥", style = MaterialTheme.typography.bodySmall)
            Text("共 ${pool.keys.size} 条密钥 · 已启用 ${pool.keys.count { it.enabled }} 条", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun McpApiKeyManagement(config: McpServerConfig, update: (McpServerConfig) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    val manager = koinInject<McpManager>()
    val states by manager.keyStates.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val now = keyClock()
    val pool = config.commonOptions.keyPool ?: McpKeyPoolConfig()
    val runtime = remember(config, states) { pool.keys.associate { it.id to manager.getKeyRuntime(config, it) } }
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("全部") }
    var showImport by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<McpApiKey?>(null) }
    var deleting by remember { mutableStateOf<McpApiKey?>(null) }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val next = previewNextKey(config, runtime, states[config.id]?.lastKeyId, now)
    val filters = listOf("全部", "可用", "未检查", "冷却中", "已失效", "额度用尽", "不兼容", "已停用")
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 返回") }
            Text("密钥管理", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(enabled = !checking, onClick = { showImport = true }) { Text("批量添加") }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${pool.keys.size} / $MCP_MAX_API_KEYS 条", modifier = Modifier.weight(1f))
            TextButton(enabled = pool.keys.size < MCP_MAX_API_KEYS && !checking, onClick = { editing = McpApiKey() }) { Text("＋ 添加密钥") }
        }
        OutlinedTextField(value = search, onValueChange = { search = it }, label = { Text("搜索名称或尾号") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            filters.forEach { item -> FilterChip(selected = filter == item, onClick = { filter = item }, label = { Text(item) }) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("按列表顺序轮换", style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = !checking && pool.keys.any { it.enabled }, onClick = {
                checking = true
                scope.launch {
                    try {
                        val failed = mutableListOf<String>()
                        for (key in pool.keys.filter { it.enabled }) {
                            message = "正在检查：${key.name}"
                            val result = manager.checkApiKey(config, key)
                            if (result != "连接检查通过") failed.add("${key.name}：$result")
                        }
                        message = if (failed.isEmpty()) "检查完成，请查看各条密钥状态" else failed.joinToString("\n")
                    } finally { checking = false }
                }
            }) { Text(if (checking) "正在检查…" else "检查全部") }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState())) }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val shown = pool.keys.filter { key ->
                (search.isBlank() || key.name.contains(search, true) || key.secret.takeLast(4).contains(search, true)) &&
                    (filter == "全部" || filter == keyStatusLabel(key, runtime.getValue(key.id), now))
            }
            if (shown.isEmpty()) item { Text("没有符合条件的密钥", Modifier.padding(16.dp)) }
            items(shown, key = { it.id }) { key ->
                val status = runtime.getValue(key.id)
                Card(colors = CardDefaults.cardColors(containerColor = CustomColors.listItemColors.containerColor)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(key.name.ifBlank { "密钥" }, style = MaterialTheme.typography.titleSmall)
                                Text("•••• ${if (key.secret.length > 4) key.secret.takeLast(4) else ""}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (next?.id == key.id) Text("下次使用", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 8.dp))
                            Switch(checked = key.enabled, onCheckedChange = { enabled ->
                                update(config.withPool(pool.copy(keys = pool.keys.map { if (it.id == key.id) it.copy(enabled = enabled) else it })))
                            })
                        }
                        Text(keyStatusLabel(key, status, now), style = MaterialTheme.typography.labelMedium,
                            color = if (status.effectiveStatus(now) in setOf(McpApiKeyStatus.INVALID, McpApiKeyStatus.INCOMPATIBLE)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                        if (status.retryAt > now && status.effectiveStatus(now) in setOf(McpApiKeyStatus.COOLING, McpApiKeyStatus.QUOTA)) {
                            Text("${SimpleDateFormat("HH:mm:ss", LocalConfiguration.current.locales[0]).format(Date(status.retryAt))} 后恢复", style = MaterialTheme.typography.bodySmall)
                        }
                        status.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text("成功 ${status.successes} 次 · 失败 ${status.failures} 次", style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(enabled = !checking && key.enabled, onClick = {
                                checking = true
                                scope.launch {
                                    try { message = "${key.name}：${manager.checkApiKey(config, key)}" }
                                    finally { checking = false }
                                }
                            }) { Text("检查") }
                            TextButton(enabled = !checking, onClick = { editing = key }) { Text("编辑") }
                            TextButton(enabled = !checking, onClick = { deleting = key }) { Text("删除") }
                        }
                    }
                }
            }
        }
    }
    if (showImport) McpKeyImportDialog(config, onDismiss = { showImport = false }) { secrets ->
        val added = secrets.mapIndexed { index, secret -> McpApiKey(name = "密钥 ${pool.keys.size + index + 1}", secret = secret) }
        update(config.withPool(pool.copy(keys = pool.keys + added)))
        showImport = false
    }
    editing?.let { key -> McpKeyEditDialog(key, config, onDismiss = { editing = null }) { saved ->
        val exists = pool.keys.any { it.id == saved.id }
        update(config.withPool(pool.copy(keys = if (exists) pool.keys.map { if (it.id == saved.id) saved else it } else pool.keys + saved)))
        editing = null
    } }
    deleting?.let { key -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除密钥？") },
        text = { Text("删除“${key.name}”？") }, confirmButton = { TextButton(onClick = {
            update(config.withPool(pool.copy(keys = pool.keys.filterNot { it.id == key.id })))
            deleting = null
        }) { Text("删除") } }, dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }) }
}

@Composable
private fun McpKeyImportDialog(config: McpServerConfig, onDismiss: () -> Unit, onAdd: (List<String>) -> Unit) {
    var text by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val parsed = remember(text, config) { parseMcpApiKeys(text, config) }
    val remaining = MCP_MAX_API_KEYS - config.commonOptions.keyPool!!.keys.size
    val error = when {
        parsed.invalid > 0 -> "有 ${parsed.invalid} 行无法识别，请修改后添加"
        parsed.secrets.size > remaining -> "最多保存 $MCP_MAX_API_KEYS 条，还能添加 $remaining 条"
        else -> null
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("批量添加密钥") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
            Text("每行一条密钥，也可以粘贴带密钥的服务地址")
            OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("密钥列表") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp, max = 280.dp),
                visualTransformation = if (visible) VisualTransformation.None else multilineSecretMask)
            TextButton(onClick = { visible = !visible }) { Text(if (visible) "隐藏密钥" else "显示密钥") }
            Text("新增 ${parsed.secrets.size} 条 · 重复 ${parsed.duplicates} 条 · 无法识别 ${parsed.invalid} 条", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(enabled = error == null && parsed.secrets.isNotEmpty(), onClick = { onAdd(parsed.secrets) }) { Text("添加") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
private fun McpKeyEditDialog(key: McpApiKey, config: McpServerConfig, onDismiss: () -> Unit, onSave: (McpApiKey) -> Unit) {
    val pool = config.commonOptions.keyPool!!
    var name by remember(key.id) { mutableStateOf(key.name) }
    var secret by remember(key.id) { mutableStateOf(key.secret) }
    var visible by remember { mutableStateOf(false) }
    val candidate = key.copy(name = name.trim().ifBlank { "密钥 ${pool.keys.size + 1}" }, secret = secret.trim())
    val others = pool.keys.filterNot { it.id == key.id }
    val error = pool.copy(keys = others + candidate).validationError()
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (pool.keys.any { it.id == key.id }) "编辑密钥" else "添加密钥") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(value = name, onValueChange = { name = it.take(40) }, label = { Text("名称") }, singleLine = true)
            OutlinedTextField(value = secret, onValueChange = { secret = it }, label = { Text("密钥") },
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { visible = !visible }) { Text(if (visible) "隐藏" else "显示") } })
            if (secret.isNotBlank()) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(enabled = error == null, onClick = { onSave(candidate) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

private val multilineSecretMask = VisualTransformation { value ->
    androidx.compose.ui.text.input.TransformedText(
        androidx.compose.ui.text.AnnotatedString(value.text.map { if (it == '\n') it else '•' }.joinToString("")),
        androidx.compose.ui.text.input.OffsetMapping.Identity,
    )
}

private fun McpServerConfig.withPool(pool: McpKeyPoolConfig): McpServerConfig = clone(commonOptions = commonOptions.copy(keyPool = pool))

private fun keyStatusLabel(key: McpApiKey, runtime: McpApiKeyRuntime, now: Long): String = if (!key.enabled) "已停用" else when (runtime.effectiveStatus(now)) {
    McpApiKeyStatus.UNCHECKED -> "未检查"
    McpApiKeyStatus.AVAILABLE -> "可用"
    McpApiKeyStatus.COOLING -> "冷却中"
    McpApiKeyStatus.INVALID -> "已失效"
    McpApiKeyStatus.QUOTA -> "额度用尽"
    McpApiKeyStatus.INCOMPATIBLE -> "不兼容"
}

private fun previewNextKey(config: McpServerConfig, runtime: Map<kotlin.uuid.Uuid, McpApiKeyRuntime>, lastId: kotlin.uuid.Uuid?, now: Long): McpApiKey? {
    val pool = config.commonOptions.keyPool ?: return null
    if (pool.keys.isEmpty()) return null
    val start = if (pool.mode == McpKeyRotationMode.ROUND_ROBIN) (pool.keys.indexOfFirst { it.id == lastId } + 1) % pool.keys.size else 0
    return pool.keys.indices.map { pool.keys[(start + it) % pool.keys.size] }.firstOrNull { it.enabled && runtime[it.id]?.canUse(now) == true }
}

@Composable
private fun keyClock(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); now = System.currentTimeMillis() } }
    return now
}
