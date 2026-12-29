package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileSort
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.rikkahub.utils.fileSizeToString
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WorkspaceBrowser(
    state: WorkspaceDetailState,
    vm: WorkspaceDetailVM,
    onOpen: (WorkspaceFileEntry) -> Unit,
    onExport: (List<WorkspaceFileEntry>) -> Unit,
    onShare: (WorkspaceFileEntry) -> Unit,
    onAskAi: (WorkspaceFileEntry) -> Unit,
    onImport: () -> Unit,
) {
    var createDirectory by remember { mutableStateOf<Boolean?>(null) }
    var renameTarget by remember { mutableStateOf<WorkspaceFileEntry?>(null) }
    var moveDialog by remember { mutableStateOf(false) }
    var deleteDialog by remember { mutableStateOf(false) }
    val editable = state.area == WorkspaceStorageArea.FILES
    val busy = state.operationBusy || state.importBusy
    val selecting = state.selected.isNotEmpty()
    val holder = rememberSaveableStateHolder()
    BackHandler(selecting && !busy) { vm.clearSelection() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = editable, onClick = { vm.selectArea(WorkspaceStorageArea.FILES) }, enabled = !busy, label = { Text("工作文件") })
            Spacer(Modifier.width(8.dp))
            FilterChip(selected = !editable, onClick = { vm.selectArea(WorkspaceStorageArea.LINUX) }, enabled = !busy, label = { Text("个人目录") })
            Spacer(Modifier.weight(1f))
            if (editable) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { expanded = true }, enabled = !busy) { Text("新建") }
                    DropdownMenu(expanded, { expanded = false }) {
                        DropdownMenuItem(text = { Text("文件") }, onClick = { expanded = false; createDirectory = false })
                        DropdownMenuItem(text = { Text("文件夹") }, onClick = { expanded = false; createDirectory = true })
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { vm.navigateTo("") }, enabled = !busy) { Text(if (editable) "/workspace" else "个人目录") }
            var prefix = ""
            state.path.split('/').filter { it.isNotBlank() }.forEach { segment ->
                prefix = listOf(prefix, segment).filter { it.isNotBlank() }.joinToString("/")
                val target = prefix
                Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { vm.navigateTo(target) }, enabled = !busy) { Text(segment) }
            }
        }
        OutlinedTextField(
            value = state.query, onValueChange = vm::setQuery,
            placeholder = { Text("搜索当前目录及子目录的名称") }, singleLine = true, enabled = !busy,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            trailingIcon = { if (state.query.isNotEmpty()) TextButton(onClick = { vm.setQuery("") }) { Text("清除") } },
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (selecting) "已选 ${state.selected.size} 项" else "${state.totalEntries} 项", style = MaterialTheme.typography.labelMedium)
            if (selecting) {
                val selectedEntries = state.entries.filter { it.path in state.selected }
                TextButton(
                    onClick = { onExport(selectedEntries) },
                    enabled = !busy && selectedEntries.isNotEmpty(),
                ) { Text("导出") }
                if (editable) TextButton(onClick = { moveDialog = true }, enabled = !busy) { Text("移动") }
                TextButton(onClick = { deleteDialog = true }, enabled = !busy) { Text("删除", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = vm::clearSelection, enabled = !busy) { Text("取消") }
            } else {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { expanded = true }) { Text(state.sort.label()) }
                    DropdownMenu(expanded, { expanded = false }) {
                        WorkspaceFileSort.entries.forEach { sort ->
                            DropdownMenuItem(text = { Text(sort.label()) }, onClick = { expanded = false; vm.setSort(sort) })
                        }
                    }
                }
            }
        }
        if (state.loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.importBusy) Text("正在导入 · 已处理 ${state.importCount} 项\n${state.importPath}", modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, maxLines = 3)
        state.notice?.let { notice ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(notice, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = vm::dismissNotice) { Text("关闭") }
            }
        }
        state.error?.let { error ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(error, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = vm::retryFiles) { Text("重试") }
            }
        }
        holder.SaveableStateProvider("${state.area}:${state.path}") {
            val scroll = rememberLazyListState()
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(bottom = 24.dp)) {
                if (!state.loading && state.entries.isEmpty() && state.error == null) item {
                    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(HugeIcons.Folder01, null, Modifier.size(40.dp))
                        Text(if (state.query.isBlank()) "文件夹为空" else "没有匹配的文件")
                        if (state.query.isBlank()) Button(onClick = onImport, enabled = !busy) { Text("导入文件") }
                    }
                }
                items(state.entries, key = { it.path }) { entry ->
                    var menu by remember { mutableStateOf(false) }
                    ListItem(
                        headlineContent = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            val date = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(entry.updatedAt))
                            Column {
                                if (state.query.isNotEmpty()) {
                                    val parent = entry.path.substringBeforeLast('/', "").removePrefix(state.path).trimStart('/')
                                    if (parent.isNotEmpty()) Text(parent, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Text((if (entry.isDirectory) "文件夹" else entry.sizeBytes.fileSizeToString()) + " · " + date, maxLines = 1)
                            }
                        },
                        leadingContent = {
                            if (selecting) Checkbox(entry.path in state.selected, { vm.toggleSelection(entry) }, enabled = !busy)
                            else Icon(if (entry.isDirectory) HugeIcons.Folder01 else HugeIcons.File02, null)
                        },
                        trailingContent = {
                            Box {
                                IconButton(onClick = { menu = true }, enabled = !busy) { Icon(HugeIcons.MoreVertical, "文件操作") }
                                DropdownMenu(menu, { menu = false }) {
                                    DropdownMenuItem(text = { Text("选择") }, onClick = { menu = false; vm.toggleSelection(entry) })
                                    if (editable) {
                                        DropdownMenuItem(text = { Text("重命名") }, onClick = { menu = false; renameTarget = entry })
                                        DropdownMenuItem(text = { Text("移动") }, onClick = { menu = false; vm.clearSelection(); vm.toggleSelection(entry); moveDialog = true })
                                        DropdownMenuItem(text = { Text("让 AI 处理") }, onClick = { menu = false; onAskAi(entry) })
                                    }
                                    DropdownMenuItem(text = { Text("导出") }, onClick = { menu = false; onExport(listOf(entry)) })
                                    if (!entry.isDirectory) {
                                        DropdownMenuItem(text = { Text("分享") }, onClick = { menu = false; onShare(entry) })
                                    }
                                    DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; vm.clearSelection(); vm.toggleSelection(entry); deleteDialog = true })
                                }
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = if (entry.path in state.selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface),
                        modifier = Modifier.combinedClickable(enabled = !busy, onClick = { if (selecting) vm.toggleSelection(entry) else onOpen(entry) }, onLongClick = { vm.toggleSelection(entry) }),
                    )
                    HorizontalDivider(Modifier.padding(start = 56.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                }
                if (state.entries.size < state.totalEntries) item {
                    TextButton(onClick = vm::loadMore, enabled = !state.loading, modifier = Modifier.fillMaxWidth()) { Text("加载更多（${state.entries.size}/${state.totalEntries}）") }
                }
            }
        }
    }
    createDirectory?.let { directory ->
        WorkspaceNameDialog(if (directory) "新建文件夹" else "新建文件", "", { createDirectory = null }, busy, state.error) { name ->
            vm.createEntry(name, directory) { createDirectory = null }
        }
    }
    renameTarget?.let { entry -> WorkspaceNameDialog("重命名", entry.name, { renameTarget = null }, busy, state.error) { name -> vm.rename(entry, name) { renameTarget = null } } }
    if (moveDialog) me.rerere.rikkahub.ui.components.ai.WorkspaceCwdPickerSheet(
        workspaceId = state.workspace?.id ?: "", currentCwd = "/workspace/${state.path}",
        onSelectCwd = { directory -> vm.moveSelected(directory.orEmpty().removePrefix("/workspace").trimStart('/')); moveDialog = false },
        onDismiss = { moveDialog = false }, title = "移动到文件夹", confirmLabel = "移动到此处", allowReset = false,
        excludedPaths = state.entries.filter { it.isDirectory && it.path in state.selected }.map { it.path }.toSet(),
    )
    if (deleteDialog) AlertDialog(
        onDismissRequest = { deleteDialog = false }, title = { Text("删除 ${state.selected.size} 项？") },
        text = { Text("所选文件夹及其内容将一并删除。") },
        confirmButton = { TextButton(onClick = { deleteDialog = false; vm.deleteSelected() }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { deleteDialog = false }) { Text("取消") } },
    )
}

@Composable
internal fun WorkspaceNameDialog(title: String, initial: String, onDismiss: () -> Unit, busy: Boolean = false, error: String? = null, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val valid = name.trim().let { it.isNotEmpty() && it != "." && it != ".." && it.none { c -> c == '/' || c == '\\' || c == '\u0000' } }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text(title) },
        text = { OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, enabled = !busy, singleLine = true, isError = error != null || (name.isNotEmpty() && !valid), supportingText = if (error != null) ({ Text(error) }) else null) },
        confirmButton = { TextButton(onClick = { onConfirm(name.trim()) }, enabled = valid && !busy) { Text(if (busy) "处理中…" else "确定") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } })
}

private fun WorkspaceFileSort.label() = when (this) {
    WorkspaceFileSort.NAME -> "名称排序"
    WorkspaceFileSort.MODIFIED -> "最近修改"
    WorkspaceFileSort.SIZE -> "文件大小"
}
