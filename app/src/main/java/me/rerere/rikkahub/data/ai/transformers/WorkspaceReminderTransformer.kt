package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import java.io.ByteArrayOutputStream
import java.nio.file.Paths

/**
 * Workspace 系统提示注入转换器
 *
 * 当会话记录了一个 shell 已就绪的 workspace 时, 在系统提示词中追加一段引导,
 * 让模型了解 workspace 环境与 workspace_* 工具的使用方式。
 * 同时读取 ~/.agents、/workspace 和会话当前目录中的 AGENTS.md 作为工作区指令。
 */
class WorkspaceReminderTransformer(
    private val workspaceRepository: WorkspaceRepository,
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaceId = ctx.workspaceId ?: return messages
        val workspace = workspaceRepository.getById(workspaceId) ?: return messages
        // 与 ChatService.createWorkspaceToolsIfReady 保持一致: 仅在 shell 就绪时注入
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) return messages

        val prompt = buildWorkspacePrompt(workspace, ctx.workspaceCwd) +
            buildAgentsPrompt(workspaceId, ctx.workspaceCwd)

        // 追加到第一条 system 消息; 若不存在则插入一条
        val systemIndex = messages.indexOfFirst { it.role == MessageRole.SYSTEM }
        return if (systemIndex >= 0) {
            messages.toMutableList().apply {
                this[systemIndex] = this[systemIndex]
                    .appendText("\n\n$prompt")
                    .copy(isSynthetic = true)
            }
        } else {
            listOf(UIMessage.system(prompt).copy(isSynthetic = true)) + messages
        }
    }

    private suspend fun buildAgentsPrompt(workspaceId: String, cwd: String?): String {
        // ProotShellRunner 把 HOME 定为 /root；相对 cwd 按 /workspace 解析。
        val workingDirectory = Paths.get("/workspace")
            .resolve(cwd?.takeIf { it.isNotBlank() } ?: ".")
            .normalize()
        val paths = linkedSetOf(
            "/root/.agents/AGENTS.md",
            "/workspace/AGENTS.md",
            workingDirectory.resolve("AGENTS.md").toString(),
        )
        val instructions = paths.mapNotNull { path ->
            try {
                val size = workspaceRepository.rootfsFileSize(workspaceId, path)
                require(size <= MAX_AGENTS_BYTES) { "AGENTS.md exceeds $MAX_AGENTS_BYTES bytes" }
                val content = ByteArrayOutputStream().use { output ->
                    workspaceRepository.exportRootfsFile(workspaceId, path, output)
                    output.toString(Charsets.UTF_8.name())
                }
                content.takeIf { it.isNotBlank() }?.let { path to it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 文件不存在、太大或读不了都直接跳过，不影响本轮对话
                Log.d("WorkspaceReminder", "Skipping workspace instructions: $path", e)
                null
            }
        }
        return buildWorkspaceInstructionsPrompt(instructions)
    }

    private companion object {
        const val MAX_AGENTS_BYTES = 64L * 1024
    }
}

internal fun buildWorkspaceInstructionsPrompt(instructions: List<Pair<String, String>>): String {
    // Keep each body's last position so deduplication preserves instruction precedence.
    val groups = instructions.withIndex().filter { it.value.second.isNotBlank() }
        .groupBy { it.value.second }.values.sortedBy { it.last().index }
    if (groups.isEmpty()) return ""
    return buildString {
        appendLine()
        appendLine()
        appendLine("<workspace_instructions>")
        appendLine("Follow the AGENTS.md instructions below.")
        groups.forEach { group ->
            appendLine()
            group.map { it.value.first }.distinct().forEach { path ->
                appendLine("AGENTS.md source: $path")
            }
            appendLine(group.last().value.second)
        }
        append("</workspace_instructions>")
    }
}

internal fun buildWorkspacePrompt(workspace: WorkspaceEntity, cwd: String? = null): String = buildString {
    appendLine("<workspace>")
    appendLine("Persistent portable workspace: \"${workspace.name}\". File-tool paths must be absolute under /workspace.")
    appendLine("Prefer built-in file and CSV/JSON tools; inspect actual paths and fields before processing. Full parameters and examples are available through api(name) inside codemode.")
    appendLine("For MP4 video, use read_video inside codemode: start with an overview, then inspect relevant timestamps or intervals. Full parameters are available through api(name).")
    appendLine("Before using shell or Python, query workspace_capabilities for commands, dependencies and limits. workspace_shell is not full Bash: loops, heredoc, glob expansion, command substitution, user variables, stderr redirection and system packages are unsupported. Read stdout/stderr separately.")
    appendLine("Use workspace_python for tasks beyond built-in tools; supply code or an existing .py path directly. Python shares the app UID and is not a security sandbox.")
    appendLine("For workspace_read_file inside codemode, start with limit=1000; return one complete page with offset, nextOffset and hasMore. Follow nextOffset only after receiving the full page. If output is truncated, reread the same offset with a smaller limit or a larger max_output_tokens budget.")
    appendLine("Native transforms need a new outputPath to save complete results. Check failure/truncation flags, reopen saved files, reconcile counts and distinguish absent fields from zero before delivery.")
    appendLine("Use a unique /workspace/.tmp/ task directory for temporary files; final files go in /workspace or the requested subdirectory. Remove only this task's temporary files and preserve user originals.")
    if (!cwd.isNullOrBlank()) appendLine("Current working directory: `$cwd`.")
    append("</workspace>")
}

private fun UIMessage.appendText(extra: String): UIMessage {
    val updatedParts = parts.toMutableList()
    val firstTextIndex = updatedParts.indexOfFirst { it is UIMessagePart.Text }
    if (firstTextIndex >= 0) {
        val text = updatedParts[firstTextIndex] as UIMessagePart.Text
        updatedParts[firstTextIndex] = text.copy(text = text.text + extra)
    } else {
        updatedParts.add(UIMessagePart.Text(extra))
    }
    return copy(parts = updatedParts)
}
