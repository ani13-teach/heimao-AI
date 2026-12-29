package me.rerere.rikkahub.ui.hooks

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.SafeUriHandler
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.compose.koinInject

@Composable
internal fun rememberAppUriHandler(
    workspaceId: String? = null,
    workspaceCwd: String? = null,
    onWorkspaceDownload: ((String) -> Unit)? = null,
): UriHandler {
    val delegate = LocalUriHandler.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = if (workspaceId != null) koinInject<WorkspaceRepository>() else null
    val nav = if (workspaceId != null) LocalNavController.current else null
    return remember(delegate, context, scope, repository, nav, workspaceId, workspaceCwd, onWorkspaceDownload) {
        val showError: (String) -> Unit = { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
        SafeUriHandler(
            delegate = delegate,
            onWorkspaceDownload = if (workspaceId != null) onWorkspaceDownload else null,
            onWorkspaceLink = if (workspaceId != null && repository != null && nav != null) {
                { path ->
                    scope.launch {
                        try {
                            val entry = repository.workspaceLinkEntry(workspaceId, path)
                            nav.navigate(
                                if (entry.isDirectory) Screen.WorkspaceDetail(workspaceId, entry.path)
                                else Screen.WorkspaceFileEditor(workspaceId, WorkspaceStorageArea.FILES.name, entry.path)
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            showError(error.message ?: "无法打开工作区链接")
                        }
                    }
                }
            } else null,
            onError = showError,
            workspaceCwd = workspaceCwd,
        )
    }
}
