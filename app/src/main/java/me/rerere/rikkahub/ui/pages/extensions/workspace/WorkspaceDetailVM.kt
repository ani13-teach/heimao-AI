package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import me.rerere.rikkahub.data.db.entity.WorkspaceAptPlanEntity
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.redactWorkspaceText
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.DocumentTreeImportSource
import me.rerere.rikkahub.data.repository.WorkspaceStorageUsage
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceStorageArea

/** python / git 探测: 名称 -> 命令, 供公共环境管理卡片显示. */
private val SHARED_TOOL_COMMANDS = listOf(
    "python3" to "python3 --version",
    "git" to "git --version",
)

class WorkspaceDetailVM(
    private val id: String,
    private val repository: WorkspaceRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(WorkspaceDetailState())
    val state = _state.asStateFlow()

    private var terminalJob: Job? = null
    private val _terminalState = MutableStateFlow(WorkspaceTerminalState())
    val terminalState = _terminalState.asStateFlow()

    private val _installProgress = MutableStateFlow<RootfsInstallProgress?>(null)
    val installProgress = _installProgress.asStateFlow()

    private val _installError = MutableStateFlow<String?>(null)
    val installError = _installError.asStateFlow()

    private var fileLoadJob: Job? = null
    private var directoryObserver: Job? = null
    private var fileGeneration = 0L
    private var statsJob: Job? = null
    private var importSelectionJob: Job? = null

    init {
        loadWorkspace()
        refresh()
        viewModelScope.launch {
            repository.listFlow().collect { workspaces -> _state.update { it.copy(workspace = workspaces.find { workspace -> workspace.id == id }) } }
        }
    }

    fun selectArea(area: WorkspaceStorageArea) { if (state.value.area != area) navigateTo("", area) }
    fun navigateTo(path: String, area: WorkspaceStorageArea = state.value.area) {
        stopWatching()
        _state.update { it.copy(area = area, path = path, entries = emptyList(), selected = emptySet(), query = "", error = null) }
        refresh()
        watchDirectory()
    }
    fun open(entry: WorkspaceFileEntry) { if (entry.isDirectory) navigateTo(entry.path) }
    fun goUp() { if (state.value.path.isNotBlank()) navigateTo(state.value.path.substringBeforeLast('/', "")) }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun watchDirectory() {
        if (directoryObserver?.isActive == true) return
        val location = state.value
        directoryObserver = viewModelScope.launch {
            try {
                repository.observeDirectory(id, location.area, location.path).debounce(250).collect { refresh() }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { reportError(error.message ?: "无法监听目录变化，请手动刷新") }
        }
    }
    fun stopWatching() { directoryObserver?.cancel(); directoryObserver = null }
    fun setQuery(query: String) { _state.update { it.copy(query = query, entries = emptyList(), selected = emptySet()) }; refresh() }
    fun setSort(sort: me.rerere.workspace.WorkspaceFileSort) { _state.update { it.copy(sort = sort) }; refresh() }
    fun toggleSelection(entry: WorkspaceFileEntry) {
        _state.update { it.copy(selected = toggleWorkspaceSelection(it.selected, entry.path)) }
    }
    fun clearSelection() { _state.update { it.copy(selected = emptySet()) } }
    fun refresh() { loadFiles(false) }
    fun retryFiles() { _state.update { it.copy(error = null) }; refresh() }
    fun loadMore() { if (!state.value.loading && state.value.entries.size < state.value.totalEntries) loadFiles(true) }
    private fun loadFiles(append: Boolean) {
        fileLoadJob?.cancel()
        val generation = ++fileGeneration
        val request = state.value
        val offset = if (append) request.entries.size else 0
        _state.update { it.copy(loading = true) }
        fileLoadJob = viewModelScope.launch {
            try {
                val entries = mutableListOf<WorkspaceFileEntry>()
                var nextOffset = offset
                var total: Int
                do {
                    val page = repository.browserPage(id, request.area, request.path, nextOffset, request.query, request.sort)
                    total = page.totalEntries
                    entries += page.entries
                    nextOffset += page.entries.size
                    if (page.entries.isEmpty()) break
                } while (!append && nextOffset < minOf(maxOf(request.entries.size, 100), total))
                if (generation == fileGeneration) _state.update {
                    val visible = if (append) it.entries + entries else entries
                    it.copy(entries = visible, totalEntries = total, loading = false,
                        selected = it.selected.intersect(visible.map { entry -> entry.path }.toSet()))
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (generation == fileGeneration) _state.update { it.copy(loading = false, error = error.message ?: "加载文件失败") } }
        }
    }
    fun dismissNotice() { _state.update { it.copy(notice = null) } }
    fun reportError(message: String) { _state.update { it.copy(error = message) } }
    private fun operate(success: String, onSuccess: () -> Unit = {}, action: suspend () -> Unit) {
        if (state.value.operationBusy || state.value.importBusy) return
        _state.update { it.copy(operationBusy = true, error = null, notice = null) }
        viewModelScope.launch {
            try { action(); _state.update { it.copy(selected = emptySet(), notice = success) }; onSuccess() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { reportError(error.message ?: "操作失败") }
            finally { _state.update { it.copy(operationBusy = false) }; refresh() }
        }
    }
    fun createEntry(name: String, directory: Boolean, onCreated: () -> Unit = {}) {
        val path = listOf(state.value.path, name).filter { it.isNotBlank() }.joinToString("/")
        operate("已创建：$name", onCreated) {
            if (directory) repository.createDirectory(id, path) else repository.writeText(id, path, "", overwrite = false)
        }
    }
    fun rename(entry: WorkspaceFileEntry, name: String, onRenamed: () -> Unit = {}) {
        val target = listOf(entry.path.substringBeforeLast('/', ""), name).filter { it.isNotBlank() }.joinToString("/")
        operate("已重命名：$name", onRenamed) { repository.moveFile(id, entry.path, target, overwrite = false) }
    }
    fun moveSelected(directory: String) {
        val entries = state.value.entries.filter { it.path in state.value.selected }
        operate("已移动 ${entries.size} 项") {
            var completed = 0
            for (entry in entries) {
                try {
                    val target = listOf(directory, entry.name).filter { it.isNotBlank() }.joinToString("/")
                    repository.moveFile(id, entry.path, target, overwrite = false); completed++
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    error("已移动 $completed 项；${entry.name} 移动失败：${error.message}")
                }
            }
        }
    }
    fun delete(entry: WorkspaceFileEntry) { deleteEntries(listOf(entry)) }
    fun deleteSelected() { deleteEntries(state.value.entries.filter { it.path in state.value.selected }) }
    private fun deleteEntries(entries: List<WorkspaceFileEntry>) {
        val area = state.value.area
        operate("已删除 ${entries.size} 项") {
            var completed = 0
            for (entry in entries) {
                try { check(repository.deleteFile(id, area, entry.path, entry.isDirectory)) { "文件已被移动或删除" }; completed++ }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    error("已删除 $completed 项；${entry.name} 删除失败：${error.message}")
                }
            }
        }
    }
    fun beginFileImport() {
        val location = state.value
        if (location.importBusy || location.operationBusy || location.fileImport != null) return
        _state.update { it.copy(fileImport = WorkspaceFileImportDraft(location.area, location.path)) }
    }

    fun addImportFiles(resolver: ContentResolver, uris: List<Uri>) {
        val draft = state.value.fileImport ?: return
        if (uris.isEmpty() || draft.loading || state.value.importBusy) return
        val additions = uris.distinct().filter { uri -> draft.files.none { it.uri == uri } }
        if (additions.isEmpty()) return
        _state.update { it.copy(fileImport = draft.copy(loading = true, error = null)) }
        importSelectionJob = viewModelScope.launch {
            try {
                val files = withContext(Dispatchers.IO) {
                    additions.map { uri ->
                        val name = runCatching {
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                                if (cursor.moveToFirst()) cursor.getString(0) else null
                            }
                        }.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                            ?: "imported_file"
                        WorkspaceImportFile(uri, name)
                    }
                }
                _state.update { current ->
                    current.copy(fileImport = current.fileImport?.let { it.copy(files = it.files + files, loading = false) })
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _state.update { it.copy(fileImport = it.fileImport?.copy(loading = false, error = error.message ?: "读取文件失败")) }
            }
        }
    }

    fun removeImportFile(uri: Uri) {
        if (state.value.importBusy || state.value.fileImport?.loading == true) return
        _state.update { it.copy(fileImport = it.fileImport?.let { draft -> draft.copy(files = draft.files.filterNot { file -> file.uri == uri }) }) }
    }

    fun dismissFileImport() {
        if (state.value.importBusy) return
        importSelectionJob?.cancel()
        _state.update { it.copy(fileImport = null) }
    }

    fun importFiles(resolver: ContentResolver) {
        val destination = state.value.fileImport ?: return
        if (destination.files.isEmpty() || destination.loading || state.value.importBusy || state.value.operationBusy) return
        _state.update { it.copy(importBusy = true, importCount = 0, importPath = "", error = null, notice = null,
            fileImport = destination.copy(error = null)) }
        viewModelScope.launch {
            var completed = 0
            val failures = mutableListOf<String>()
            try {
                for (file in destination.files) {
                    _state.update { it.copy(importPath = file.name) }
                    try {
                        withContext(Dispatchers.IO) {
                            val input = resolver.openInputStream(file.uri) ?: error("无法打开文件")
                            input.use { repository.importFile(id, destination.area, destination.path, file.name, it) }
                        }
                        completed++
                        _state.update { it.copy(importCount = completed, fileImport = it.fileImport?.let { draft ->
                            draft.copy(files = draft.files.filterNot { pending -> pending.uri == file.uri })
                        }) }
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) { failures += "${file.name}：${error.message ?: "导入失败"}" }
                }
                _state.update { it.copy(
                    notice = "已导入 $completed 个文件",
                    fileImport = if (failures.isEmpty()) null else it.fileImport?.copy(
                        error = "${failures.size} 个文件导入失败\n${failures.first()}",
                    ),
                ) }
            } finally {
                _state.update { it.copy(importBusy = false) }
                refresh()
            }
        }
    }
    fun importDirectory(resolver: ContentResolver, treeUri: Uri) {
        if (state.value.importBusy || state.value.operationBusy) return
        val destination = state.value
        _state.update { it.copy(importBusy = true, importCount = 0, importPath = "", error = null) }
        viewModelScope.launch {
            try {
                val source = withContext(Dispatchers.IO) { DocumentTreeImportSource.fromTreeUri(resolver, treeUri) }
                val entry = repository.importDirectory(id, destination.area, destination.path, source) { path ->
                    _state.update { it.copy(importCount = it.importCount + 1, importPath = path) }
                }
                _state.update { it.copy(notice = "已导入：${entry.path}（${it.importCount} 项）") }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { reportError(error.message ?: "导入文件夹失败") }
            finally { _state.update { it.copy(importBusy = false) }; refresh() }
        }
    }

    fun export(resolver: ContentResolver, uri: Uri, area: WorkspaceStorageArea, paths: List<String>, zip: Boolean) {
        _state.update { it.copy(operationBusy = true, error = null, notice = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = resolver.openOutputStream(uri) ?: error("无法写入所选位置")
                    output.use {
                        if (zip) repository.exportZip(id, area, paths, it)
                        else repository.exportFile(id, area, paths.single(), it)
                    }
                }
                _state.update { it.copy(notice = "已导出 ${paths.size} 项") }
            } catch (error: Exception) {
                val removed = withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
                }
                if (error is CancellationException) throw error
                val detail = error.localizedMessage?.let { "：$it" }.orEmpty()
                val cleanup = if (removed) "" else "。保存位置可能留有未完成的文件"
                reportError("导出失败$detail$cleanup")
            } finally {
                _state.update { it.copy(operationBusy = false) }
            }
        }
    }

    /**
     * 把当前区域下的文件导出到 cacheDir 的临时文件, 完成后回调 [onReady].
     * 供分享 / 图片预览 / 交给系统应用打开等复用 (它们都需要一个 FileProvider 可访问的真实 File).
     */
    fun exportToCacheFile(entry: WorkspaceFileEntry, cacheDir: File, onReady: (File) -> Unit) {
        viewModelScope.launch {
            runCatching {
                val dir = File(cacheDir, "workspace_share/${java.util.UUID.randomUUID()}").apply { mkdirs() }
                val file = File(dir, entry.name)
                file.outputStream().use { output ->
                    repository.exportFile(
                        id = id,
                        area = state.value.area,
                        path = entry.path,
                        outputStream = output,
                    )
                }
                file
            }.onSuccess(onReady).onFailure { error ->
                _state.update { it.copy(error = error.message ?: "导出文件失败") }
            }
        }
    }

    fun setToolApproval(toolName: String, needsApproval: Boolean) {
        viewModelScope.launch {
            val workspace = state.value.workspace ?: return@launch
            repository.setToolApproval(workspace.id, toolName, needsApproval)
            loadWorkspace()
        }
    }

    fun installRootfs(url: String) {
        viewModelScope.launch {
            _installError.value = null
            val workspace = state.value.workspace ?: return@launch
            _installProgress.value = RootfsInstallProgress(stage = RootfsInstallStage.DOWNLOADING)
            try {
                repository.installRootfs(
                    id = workspace.id,
                    url = url,
                    onProgress = { progress ->
                        _installProgress.value = progress
                    },
                )
                loadWorkspace()
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                _installError.value = redactWorkspaceText(error.message ?: "Rootfs 安装失败")
            } finally {
                _installProgress.value = null
            }
        }
    }

    fun dismissInstallError() {
        _installError.value = null
    }

    /**
     * 公共 (shared) Linux 环境管理.
     *
     * 报告、占用、引用者都来自 repository, UI 不自行读取磁盘标记; 切换/恢复/工具探测同样只经 repository.
     */
    fun refreshSharedEnvironment() {
        viewModelScope.launch {
            _state.update { it.copy(sharedLoading = true) }
            runCatching { repository.sharedEnvironmentInfo() }
                .onSuccess { info ->
                    val blockingPlans = runCatching { repository.blockingSharedAptPlans() }.getOrDefault(emptyList())
                    val byId = runCatching { repository.getAll().associateBy { it.id } }
                        .getOrDefault(emptyMap())
                    val referencing = info.referencedWorkspaceIds.mapNotNull { byId[it] }
                    _state.update {
                        it.copy(
                            sharedEnvironment = info.toUiState(id),
                            sharedAptBlocked = repository.isSharedAptBlocked,
                            blockingAptPlans = blockingPlans,
                            referencingWorkspaces = referencing,
                            sharedLoading = false,
                        )
                    }
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(
                            sharedLoading = false,
                            sharedError = redactWorkspaceText(error.message ?: "加载公共环境信息失败"),
                        )
                    }
                }
        }
    }

    fun switchToSharedEnvironment() =
        runSharedEnvironmentAction("切换到公共环境失败") { repository.switchToShared(id) }

    fun switchToPrivateEnvironment() =
        runSharedEnvironmentAction("切换到私有环境失败") { repository.switchToPrivate(id) }

    fun restoreSharedRecovery() =
        runSharedEnvironmentAction("恢复公共环境失败") { repository.restoreSharedRecovery() }

    fun acknowledgeAptProcessStopped(plan: WorkspaceAptPlanEntity) =
        runSharedEnvironmentAction("确认进程退出失败") {
            repository.acknowledgeAptProcessStopped(plan.planId, requireNotNull(plan.operationId))
            true
        }

    /**
     * 公共环境操作是全局的, 同一时刻只允许一个, 失败信息原样展示 (例如切回私有但私有 rootfs 不完整).
     */
    private fun runSharedEnvironmentAction(
        fallbackMessage: String,
        action: suspend () -> Boolean,
    ) {
        if (_state.value.sharedBusy) return
        viewModelScope.launch {
            _state.update { it.copy(sharedBusy = true, sharedError = null) }
            runCatching { action() }
                .onSuccess {
                    _state.update { it.copy(sharedBusy = false) }
                    loadWorkspace()
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(
                            sharedBusy = false,
                            sharedError = redactWorkspaceText(error.message ?: fallbackMessage),
                        )
                    }
                }
        }
    }

    /** 通过工作区自身的 shell 探测 python / git, 结果直接展示在管理卡片里. */
    fun checkSharedEnvironmentTools() {
        if (_state.value.toolCheckRunning) return
        viewModelScope.launch {
            _state.update { it.copy(toolCheckRunning = true, toolChecks = emptyList()) }
            val checks = SHARED_TOOL_COMMANDS.map { (name, command) ->
                runCatching { repository.executeCommand(id, command) }
                    .fold(
                        onSuccess = { result ->
                            val output = result.stdout.ifBlank { result.stderr }.trim()
                            WorkspaceToolCheck(
                                name = name,
                                output = output.ifBlank { "exit=${result.exitCode}" },
                                ok = result.exitCode == 0 && !result.timedOut,
                            )
                        },
                        onFailure = { error ->
                            WorkspaceToolCheck(
                                name = name,
                                output = redactWorkspaceText(error.message ?: "执行失败"),
                                ok = false,
                            )
                        },
                    )
            }
            _state.update { it.copy(toolCheckRunning = false, toolChecks = checks) }
        }
    }

    fun dismissSharedError() {
        _state.update { it.copy(sharedError = null) }
    }

    fun setTerminalCwd(cwd: String) {
        if (!_terminalState.value.running) _terminalState.update { it.copy(cwd = cwd.removePrefix("/workspace").trimStart('/')) }
    }

    fun executeTerminalCommand(command: String) {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return
        // 原子地完成「检查 running」与「置 running=true」, 避免两次快速提交并发启动两条命令
        val previous = _terminalState.getAndUpdate { state ->
            if (state.running) {
                state
            } else {
                state.copy(
                    running = true,
                    startedAt = System.currentTimeMillis(),
                    input = "",
                    history = (state.history + WorkspaceTerminalEntry.Command(trimmed)).takeLast(100),
                )
            }
        }
        if (previous.running) return
        terminalJob = viewModelScope.launch {
            try {
                val cwd = _terminalState.value.cwd
                repository.requireWorkspaceDirectory(id, if (cwd.isBlank()) "/workspace" else "/workspace/$cwd")
                val result = repository.executeCommand(id, trimmed, cwd = cwd)
                _terminalState.update { it.copy(history = it.history + WorkspaceTerminalEntry.Result(result)) }
            } catch (error: CancellationException) {
                _terminalState.update { it.copy(history = it.history + WorkspaceTerminalEntry.Error("已取消")) }
                throw error
            } catch (error: Exception) {
                _terminalState.update {
                    it.copy(history = it.history + WorkspaceTerminalEntry.Error(redactWorkspaceText(error.message ?: "命令执行失败")))
                }
            } finally {
                _terminalState.update { it.copy(running = false) }
            }
        }
    }

    fun cancelTerminalCommand() {
        terminalJob?.cancel()
    }

    fun updateTerminalInput(input: String) {
        _terminalState.update { it.copy(input = input) }
    }

    fun clearTerminal() {
        _terminalState.update { it.copy(history = emptyList()) }
    }

    private fun loadWorkspace() {
        viewModelScope.launch {
            val workspace = repository.getById(id)
            _state.update { it.copy(workspace = workspace) }
        }
    }

    fun refreshStorageStats() {
        if (statsJob?.isActive == true) return
        statsJob = viewModelScope.launch {
            runCatching { repository.storageUsage(id) }
                .onSuccess { stats -> _state.update { it.copy(storageStats = stats) } }
        }
    }
}

