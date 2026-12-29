package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Bash
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Share08
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.redactWorkspaceUrl
import me.rerere.rikkahub.utils.toLocalDateTime
import me.rerere.rikkahub.data.repository.WorkspaceStorageUsage
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.utils.plus
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import java.time.Instant
import java.util.concurrent.TimeUnit

@Composable
fun WorkspaceDetailPage(id: String, initialPath: String = "", conversationId: String? = null) {
    val navController = LocalNavController.current
    val vm: WorkspaceDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val state by vm.state.collectAsStateWithLifecycle()
    val pagerState = rememberPagerState(initialPage = 1) { 2 }
    val scope = rememberCoroutineScope()
    var deleteTarget by remember { mutableStateOf<WorkspaceFileEntry?>(null) }
    var previewImageUri by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    var askTarget by remember { mutableStateOf<WorkspaceFileEntry?>(null) }
    androidx.compose.runtime.LaunchedEffect(id, initialPath) { if (initialPath.isNotBlank()) vm.navigateTo(initialPath) }
    androidx.lifecycle.compose.LifecycleResumeEffect(vm) {
        vm.watchDirectory()
        vm.refresh()
        onPauseOrDispose { vm.stopWatching() }
    }
    androidx.compose.runtime.LaunchedEffect(pagerState.currentPage) { if (pagerState.currentPage == 0) vm.refreshStorageStats() }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        vm.addImportFiles(context.contentResolver, uris)
    }
    var importMenuExpanded by remember { mutableStateOf(false) }
    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) vm.importDirectory(context.contentResolver, uri)
    }
    var pendingExport by rememberSaveable(id) { mutableStateOf<List<String>?>(null) }
    fun completeExport(uri: android.net.Uri?, zip: Boolean) {
        val request = pendingExport.also { pendingExport = null } ?: return
        if (uri != null) {
            vm.export(context.contentResolver, uri, WorkspaceStorageArea.valueOf(request.first()), request.drop(1), zip)
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        completeExport(uri, zip = false)
    }
    val zipExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        completeExport(uri, zip = true)
    }

    BackHandler(enabled = pagerState.currentPage == 1 && state.path.isNotBlank()) {
        vm.goUp()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = state.workspace?.name ?: stringResource(R.string.workspace_detail_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { BackButton(onClick = { if (pagerState.currentPage == 1 && state.path.isNotBlank()) vm.goUp() else navController.popBackStack() }) },
                actions = {
                    if (pagerState.currentPage == 1) {
                        Box {
                            IconButton(
                                onClick = { importMenuExpanded = true },
                                enabled = !state.importBusy && !state.operationBusy,
                            ) {
                                Icon(HugeIcons.FileImport, contentDescription = "导入")
                            }
                            DropdownMenu(
                                expanded = importMenuExpanded,
                                onDismissRequest = { importMenuExpanded = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.workspace_detail_import_file)) },
                                    leadingIcon = { Icon(HugeIcons.File02, contentDescription = null) },
                                    onClick = {
                                        importMenuExpanded = false
                                        vm.beginFileImport()
                                        filePicker.launch(arrayOf("*/*"))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("导入文件夹") },
                                    leadingIcon = { Icon(HugeIcons.Folder01, contentDescription = null) },
                                    onClick = {
                                        importMenuExpanded = false
                                        folderPicker.launch(null)
                                    },
                                )
                            }
                        }
                    }
                    IconButton(onClick = { vm.refresh() }) {
                        Icon(HugeIcons.Refresh01, contentDescription = "刷新文件")
                    }
                    if (state.workspace?.shellStatus != WorkspaceShellStatus.DISABLED.name) {
                        IconButton(onClick = { navController.navigate(Screen.WorkspaceTerminal(id, if (state.area == WorkspaceStorageArea.FILES) state.path else "")) }) {
                            Icon(HugeIcons.ComputerTerminal01, contentDescription = null)
                        }
                    }
                },
                colors = CustomColors.topBarColors,
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = pagerState.currentPage == 0,
                    label = { Text("管理") },
                    icon = { Icon(HugeIcons.Settings03, contentDescription = null) },
                    onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                )
                NavigationBarItem(
                    selected = pagerState.currentPage == 1,
                    label = { Text(stringResource(R.string.workspace_detail_tab_files)) },
                    icon = { Icon(HugeIcons.File02, contentDescription = null) },
                    onClick = { scope.launch { pagerState.animateScrollToPage(1) } },
                )
            }
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize(),
        ) { page ->
            when (page) {
                0 -> WorkspaceBasicPage(
                    workspace = state.workspace,
                    storageStats = state.storageStats,
                )

                1 -> WorkspaceBrowser(
                    state = state,
                    vm = vm,
                    onAskAi = { askTarget = it },
                    onImport = { importMenuExpanded = true },
                    onOpen = { entry ->
                        when {
                            entry.isDirectory -> vm.open(entry)

                            else -> when (entry.detectFileType()) {
                                WorkspaceFileType.TEXT -> navController.navigate(
                                    Screen.WorkspaceFileEditor(id, state.area.name, entry.path)
                                )

                                WorkspaceFileType.IMAGE -> vm.exportToCacheFile(entry, context.cacheDir) { file ->
                                    // 传绝对路径 (而非 content:// URI): Coil 可直接加载,
                                    // 预览弹窗的保存按钮 saveMessageImage 只认 "/" 开头路径, content URI 会报错
                                    previewImageUri = file.absolutePath
                                }

                                WorkspaceFileType.OTHER -> vm.exportToCacheFile(entry, context.cacheDir) { file ->
                                    val uri = FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        file,
                                    )
                                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                                        file.extension.lowercase()
                                    ) ?: "*/*"
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(uri, mime)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    runCatching {
                                        context.startActivity(Intent.createChooser(intent, null))
                                    }.onFailure { vm.reportError("没有可打开此文件的应用，请导出后查看") }
                                }
                            }
                        }
                    },
                    onExport = { entries ->
                        if (entries.isNotEmpty() && pendingExport == null) {
                            val single = entries.singleOrNull()
                            pendingExport = listOf(state.area.name) + entries.map { it.path }
                            try {
                                if (single != null && !single.isDirectory) {
                                    exportLauncher.launch(single.name)
                                } else {
                                    zipExportLauncher.launch(single?.let { "${it.name}.zip" } ?: "工作区文件.zip")
                                }
                            } catch (error: Exception) {
                                pendingExport = null
                                vm.reportError("无法打开保存窗口：${error.localizedMessage.orEmpty()}")
                            }
                        }
                    },
                    onShare = { entry ->
                        vm.exportToCacheFile(entry, context.cacheDir) { file ->
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                file,
                            )
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "application/octet-stream"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { context.startActivity(Intent.createChooser(intent, null)) }
                                .onFailure { vm.reportError("分享失败：${it.message}") }
                        }
                    },
                )
            }
        }
    }

    state.fileImport?.let { draft ->
        WorkspaceFileImportDialog(
            draft = draft,
            busy = state.importBusy,
            importedCount = state.importCount,
            importingName = state.importPath,
            onAdd = { filePicker.launch(arrayOf("*/*")) },
            onRemove = vm::removeImportFile,
            onConfirm = { vm.importFiles(context.contentResolver) },
            onDismiss = vm::dismissFileImport,
        )
    }

    askTarget?.let { entry -> WorkspaceAskAiDialog(id, conversationId, entry.path, onDismiss = { askTarget = null }) }

    previewImageUri?.let { uri ->
        ImagePreviewDialog(
            images = listOf(uri),
            onDismissRequest = { previewImageUri = null },
        )
    }

    deleteTarget?.let { entry ->
        RikkaConfirmDialog(
            show = true,
            title = if (entry.isDirectory) stringResource(R.string.workspace_detail_delete_directory) else stringResource(R.string.workspace_detail_delete_file),
            confirmText = stringResource(R.string.common_delete),
            dismissText = stringResource(R.string.common_cancel),
            onConfirm = {
                vm.delete(entry)
                deleteTarget = null
            },
            onDismiss = { deleteTarget = null },
        ) {
            Text(stringResource(R.string.workspace_detail_will_delete, entry.path))
        }
    }
}

