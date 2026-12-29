package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ai.WorkspaceCwdPickerSheet
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun WorkspaceTerminalPage(id: String, initialCwd: String = "") {
    val vm: WorkspaceDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val state by vm.state.collectAsStateWithLifecycle()
    val terminal by vm.terminalState.collectAsStateWithLifecycle()
    val nav = LocalNavController.current
    val scroll = rememberLazyListState()
    val ready = state.workspace?.shellStatus == WorkspaceShellStatus.READY.name
    var leaveDialog by remember { mutableStateOf(false) }
    var cwdDialog by remember { mutableStateOf(false) }
    var helpDialog by remember { mutableStateOf(false) }
    var elapsed by remember { mutableLongStateOf(0L) }
    val leave = { if (terminal.running) leaveDialog = true else nav.popBackStack() }
    BackHandler(terminal.running) { leaveDialog = true }
    LaunchedEffect(id, initialCwd) { vm.setTerminalCwd(initialCwd) }
    val activity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(vm, activity) { onDispose { if (activity?.isChangingConfigurations != true) vm.cancelTerminalCommand() } }
    LaunchedEffect(terminal.running, terminal.startedAt) {
        while (terminal.running) { elapsed = (System.currentTimeMillis() - terminal.startedAt) / 1000; delay(1000) }
    }
    LaunchedEffect(terminal.history.size) { if (terminal.history.isNotEmpty()) scroll.animateScrollToItem(terminal.history.lastIndex) }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = { TopAppBar(title = { Text(state.workspace?.name ?: "命令执行", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }, navigationIcon = { BackButton(onClick = leave) },
            actions = {
                TextButton(onClick = { helpDialog = true }) { Text("命令帮助") }
                TextButton(onClick = vm::clearTerminal, enabled = !terminal.running) { Text("清空") }
            }, colors = CustomColors.topBarColors) },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { cwdDialog = true }, enabled = !terminal.running) { Text("目录：/workspace${if (terminal.cwd.isBlank()) "" else "/${terminal.cwd}"}", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
            LazyColumn(state = scroll, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (terminal.history.isEmpty()) item { Text("输入命令，或从命令帮助中选择示例。", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(terminal.history) { entry ->
                    when (entry) {
                        is WorkspaceTerminalEntry.Command -> Column {
                            SelectionContainer { Text("$ " + entry.command, fontFamily = FontFamily.Monospace) }
                            TextButton(onClick = { vm.updateTerminalInput(entry.command) }, enabled = !terminal.running, contentPadding = PaddingValues(0.dp)) { Text("再次使用") }
                        }
                        is WorkspaceTerminalEntry.Error -> SelectionContainer { Text(entry.message, color = MaterialTheme.colorScheme.error, fontFamily = FontFamily.Monospace) }
                        is WorkspaceTerminalEntry.Result -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SelectionContainer { Column {
                                if (entry.result.stdout.isNotEmpty()) Text(entry.result.stdout, fontFamily = FontFamily.Monospace)
                                if (entry.result.stderr.isNotEmpty()) Text(entry.result.stderr, color = MaterialTheme.colorScheme.error, fontFamily = FontFamily.Monospace)
                            } }
                            Text("退出码：${entry.result.exitCode}" + if (entry.result.timedOut) " · 超时" else "", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            if (entry.result.truncated || !entry.result.outputComplete) Text("此处显示部分输出", style = MaterialTheme.typography.bodySmall)
                            if (entry.result.terminationPending) Text("执行进程仍在退出，工作区暂时被占用。", color = MaterialTheme.colorScheme.error)
                            listOfNotNull(entry.result.stdoutPath, entry.result.stderrPath).distinct().forEach { path ->
                                val relative = workspaceResultPath(path)
                                if (relative != null) TextButton(onClick = { nav.navigate(Screen.WorkspaceFileEditor(id, "FILES", relative)) }) { Text("查看完整日志：${relative.substringAfterLast('/')}") }
                            }
                            entry.result.generatedFiles.forEach { path ->
                                val relative = workspaceResultPath(path)
                                if (relative != null) TextButton(onClick = { nav.navigate(Screen.WorkspaceDetail(id, relative.substringBeforeLast('/', ""))) }) { Text("生成文件：${relative.substringAfterLast('/')}") }
                            }
                            if (entry.result.fileListTruncated) TextButton(onClick = { nav.navigate(Screen.WorkspaceDetail(id, terminal.cwd)) }) { Text("查看其他生成文件") }
                        }
                    }
                }
            }
            if (terminal.running) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("执行中 · ${elapsed} 秒 · 完成后显示输出", style = MaterialTheme.typography.bodySmall)
            }
            if (!ready) Text("工作区未就绪，请返回工作区检查状态。", color = MaterialTheme.colorScheme.error)
            OutlinedTextField(value = terminal.input, onValueChange = vm::updateTerminalInput, enabled = ready && !terminal.running,
                label = { Text("命令") }, modifier = Modifier.fillMaxWidth(), maxLines = 4,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.End) {
                if (terminal.running) Button(onClick = vm::cancelTerminalCommand) { Text("取消执行") }
                else Button(enabled = ready && terminal.input.isNotBlank(), onClick = { vm.executeTerminalCommand(terminal.input) }) { Text("执行") }
            }
        }
    }
    if (cwdDialog) WorkspaceCwdPickerSheet(id, "/workspace/${terminal.cwd}", { vm.setTerminalCwd(it.orEmpty()); cwdDialog = false }, { cwdDialog = false })
    if (leaveDialog) AlertDialog(onDismissRequest = { leaveDialog = false }, title = { Text("命令正在执行") }, text = { Text("离开此页面会取消当前命令。") },
        confirmButton = { TextButton(onClick = { vm.cancelTerminalCommand(); leaveDialog = false; nav.popBackStack() }) { Text("取消并离开") } },
        dismissButton = { TextButton(onClick = { leaveDialog = false }) { Text("继续等待") } })
    if (helpDialog) AlertDialog(onDismissRequest = { helpDialog = false }, title = { Text("命令帮助") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("支持内置文件与文本命令、Python、管道和重定向。每次执行使用上方目录。")
            listOf("pwd", "ls", "python --version").forEach { example -> TextButton(onClick = { vm.updateTerminalInput(example); helpDialog = false }) { Text(example) } }
            Text("需要多步操作时，用 && 连接。可在聊天中让 AI 查询工作区能力并生成命令。", style = MaterialTheme.typography.bodySmall)
        } }, confirmButton = { TextButton(onClick = { helpDialog = false }) { Text("关闭") } })
}

internal fun workspaceResultPath(path: String): String? {
    val relative = when { path.startsWith("/workspace/") -> path.removePrefix("/workspace/"); !path.startsWith('/') -> path; else -> return null }
    return relative.takeIf { it.isNotBlank() && it.split('/').none { part -> part == ".." } }
}
