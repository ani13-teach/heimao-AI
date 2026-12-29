package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.DiffView
import me.rerere.rikkahub.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.compose.koinInject
import java.io.File

@Composable
fun WorkspaceFileEditorPage(id: String, area: WorkspaceStorageArea, path: String) {
    val repository = koinInject<WorkspaceRepository>()
    val vm: WorkspaceEditorVM = viewModel(key = "$id:$area:$path", factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = WorkspaceEditorVM(repository, id, area, path) as T
    })
    val state by vm.state.collectAsStateWithLifecycle()
    val nav = LocalNavController.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var leaveDialog by remember { mutableStateOf(false) }
    var preview by rememberSaveable { mutableStateOf(path.substringAfterLast('.').lowercase() in setOf("md", "markdown", "csv", "tsv", "html", "htm")) }
    var search by rememberSaveable { mutableStateOf("") }
    var exportBusy by remember { mutableStateOf(false) }
    val extension = path.substringAfterLast('.').lowercase()
    val canEdit = !state.paged && state.original != null
    val leave = { if (state.dirty || state.saving) leaveDialog = true else nav.popBackStack() }
    BackHandler(state.dirty || state.saving) { leaveDialog = true }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri != null) scope.launch {
            exportBusy = true
            try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri) ?: error("无法写入所选位置")
                    output.use { repository.exportFile(id, area, path, it) }
                }
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: Exception) { vm.reportError(error.message ?: "导出失败") }
            finally { exportBusy = false }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Column {
                    Text(path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(when { state.loading -> "读取中…"; state.error != null && state.original == null && state.text.isEmpty() -> "读取失败"; state.saving -> "保存中…"; state.dirty -> "未保存"; state.saved -> "已保存"; state.paged -> "分页阅读"; else -> "已载入" }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } },
                navigationIcon = { BackButton(onClick = leave) },
                actions = {
                    if (canEdit) TextButton(onClick = { vm.save() }, enabled = state.dirty && !state.saving) { Text("保存") }
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("更多") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text("导出") }, enabled = !exportBusy, onClick = { menu = false; export.launch(path.substringAfterLast('/')) })
                            DropdownMenuItem(text = { Text("分享已保存文件") }, enabled = !exportBusy, onClick = {
                                menu = false
                                scope.launch {
                                    exportBusy = true
                                    try {
                                        val file = withContext(Dispatchers.IO) {
                                            val directory = File(context.cacheDir, "workspace_share/${java.util.UUID.randomUUID()}").apply { mkdirs() }
                                            File(directory, path.substringAfterLast('/'))
                                        }
                                        file.outputStream().use { repository.exportFile(id, area, path, it) }
                                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "*/*"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, null))
                                    } catch (error: kotlinx.coroutines.CancellationException) { throw error }
                                    catch (error: Exception) { vm.reportError(error.message ?: "分享失败") }
                                    finally { exportBusy = false }
                                }
                            })
                        }
                    }
                }, colors = CustomColors.topBarColors,
            )
        }, containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (state.loading || exportBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { message -> Row(Modifier.padding(16.dp)) {
                Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = if (state.original == null) vm::load else vm::clearError) { Text(if (state.original == null) "重试" else "关闭") }
            } }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = preview, onClick = { preview = true }, label = { Text("阅读") })
                FilterChip(selected = !preview, onClick = { preview = false }, label = { Text(if (canEdit) "编辑" else "原文") })
                if (state.paged) Text("第 ${state.previousOffsets.size + 1} 页", Modifier.padding(12.dp), style = MaterialTheme.typography.labelMedium)
            }
            if (!preview || extension !in setOf("md", "markdown", "csv", "tsv", "html", "htm")) {
                OutlinedTextField(search, { search = it }, placeholder = { Text(if (state.paged) "查找本页" else "查找内容") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    supportingText = if (search.isNotBlank()) ({ Text("${Regex(Regex.escape(search), RegexOption.IGNORE_CASE).findAll(state.text).count()} 处匹配") }) else null)
            }
            when {
                preview && extension in setOf("md", "markdown") -> SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) { MarkdownBlock(state.text) }
                preview && extension in setOf("csv", "tsv") && !state.paged -> {
                    val rows = remember(state.text, extension) { parseWorkspaceCsv(state.text, if (extension == "tsv") '\t' else ',') }
                    Box(Modifier.weight(1f).fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        LazyColumn {
                            itemsIndexed(rows) { index, cells ->
                                Row {
                                    cells.forEach { cell ->
                                        Surface(color = if (index == 0) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                                            SelectionContainer { Text(cell, Modifier.width(160.dp).padding(12.dp), style = MaterialTheme.typography.bodySmall) }
                                        }
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
                preview && extension in setOf("html", "htm") -> {
                    val webViewState = rememberWebViewState(
                        data = state.text,
                        baseUrl = WEB_VIEW_BASE_URL,
                        mimeType = "text/html",
                        encoding = "UTF-8",
                        settings = {
                            javaScriptEnabled = false
                            blockNetworkLoads = true
                            allowFileAccess = false
                            allowContentAccess = false
                        },
                    ).apply { javaScriptEnabled = false }
                    WebView(webViewState, Modifier.weight(1f).fillMaxWidth())
                }
                preview -> {
                    val lines = remember(state.text, search) { state.text.lineSequence().withIndex().filter { search.isBlank() || it.value.contains(search, true) }.toList() }
                    SelectionContainer(Modifier.weight(1f)) {
                        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
                            itemsIndexed(lines) { _, line ->
                                Row(Modifier.fillMaxWidth()) {
                                    Text("${line.index + 1}", Modifier.width(48.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                    me.rerere.highlight.CodeHighlightText(code = line.value, language = extension, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
                else -> OutlinedTextField(
                    value = state.text, onValueChange = vm::edit, readOnly = !canEdit || state.saving,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(12.dp), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                )
            }
            if (state.paged) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { vm.changePage(false) }, enabled = state.previousOffsets.isNotEmpty() && !state.loading) { Text("上一页") }
                TextButton(onClick = { vm.changePage(true) }, enabled = state.hasMore && !state.loading) { Text("下一页") }
            }
        }
    }
    if (leaveDialog) AlertDialog(onDismissRequest = { if (!state.saving) leaveDialog = false }, title = { Text("保存修改？") },
        text = { Text(if (state.saving) "正在保存，请稍候。" else "此文件还有未保存的修改。") },
        confirmButton = { TextButton(enabled = !state.saving, onClick = { leaveDialog = false; if (state.dirty) vm.save { nav.popBackStack() } else nav.popBackStack() }) { Text("保存并离开") } },
        dismissButton = { Row {
            TextButton(enabled = !state.saving, onClick = { leaveDialog = false; nav.popBackStack() }) { Text("放弃修改") }
            TextButton(enabled = !state.saving, onClick = { leaveDialog = false }) { Text("继续编辑") }
        } })
    state.conflict?.let { external -> AlertDialog(
        onDismissRequest = vm::dismissConflict, title = { Text("文件已被其他操作修改") },
        text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            Text("下方比较磁盘文件与当前草稿。保留草稿后，可继续编辑并重新保存。")
            val diff = remember(external.text, state.text) { generateUnifiedDiff(external.text, state.text, path) }
            DiffView(diff = diff.orEmpty(), modifier = Modifier.fillMaxWidth())
        } },
        confirmButton = { TextButton(onClick = vm::keepDraftAfterComparison) { Text("保留草稿") } },
        dismissButton = { Row { TextButton(onClick = vm::acceptExternal) { Text("载入磁盘文件") }; TextButton(onClick = vm::dismissConflict) { Text("返回编辑") } } },
    ) }
    if (state.conflictMissing) AlertDialog(onDismissRequest = vm::dismissConflict, title = { Text("原文件已变化") }, text = { Text("文件已被删除、移动或超出编辑大小。草稿仍保留，请复制内容后另存。") },
        confirmButton = { TextButton(onClick = vm::dismissConflict) { Text("返回草稿") } })
}
