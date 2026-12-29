package me.rerere.rikkahub.ui.pages.setting

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.rikkahub.data.datastore.AggregateModel
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.isProviderArchived
import me.rerere.rikkahub.data.datastore.validationError
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid

@Composable
fun SettingAggregateModelsPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<AggregateModel?>(null) }
    var deleting by remember { mutableStateOf<AggregateModel?>(null) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("聚合模型") },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = { editing = AggregateModel() }) {
                        Icon(HugeIcons.Add01, contentDescription = "新增聚合模型")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (settings.aggregateModels.isEmpty()) {
                item { Text("还没有聚合模型", modifier = Modifier.padding(vertical = 16.dp)) }
                item { Button(onClick = { editing = AggregateModel() }) { Text("新增聚合模型") } }
            }
            items(settings.aggregateModels, key = { it.id }) { aggregate ->
                Card(modifier = Modifier.fillMaxWidth().clickable { editing = aggregate }) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(aggregate.name, style = MaterialTheme.typography.titleMedium)
                        Text("${aggregate.modelIds.size} 个模型 · 按顺序尝试")
                        aggregate.modelIds.forEachIndexed { index, id ->
                            Text("${index + 1}. ${aggregateModelLabel(settings, id)}", style = MaterialTheme.typography.bodySmall)
                        }
                        Row {
                            TextButton(onClick = { editing = aggregate }) { Text("编辑") }
                            TextButton(onClick = { deleting = aggregate }) { Text("删除") }
                        }
                    }
                }
            }
        }
    }
    editing?.let { aggregate ->
        AggregateModelEditor(
            initial = aggregate,
            settings = settings,
            onDismiss = { editing = null },
            onSave = { vm.saveAggregateModel(it); editing = null },
        )
    }
    deleting?.let { aggregate ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除“${aggregate.name}”？") },
            text = { Text("使用它的聊天需要重新选择模型。") },
            confirmButton = {
                TextButton(onClick = { vm.deleteAggregateModel(aggregate.id); deleting = null }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
    }
}

private fun aggregateModelLabel(settings: Settings, id: Uuid): String {
    val model = settings.providers.findModelById(id) ?: return "模型已失效"
    val owner = model.findProvider(settings.providers, checkOverwrite = false)
    val enabled = owner?.enabled == true && model.findProvider(settings.providers)?.enabled == true
    return "${owner?.name.orEmpty()} / ${model.modelId}" + when {
        model.isProviderArchived(settings.providers) -> "（已归档）"
        enabled -> ""
        else -> "（已禁用）"
    }
}

@Composable
private fun AggregateModelEditor(
    initial: AggregateModel,
    settings: Settings,
    onDismiss: () -> Unit,
    onSave: (AggregateModel) -> Unit,
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var ids by remember(initial.id) { mutableStateOf(initial.modelIds) }
    var selecting by remember { mutableStateOf<Int?>(null) }
    var query by remember { mutableStateOf("") }
    val draft = initial.copy(name = name.trim(), modelIds = ids)
    val error = draft.validationError(settings)
    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        ids = ids.toMutableList().apply { add(to.index, removeAt(from.index)) }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        sheetGesturesEnabled = selecting == null,
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = selecting == null,
            shouldDismissOnClickOutside = selecting == null,
        ),
    ) {
        BackHandler(enabled = selecting != null) { selecting = null }
        Column(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.9f).imePadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (selecting == null) "编辑聚合模型" else "选择模型", style = MaterialTheme.typography.titleLarge)
            val selection = selecting
            if (selection != null) {
                val adding = selection == -1
                OutlinedTextField(
                    value = query, onValueChange = { query = it },
                    label = { Text("搜索供应商、模型名称或 ID") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                val candidates = settings.providers.filter { it.isAvailable }.flatMap { provider ->
                    provider.models.filter { model ->
                        model.type == ModelType.CHAT && model.findProvider(settings.providers)?.enabled == true &&
                            (adding || model.id !in ids || ids.getOrNull(selection) == model.id) &&
                            "${provider.name} ${model.displayName} ${model.modelId}".contains(query.trim(), true)
                    }.map { provider to it }
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (candidates.isEmpty()) item { Text("没有符合条件的可用模型") }
                    items(candidates, key = { it.second.id }) { (provider, model) ->
                        val selected = if (adding) model.id in ids else ids.getOrNull(selection) == model.id
                        Card(Modifier.fillMaxWidth().clickable(enabled = !selected) {
                            ids = ids.toMutableList().apply {
                                if (adding) add(model.id) else set(selection, model.id)
                            }
                        }) {
                            Column(Modifier.padding(12.dp)) {
                                Text(provider.name)
                                Text(model.modelId, style = MaterialTheme.typography.bodyMedium)
                                if (model.displayName != model.modelId && model.displayName.isNotBlank()) Text(model.displayName)
                                if (selected) Text(if (adding) "已添加" else "已选", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
                TextButton(onClick = { selecting = null }) { Text("返回编辑") }
            } else {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, label = { Text("名称") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                Text("模型顺序", style = MaterialTheme.typography.titleMedium)
                LazyColumn(
                    state = listState, modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(ids, key = { it }) { id ->
                        val index = ids.indexOf(id)
                        ReorderableItem(reorderState, key = id) {
                            Card(colors = CustomColors.cardColorsOnSurfaceContainer, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f).clickable { selecting = index; query = "" }) {
                                            Text("${index + 1}. ${aggregateModelLabel(settings, id)}")
                                        }
                                        IconButton(onClick = {}, modifier = Modifier.longPressDraggableHandle()) {
                                            Icon(HugeIcons.DragDropHorizontal, contentDescription = "拖动调整模型顺序")
                                        }
                                    }
                                    FlowRow {
                                        TextButton(onClick = { selecting = index; query = "" }) { Text("替换") }
                                        TextButton(onClick = {
                                            ids = ids.toMutableList().apply { add(index - 1, removeAt(index)) }
                                        }, enabled = index > 0) { Text("上移") }
                                        TextButton(onClick = {
                                            ids = ids.toMutableList().apply { add(index + 1, removeAt(index)) }
                                        }, enabled = index < ids.lastIndex) { Text("下移") }
                                        TextButton(onClick = { ids = ids.filterNot { it == id } }) { Text("删除") }
                                    }
                                }
                            }
                        }
                    }
                }
                Button(onClick = { selecting = -1; query = "" }, modifier = Modifier.fillMaxWidth()) {
                    Text("添加模型")
                }
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Button(onClick = { onSave(draft) }, enabled = error == null) { Text("保存") }
                }
            }
        }
    }
}