internal fun toggleWorkspaceSelection(selected: Set<String>, path: String): Set<String> =
    if (path in selected) selected - path
    else selected.filterNot { it.startsWith("$path/") || path.startsWith("$it/") }.toSet() + path

data class WorkspaceImportFile(val uri: Uri, val name: String)

data class WorkspaceFileImportDraft(
    val area: WorkspaceStorageArea,
    val path: String,
    val files: List<WorkspaceImportFile> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

data class WorkspaceDetailState(
    val workspace: WorkspaceEntity? = null,
    val storageStats: WorkspaceStorageUsage? = null,
    val area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    val path: String = "",
    val entries: List<WorkspaceFileEntry> = emptyList(),
    val totalEntries: Int = 0,
    val query: String = "",
    val sort: me.rerere.workspace.WorkspaceFileSort = me.rerere.workspace.WorkspaceFileSort.NAME,
    val selected: Set<String> = emptySet(),
    val operationBusy: Boolean = false,
    val notice: String? = null,
    val importCount: Int = 0,
    val importPath: String = "",
    val loading: Boolean = false,
    val importBusy: Boolean = false,
    val fileImport: WorkspaceFileImportDraft? = null,
    val error: String? = null,
    // 公共 (shared) Linux 环境: 本工作区是否使用、占用空间、引用者、恢复点与工具探测结果.
    val sharedEnvironment: SharedEnvironmentUiState = SharedEnvironmentUiState(),
    val sharedAptBlocked: Boolean = false,
    val blockingAptPlans: List<WorkspaceAptPlanEntity> = emptyList(),
    val sharedLoading: Boolean = true,
    val sharedBusy: Boolean = false,
    val sharedError: String? = null,
    val referencingWorkspaces: List<WorkspaceEntity> = emptyList(),
    val toolChecks: List<WorkspaceToolCheck> = emptyList(),
    val toolCheckRunning: Boolean = false,
)

data class WorkspaceTerminalState(
    val input: String = "",
    val cwd: String = "",
    val startedAt: Long = 0,
    val running: Boolean = false,
    val history: List<WorkspaceTerminalEntry> = emptyList(),
)

sealed interface WorkspaceTerminalEntry {
    data class Command(val command: String) : WorkspaceTerminalEntry
    data class Result(val result: WorkspaceCommandResult) : WorkspaceTerminalEntry
    data class Error(val message: String) : WorkspaceTerminalEntry
}
