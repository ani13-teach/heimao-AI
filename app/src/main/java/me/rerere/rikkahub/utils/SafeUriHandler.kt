package me.rerere.rikkahub.utils

import androidx.compose.ui.platform.UriHandler
import java.net.URI

internal class SafeUriHandler(
    private val delegate: UriHandler,
    private val onWorkspaceLink: ((String) -> Unit)? = null,
    private val onError: (String) -> Unit,
    private val onWorkspaceDownload: ((String) -> Unit)? = null,
    private val workspaceCwd: String? = null,
) : UriHandler {
    override fun openUri(uri: String) {
        try {
            val value = uri.trim()
            val scheme = value.substringBefore(':')
            val isDownload = scheme.equals("workspace-download", ignoreCase = true)
            val isFile = scheme.equals("file", ignoreCase = true) || scheme.equals("sandbox", ignoreCase = true)
            val isWorkspacePath = value == "/workspace" || value.startsWith("/workspace/")
            val isRelativePath = !value.startsWith('/') && URI(value).let {
                it.scheme == null && it.rawAuthority == null && !it.path.isNullOrEmpty()
            }
            if (isDownload || isFile || isWorkspacePath || isRelativePath || value.startsWith("//")) {
                val path = workspaceLinkPath(value, workspaceCwd)
                if (isDownload) {
                    require(onWorkspaceDownload != null) { "请在关联工作区的聊天中下载此文件" }
                    onWorkspaceDownload.invoke(path)
                } else {
                    require(onWorkspaceLink != null) { "请在关联工作区的聊天中打开此链接" }
                    onWorkspaceLink.invoke(path)
                }
            } else {
                delegate.openUri(uri)
            }
        } catch (error: Exception) {
            onError(error.message ?: "无法打开链接")
        }
    }
}

internal fun workspaceLinkPath(value: String, cwd: String? = null): String {
    val uri = URI(value)
    require(
        uri.scheme == null || uri.scheme.equals("file", ignoreCase = true) ||
            uri.scheme.equals("sandbox", ignoreCase = true) ||
            uri.scheme.equals("workspace-download", ignoreCase = true)
    ) { "无效的工作区链接" }
    require(uri.rawAuthority.isNullOrEmpty()) { "工作区链接不能包含主机地址" }
    val uriPath = uri.path ?: error("无效的工作区路径")
    val path = if (uri.scheme == null && !uriPath.startsWith('/')) {
        val base = cwd?.takeIf { it.isNotBlank() } ?: "/workspace"
        require(base == "/workspace" || base.startsWith("/workspace/")) { "当前目录不在工作区内" }
        "${base.trimEnd('/')}/${uriPath.removePrefix("./")}"
    } else uriPath
    require(path == "/workspace" || path.startsWith("/workspace/")) { "此文件链接不在工作区内" }
    val relative = path.removePrefix("/workspace").trimStart('/').trimEnd('/')
    require(relative.split('/').none { it == "." || it == ".." }) { "工作区路径不能包含 . 或 .." }
    require(relative.none { it == '\\' || it.isISOControl() }) { "工作区路径包含无效字符" }
    return relative
}
