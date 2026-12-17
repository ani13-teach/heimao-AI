package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.workspace.WorkspaceStorageArea

@Composable
internal fun WorkspaceFileImportDialog(
    draft: WorkspaceFileImportDraft,
    busy: Boolean,
    importedCount: Int,
    importingName: String,
    onAdd: () -> Unit,
    onRemove: (Uri) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val editable = !busy && !draft.loading
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("导入文件（${draft.files.size}）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val root = if (draft.area == WorkspaceStorageArea.FILES) "/workspace" else "个人目录"
                Text("导入到：$root${if (draft.path.isBlank()) "" else "/${draft.path}"}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (draft.loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (busy) {
                    Text("已导入 $importedCount 个文件\n正在导入：$importingName", maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                if (draft.files.isEmpty() && !busy && !draft.loading) {
                    Text("选择要导入的文件，长按文件可多选。")
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp).weight(1f, fill = false)) {
                    items(draft.files, key = { it.uri.toString() }) { file ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(file.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            IconButton(onClick = { onRemove(file.uri) }, enabled = editable) {
                                Icon(HugeIcons.Cancel01, contentDescription = "移除 ${file.name}")
                            }
                        }
                    }
                }
                draft.error?.let { Text(it, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis) }
                TextButton(onClick = onAdd, enabled = editable) {
                    Text(if (draft.files.isEmpty()) "选择文件" else "继续添加")
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = editable && draft.files.isNotEmpty()) {
                Text(if (busy) "正在导入" else "导入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") }
        },
    )
}