@Composable
private fun WorkspaceBasicPage(
    workspace: WorkspaceEntity?,
    storageStats: WorkspaceStorageUsage?,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CustomColors.cardColorsOnSurfaceContainer,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.workspace_detail_workspace_info),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    WorkspaceInfoRow(stringResource(R.string.workspace_detail_name), workspace?.name ?: stringResource(R.string.workspace_detail_loading))
                    WorkspaceInfoRow(stringResource(R.string.workspace_detail_shell_status), workspace?.shellStatus?.toShellStatusLabel() ?: "-")
                }
            }
        }

        item {
            WorkspaceStorageCard(storageStats)
        }
    }
}

@Composable
private fun WorkspaceStorageCard(stats: WorkspaceStorageUsage?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.workspace_detail_storage_title),
                style = MaterialTheme.typography.titleMedium,
            )
            if (stats == null) {
                Text(stringResource(R.string.workspace_detail_loading))
            } else {
                WorkspaceInfoRow(
                    stringResource(R.string.workspace_detail_storage_files),
                    stats.filesBytes.fileSizeToString(),
                )
                WorkspaceInfoRow(
                    stringResource(R.string.workspace_detail_storage_runtime),
                    stats.runtimeBytes.fileSizeToString(),
                )
                WorkspaceInfoRow(
                    stringResource(R.string.workspace_detail_storage_shell_timeout),
                    pluralStringResource(
                        R.plurals.workspace_detail_storage_seconds,
                        TimeUnit.MILLISECONDS.toSeconds(me.rerere.workspace.WorkspaceManager.MAX_COMMAND_TIMEOUT_MS).toInt(),
                        TimeUnit.MILLISECONDS.toSeconds(me.rerere.workspace.WorkspaceManager.MAX_COMMAND_TIMEOUT_MS),
                    ),
                )
            }
        }
    }
}

