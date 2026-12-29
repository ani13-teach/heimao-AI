package me.rerere.rikkahub.ui.pages.setting

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiMagic
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Database02
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.ImageUpload
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.McpServer
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sun01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.DEFAULT_SETTINGS_ITEM_ORDER
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsItem
import me.rerere.rikkahub.data.datastore.isNotConfigured
import me.rerere.rikkahub.data.datastore.normalizedSettingsItemOrder
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.Select
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.rememberColorMode
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val filesManager: FilesManager = koinInject()
    SettingsPageContent(
        settings = settings,
        onSaveOrder = vm::saveSettingsItemOrder,
        countChatFiles = { filesManager.countChatFiles() },
    )
}

@Composable
internal fun SettingsPageContent(
    settings: Settings,
    onSaveOrder: suspend (List<String>) -> Unit,
    countChatFiles: suspend () -> Pair<Int, Long>,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val haptic = LocalHapticFeedback.current
    var draftOrder by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var saving by remember { mutableStateOf(false) }
    val sorting = draftOrder != null
    val order = (draftOrder ?: settings.settingsItemOrder).normalizedSettingsItemOrder()
    val itemsById = remember { SettingsItem.entries.associateBy { it.id } }
    val items = order.map { itemsById.getValue(it) }
    val failureMessage = stringResource(R.string.reorder_save_failed)
    val moveUp = stringResource(R.string.setting_page_move_up)
    val moveDown = stringResource(R.string.setting_page_move_down)

    fun move(from: String, to: String) {
        if (!sorting || saving) return
        val fromIndex = order.indexOf(from)
        val toIndex = order.indexOf(to)
        if (fromIndex < 0 || toIndex < 0 || fromIndex == toIndex) return
        draftOrder = order.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
    }

    val dragState = rememberSettingsMenuDragState(listState) { from, to -> move(from, to) }

    BackHandler(enabled = sorting) {
        if (!saving) draftOrder = null
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    if (sorting) {
                        TextButton(onClick = { draftOrder = null }, enabled = !saving) {
                            Text(stringResource(R.string.cancel))
                        }
                    } else {
                        BackButton()
                    }
                },
                actions = {
                    if (sorting) {
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                val updatedOrder = order.toList()
                                saving = true
                                scope.launch {
                                    try {
                                        onSaveOrder(updatedOrder)
                                        draftOrder = null
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        toaster.show(failureMessage, type = ToastType.Error)
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(if (saving) R.string.setting_page_saving_order else R.string.setting_page_sort_done))
                        }
                    } else {
                        TextButton(
                            onClick = { draftOrder = order.toList() },
                            enabled = !settings.init,
                        ) {
                            Text(stringResource(R.string.setting_page_sort))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        bottomBar = {
            if (sorting) {
                Surface(color = CustomColors.topBarColors.containerColor) {
                    TextButton(
                        onClick = { draftOrder = DEFAULT_SETTINGS_ITEM_ORDER },
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp),
                    ) {
                        Text(stringResource(R.string.setting_page_restore_order))
                    }
                }
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.padding(innerPadding).fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (!sorting && !settings.init && settings.isNotConfigured()) {
                item("provider_warning") {
                    ProviderConfigWarningCard(navController)
                }
            }
            itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                val isDragging = dragState.draggedId == item.id
                val title = stringResource(item.titleRes)
                SettingsMenuRow(
                    modifier = Modifier
                        .animateItem(placementSpec = if (isDragging) null else spring())
                        .zIndex(if (isDragging) 1f else 0f)
                        .graphicsLayer { translationY = dragState.offset(item.id) },
                    item = item,
                    countChatFiles = countChatFiles,
                    sorting = sorting,
                    first = index == 0,
                    last = index == items.lastIndex,
                    dragging = isDragging,
                    dragHandle = {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.size(48.dp).semantics(mergeDescendants = true) {
                                if (!saving) {
                                    customActions = buildList {
                                        if (index > 0) add(CustomAccessibilityAction(moveUp) {
                                            move(item.id, order[index - 1])
                                            true
                                        })
                                        if (index < items.lastIndex) add(CustomAccessibilityAction(moveDown) {
                                            move(item.id, order[index + 1])
                                            true
                                        })
                                    }
                                }
                            }.pointerInput(item.id, saving) {
                                if (!saving) detectDragGestures(
                                    onDragStart = {
                                        dragState.start(item.id)
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    },
                                    onDragEnd = {
                                        dragState.stop()
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    },
                                    onDragCancel = { dragState.stop() },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragState.dragBy(amount.y)
                                    },
                                )
                            },
                        ) {
                            Icon(HugeIcons.DragDropHorizontal, stringResource(R.string.setting_page_drag_item, title))
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingsMenuRow(
    item: SettingsItem,
    countChatFiles: suspend () -> Pair<Int, Long>,
    sorting: Boolean,
    first: Boolean,
    last: Boolean,
    dragging: Boolean,
    modifier: Modifier = Modifier,
    dragHandle: @Composable () -> Unit,
) {
    val navController = LocalNavController.current
    val containerWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val selectorWidth = (containerWidth - 200.dp).coerceIn(112.dp, 150.dp)
    val topCorner = if (first || dragging) 20.dp else 4.dp
    val bottomCorner = if (last || dragging) 20.dp else 4.dp
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = topCorner, topEnd = topCorner, bottomStart = bottomCorner, bottomEnd = bottomCorner),
        color = CustomColors.listItemColors.containerColor,
        shadowElevation = if (dragging) 8.dp else 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .then(if (!sorting && item.screen != null) Modifier.clickable {
                    item.screen?.let { navController.navigate(it) }
                } else Modifier)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(item.icon, null, modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(item.titleRes), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                ProvideTextStyle(MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)) {
                    when (item) {
                        SettingsItem.COLOR_MODE -> {
                            val colorMode by rememberColorMode()
                            Text(colorMode.label())
                        }
                        SettingsItem.STORAGE -> {
                            val storage by produceState(-1 to 0L) { value = countChatFiles() }
                            Text(
                                if (storage.first == -1) stringResource(R.string.calculating)
                                else pluralStringResource(R.plurals.setting_page_chat_storage_desc, storage.first, storage.first, storage.second / 1024 / 1024.0)
                            )
                        }
                        else -> Text(stringResource(item.descriptionRes))
                    }
                }
            }
            if (sorting || item == SettingsItem.COLOR_MODE) {
                Spacer(Modifier.width(16.dp))
                Box {
                    if (sorting) {
                        dragHandle()
                    } else {
                        var colorMode by rememberColorMode()
                        Select(
                            options = ColorMode.entries,
                            selectedOption = colorMode,
                            onOptionSelected = {
                                colorMode = it
                                navController.navigate(Screen.Setting) {
                                    popUpTo(Screen.Setting) { inclusive = true }
                                }
                            },
                            optionToString = { it.label() },
                            modifier = Modifier.width(selectorWidth),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorMode.label(): String = stringResource(
    when (this) {
        ColorMode.SYSTEM -> R.string.setting_page_color_mode_system
        ColorMode.LIGHT -> R.string.setting_page_color_mode_light
        ColorMode.DARK -> R.string.setting_page_color_mode_dark
    }
)

private val SettingsItem.titleRes: Int
    get() = when (this) {
        SettingsItem.PROVIDERS -> R.string.setting_page_providers
        SettingsItem.ASSISTANTS -> R.string.setting_page_assistant
        SettingsItem.DEFAULT_MODEL -> R.string.setting_page_default_model
        SettingsItem.GENERAL -> R.string.setting_page_preferences_general
        SettingsItem.PREFERENCES -> R.string.setting_page_preferences
        SettingsItem.COLOR_MODE -> R.string.setting_page_color_mode
        SettingsItem.SEARCH -> R.string.setting_page_search_service
        SettingsItem.EXTENSIONS -> R.string.setting_page_extensions
        SettingsItem.MCP -> R.string.setting_page_mcp
        SettingsItem.BACKUP -> R.string.setting_page_data_backup
        SettingsItem.STORAGE -> R.string.setting_page_chat_storage
        SettingsItem.LOGS -> R.string.setting_page_chat_log
    }

private val SettingsItem.descriptionRes: Int
    get() = when (this) {
        SettingsItem.PROVIDERS -> R.string.setting_page_providers_desc
        SettingsItem.ASSISTANTS -> R.string.setting_page_assistant_desc
        SettingsItem.DEFAULT_MODEL -> R.string.setting_page_default_model_desc
        SettingsItem.GENERAL -> R.string.setting_page_preferences_general_desc
        SettingsItem.PREFERENCES -> R.string.setting_page_preferences_desc
        SettingsItem.SEARCH -> R.string.setting_page_search_service_desc
        SettingsItem.EXTENSIONS -> R.string.setting_page_extensions_desc
        SettingsItem.MCP -> R.string.setting_page_mcp_desc
        SettingsItem.BACKUP -> R.string.setting_page_data_backup_desc
        SettingsItem.LOGS -> R.string.setting_page_chat_log_desc
        SettingsItem.COLOR_MODE, SettingsItem.STORAGE -> error("Dynamic description")
    }

private val SettingsItem.icon: ImageVector
    get() = when (this) {
        SettingsItem.PROVIDERS -> HugeIcons.Brain02
        SettingsItem.ASSISTANTS -> HugeIcons.LookTop
        SettingsItem.DEFAULT_MODEL -> HugeIcons.AiMagic
        SettingsItem.GENERAL, SettingsItem.PREFERENCES -> HugeIcons.Settings03
        SettingsItem.COLOR_MODE -> HugeIcons.Sun01
        SettingsItem.SEARCH -> HugeIcons.GlobalSearch
        SettingsItem.EXTENSIONS -> HugeIcons.Package
        SettingsItem.MCP -> HugeIcons.McpServer
        SettingsItem.BACKUP -> HugeIcons.Database02
        SettingsItem.STORAGE -> HugeIcons.ImageUpload
        SettingsItem.LOGS -> HugeIcons.ChartColumn
    }

private val SettingsItem.screen: Screen?
    get() = when (this) {
        SettingsItem.PROVIDERS -> Screen.SettingProvider
        SettingsItem.ASSISTANTS -> Screen.Assistant
        SettingsItem.DEFAULT_MODEL -> Screen.SettingModels
        SettingsItem.GENERAL -> Screen.SettingPreferencesGeneral
        SettingsItem.PREFERENCES -> Screen.SettingPreferences
        SettingsItem.COLOR_MODE -> null
        SettingsItem.SEARCH -> Screen.SettingSearch
        SettingsItem.EXTENSIONS -> Screen.Extensions
        SettingsItem.MCP -> Screen.SettingMcp
        SettingsItem.BACKUP -> Screen.Backup
        SettingsItem.STORAGE -> Screen.SettingFiles
        SettingsItem.LOGS -> Screen.ChatLogs
    }

@Composable
private fun ProviderConfigWarningCard(navController: Navigator) {
    Card(
        modifier = Modifier.padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            ListItem(
                headlineContent = { Text(stringResource(R.string.setting_page_config_api_title)) },
                supportingContent = { Text(stringResource(R.string.setting_page_config_api_desc)) },
                leadingContent = { Icon(HugeIcons.Alert01, null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )
            TextButton(onClick = { navController.navigate(Screen.SettingProvider) }) {
                Text(stringResource(R.string.setting_page_config))
            }
        }
    }
}
