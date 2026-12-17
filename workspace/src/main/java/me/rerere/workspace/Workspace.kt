package me.rerere.workspace

data class Workspace(
    val id: String,
    val name: String,
    val root: String,
    val shellStatus: WorkspaceShellStatus = WorkspaceShellStatus.DISABLED,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessAt: Long? = null,
)

enum class WorkspaceShellStatus {
    DISABLED,
    INSTALLING,
    READY,
    BROKEN,
}

enum class WorkspaceShellAccessMode {
    /** The user terminal: the complete rootfs plus its configured external mounts. */
    FULL_ROOTFS,

    /** Internal files-only channel retained for limited callers and boundary tests; not model-facing. */
    WORKSPACE_ONLY,

    /**
     * An AI package-development shell rooted at this workspace's private Linux rootfs.
     * PRoot's root is guest root only; this mode never grants Android host-root access.
     */
    WORKSPACE_PACKAGE,
}

enum class WorkspaceStorageArea {
    FILES,
    LINUX,
}

enum class RootfsInstallStage {
    DOWNLOADING,
    EXTRACTING,
    INSTALLED,
}

data class RootfsInstallProgress(
    val stage: RootfsInstallStage,
    val bytesRead: Long = 0,
    val totalBytes: Long? = null,
    val entriesExtracted: Int = 0,
    val currentEntry: String? = null,
)

data class WorkspaceConfig(
    val maxReadBytes: Long = 512 * 1024,
    val maxWriteBytes: Long = 2 * 1024 * 1024,
    val maxListEntries: Int = 500,
    val maxSearchResults: Int = 100,
)

data class WorkspaceFileEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val updatedAt: Long,
)

data class WorkspaceSearchMatch(
    val path: String,
    val line: Int,
    val text: String,
)

data class WorkspaceCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
    /**
     * True when the process was killed but could not be confirmed gone within the reap window.
     * The runtime worker must treat the workspace as still occupied (the OS may still hold files
     * and leases) instead of handing it to the next task.
     */
    val terminationPending: Boolean = false,
    val stdoutPath: String? = null,
    val stderrPath: String? = null,
    val outputComplete: Boolean = true,
    val exceptionType: String? = null,
    val exceptionLine: Int? = null,
    val generatedFiles: List<String> = emptyList(),
    val fileListTruncated: Boolean = false,
    val createdFiles: List<String> = emptyList(),
    val modifiedFiles: List<String> = emptyList(),
    val movedFiles: List<WorkspaceFileMove> = emptyList(),
    val deletedFiles: List<String> = emptyList(),
)

data class WorkspaceFileMove(val source: String, val target: String)

enum class WorkspaceFileSort { NAME, MODIFIED, SIZE }

data class WorkspaceTextDocument(val text: String, val revision: String)

class WorkspaceFileConflictException : IllegalStateException("文件已被其他操作修改，请比较后再保存")

data class WorkspaceTextPage(val text: String, val offset: Long, val nextOffset: Long, val hasMore: Boolean)
data class WorkspaceDirectoryPage(val entries: List<WorkspaceFileEntry>, val totalEntries: Int)