@Composable
private fun WorkspaceRuntimeMetadataCard(
    metadata: me.rerere.rikkahub.data.model.WorkspaceRuntimeMetadata?,
) {
    val source = metadata?.sourceUrl?.let(::redactWorkspaceUrl).orEmpty().ifBlank { "-" }
    val digest = metadata?.archiveSha256.orEmpty().ifBlank { "-" }
    val archiveSize = metadata?.archiveSize?.takeIf { it > 0 }?.fileSizeToString() ?: "-"
    val architecture = listOfNotNull(
        metadata?.expectedArchitecture?.takeIf { it.isNotBlank() }?.let { "expected=$it" },
        metadata?.detectedArchitecture?.takeIf { it.isNotBlank() }?.let { "detected=$it" },
    ).joinToString(" / ").ifBlank { "-" }
    val supportedAbis = metadata?.supportedAbis.orEmpty().joinToString(", ").ifBlank { "-" }
    val distro = listOfNotNull(
        metadata?.distroId?.takeIf { it.isNotBlank() },
        metadata?.distroVersion?.takeIf { it.isNotBlank() },
    ).joinToString(" ").ifBlank { "-" }
    val installedAt = metadata?.installedAt
        ?.let { Instant.ofEpochMilli(it).toLocalDateTime() }
        ?: "-"
    val tools = metadata?.toolVersions
        ?.toSortedMap()
        ?.entries
        ?.joinToString(" · ") { "${it.key} ${it.value}" }
        ?.ifBlank { "-" }
        ?: "-"
    val warnings = metadata?.warnings.orEmpty().joinToString(" · ").ifBlank { "-" }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.workspace_detail_runtime_metadata),
                style = MaterialTheme.typography.titleMedium,
            )
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_source), source, maxLines = 2)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_digest), digest, maxLines = 2)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_archive_size), archiveSize)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_architecture), architecture)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_supported_abis), supportedAbis)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_distro), distro)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_installed_at), installedAt)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_tools), tools, maxLines = 3)
            WorkspaceInfoRow(stringResource(R.string.workspace_detail_runtime_warnings), warnings, maxLines = 3)
        }
    }
}

@Composable
internal fun WorkspaceInfoRow(
    label: String,
    value: String,
    maxLines: Int = 1,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(0.35f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            modifier = Modifier.weight(0.65f),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RootfsProgress(progress: RootfsInstallProgress) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val fraction = progress.totalBytes?.takeIf { it > 0 }?.let {
            (progress.bytesRead.toFloat() / it).coerceIn(0f, 1f)
        }
        if (fraction != null && progress.stage == RootfsInstallStage.DOWNLOADING) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            text = when (progress.stage) {
                RootfsInstallStage.DOWNLOADING -> {
                    val total = progress.totalBytes?.let { " / ${it.fileSizeToString()}" }.orEmpty()
                    stringResource(R.string.workspace_detail_downloading, progress.bytesRead.fileSizeToString(), total)
                }

                RootfsInstallStage.EXTRACTING -> {
                    val entry = progress.currentEntry?.let { " · $it" }.orEmpty()
                    pluralStringResource(
                        R.plurals.workspace_detail_extracting,
                        progress.entriesExtracted,
                        progress.entriesExtracted,
                        entry,
                    )
                }

                RootfsInstallStage.INSTALLED -> stringResource(R.string.workspace_detail_install_complete)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun InstallRootfsDialog(
    workspace: WorkspaceEntity,
    shared: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var url by rememberSaveable(workspace.id) { mutableStateOf(DEFAULT_ROOTFS_URL) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_detail_install_rootfs)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.workspace_detail_install_rootfs_desc, workspace.name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (shared) {
                    // 安装按共享自动分流: 共用对话框, 但必须说明影响全体引用者.
                    Text(
                        text = stringResource(R.string.workspace_shared_install_affects_all),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_detail_download_url)) },
                    maxLines = 5,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(url.trim()) },
                enabled = url.isNotBlank(),
            ) {
                Text(stringResource(R.string.common_install))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

@Composable
internal fun String.toShellStatusLabel(): String = when (this) {
    WorkspaceShellStatus.DISABLED.name -> stringResource(R.string.workspace_detail_shell_disabled)
    WorkspaceShellStatus.INSTALLING.name -> stringResource(R.string.workspace_detail_shell_installing)
    WorkspaceShellStatus.READY.name -> stringResource(R.string.workspace_detail_shell_ready)
    WorkspaceShellStatus.BROKEN.name -> stringResource(R.string.workspace_detail_shell_broken)
    else -> lowercase()
}

private const val DEFAULT_ROOTFS_URL =
    "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"
