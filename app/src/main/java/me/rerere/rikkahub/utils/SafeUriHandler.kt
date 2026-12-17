package me.rerere.rikkahub.utils

import androidx.compose.ui.platform.UriHandler
import java.net.URI

internal class SafeUriHandler(
    private val delegate: UriHandler,
    private val onWorkspaceLink: ((String) -> Unit)? = null,
    private val onError: (String) -> Unit,
) : UriHandler {
    override fun openUri(uri: String) {
        try {
            val value = uri.trim()
            val isFile = value.substringBefore(':').equals("file", ignoreCase = true)
            val isWorkspacePath = value == "/workspace" || value.startsWith("/workspace/")
            if (isFile || isWorkspacePath) {
                val path = workspaceLinkPath(value)
                require(onWorkspaceLink != null) { "请在关联工作区的聊天中打开此链接" }
                onWorkspaceLink.invoke(path)
            } else {
                delegate.openUri(uri)
            }
        } catch (error: Exception) {
            onError(error.message ?: "无法打开链接")
        }
    }
}

internal fun workspaceLinkPath(value: String): String {
    val uri = URI(value)
    require(uri.scheme == null || uri.scheme.equals("file", ignoreCase = true)) { "无效的工作区链接" }
    require(uri.rawAuthority.isNullOrEmpty()) { "工作区链接不能包含主机地址" }
    val path = uri.path ?: error("无效的工作区路径")
    require(path == "/workspace" || path.startsWith("/workspace/")) { "此文件链接不在工作区内" }
    val relative = path.removePrefix("/workspace").trimStart('/').trimEnd('/')
    require(relative.split('/').none { it == "." || it == ".." }) { "工作区路径不能包含 . 或 .." }
    require(relative.none { it == '\\' || it.isISOControl() }) { "工作区路径包含无效字符" }
    return relative
}
