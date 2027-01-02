package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Archive02
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import kotlinx.coroutines.launch

@Composable
internal fun SwipeableProviderItem(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    swipeEnabled: Boolean = true,
    dragHandle: @Composable () -> Unit,
    onDelete: () -> Unit,
    onArchive: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val dismissState = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()
    var pendingAction by remember(provider.id) { mutableStateOf<SwipeToDismissBoxValue?>(null) }
    val isArchiving = pendingAction == SwipeToDismissBoxValue.EndToStart

    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
            pendingAction = dismissState.currentValue
        }
    }

    // Keep reset independent of currentValue so its animation can finish.
    LaunchedEffect(pendingAction) {
        if (pendingAction == null) {
            dismissState.reset()
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        modifier = modifier,
        enableDismissFromEndToStart = onArchive != null && !provider.archived,
        gesturesEnabled = swipeEnabled && pendingAction == null,
        backgroundContent = {
            val archiveDirection = dismissState.dismissDirection == SwipeToDismissBoxValue.EndToStart
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        if (archiveDirection) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.errorContainer,
                        CardDefaults.shape,
                    )
                    .padding(horizontal = 20.dp),
                contentAlignment = if (archiveDirection) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Icon(
                    imageVector = if (archiveDirection) HugeIcons.Archive02 else HugeIcons.Delete01,
                    contentDescription = if (archiveDirection) "归档" else stringResource(R.string.delete),
                    tint = if (archiveDirection) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        },
    ) {
        ProviderItem(
            provider = provider,
            modifier = Modifier.fillMaxWidth(),
            dragHandle = dragHandle,
            onClick = onClick,
        )
    }

    if (pendingAction != null) {
        AlertDialog(
            onDismissRequest = { pendingAction = null },
            title = {
                Text(if (isArchiving) "确认归档" else stringResource(R.string.confirm_delete))
            },
            text = {
                Text(
                    if (isArchiving) "确定要归档此供应商吗？归档后将从当前列表和模型选择中隐藏，配置会保留，可在已归档列表中恢复。"
                    else stringResource(R.string.setting_provider_page_delete_dialog_text)
                )
            },
            dismissButton = {
                TextButton(onClick = { pendingAction = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        dismissState.snapTo(SwipeToDismissBoxValue.Settled)
                        pendingAction = null
                        if (isArchiving) onArchive?.invoke() else onDelete()
                    }
                }) {
                    Text(if (isArchiving) "归档" else stringResource(R.string.delete))
                }
            },
        )
    }
}
