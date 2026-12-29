package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.media.video.VideoObservationService
import me.rerere.rikkahub.data.media.video.VideoReadRequest
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.AssistantWorkspaceAccessGate
import me.rerere.workspace.WorkspaceStorageArea

internal class ChatVideoReader(
    private val context: Context,
    files: FilesManager,
    private val workspaceRepository: WorkspaceRepository,
    private val accessGate: AssistantWorkspaceAccessGate,
    private val workspaceId: String?,
    private val assistantId: String,
    private val conversationId: String,
) {
    private val observations = VideoObservationService(files)

    suspend fun read(input: ChatVideoInput, request: VideoReadRequest): List<UIMessagePart> = when (input) {
        is ChatVideoInput.Attachment -> {
            val file = withContext(Dispatchers.IO) {
                val uri = URI(input.source.url)
                require(uri.scheme == "file") { "Video attachment must be stored locally; attach the MP4 file first" }
                val root = File(context.filesDir, FileFolders.UPLOAD).canonicalFile
                File(uri).canonicalFile.also {
                    require(it.path.startsWith(root.path + File.separator)) { "Video is outside managed chat attachments" }
                }
            }
            observations.read(input.source.id, file, request)
        }
        is ChatVideoInput.Workspace -> {
            val workspace = requireNotNull(workspaceId) { "No workspace is bound to this conversation" }
            accessGate.withWorkspaceReadAccess(assistantId, conversationId, workspace) {
                withContext(Dispatchers.IO) {
                    val size = workspaceRepository.fileSize(workspace, WorkspaceStorageArea.FILES, input.path.relative)
                    require(size in 1..MAX_WORKSPACE_VIDEO_BYTES) { "Workspace MP4 must be nonempty and no larger than 512 MiB" }
                    val temporary = File.createTempFile("video-input-", ".mp4", context.cacheDir)
                    try {
                        temporary.outputStream().use { output ->
                            workspaceRepository.exportFile(workspace, WorkspaceStorageArea.FILES, input.path.relative, boundedVideoCopy(output))
                        }
                        observations.read(input.path.absolute, temporary, request)
                    } finally {
                        check(temporary.delete() || !temporary.exists()) { "Unable to remove temporary video input" }
                    }
                }
            }
        }
    }
}

private const val MAX_WORKSPACE_VIDEO_BYTES = 512L * 1024 * 1024

private fun boundedVideoCopy(output: OutputStream): OutputStream = object : FilterOutputStream(output) {
    private var copied = 0L
    override fun write(value: Int) {
        require(copied < MAX_WORKSPACE_VIDEO_BYTES) { "Workspace video grew beyond 512 MiB" }
        out.write(value)
        copied++
    }
    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        require(length <= MAX_WORKSPACE_VIDEO_BYTES - copied) { "Workspace video grew beyond 512 MiB" }
        out.write(buffer, offset, length)
        copied += length
    }
}
