package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.startup.DesktopStartupRunner
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.startup.StartupItem
import net.xinkong.furagent.shared.startup.StartupStoreCore
import net.xinkong.furagent.shared.ui.FurEmptyState
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动项管理页（嵌入功能页 tab）。
 *
 * 双端对等：桌面/手机共用同一份 [StartupItem] 数据与 [StartupStoreCore] 语义，
 * 只是执行器不同。本页只做增删改、启停、排序、立即执行与结果展示。
 */
@Composable
fun StartupItemsPage(embedded: Boolean = false) {
    var refresh by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<StartupItem?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var runningId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val items = remember(refresh) { StartupStoreCore.load(DesktopPaths.dataDir()) }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) {
            PageTitleBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_items"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_items_subtitle"),
                actions = {
                    PrimaryButton(
                        text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_startup_item"),
                        icon = Icons.Default.Add
                    ) { editing = null; showEditor = true }
                }
            )
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            if (items.isEmpty()) {
                FurEmptyState(
                    icon = Icons.Default.PlayArrow,
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_startup_items"),
                    subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_items_empty_hint"),
                    action = {
                        PrimaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_startup_item"),
                            icon = Icons.Default.Add
                        ) { editing = null; showEditor = true }
                    }
                )
            } else {
                ScrollableColumn(
                    Modifier.widthIn(max = 1200.dp).fillMaxWidth()
                        .padding(horizontal = Spacing.PAGE_H, vertical = Spacing.PAGE_V),
                    verticalArrangement = Arrangement.spacedBy(Spacing.CARD_GAP)
                ) {
                    items.forEachIndexed { idx, item ->
                        StartupItemCard(
                            item = item,
                            canMoveUp = idx > 0,
                            canMoveDown = idx < items.size - 1,
                            isRunning = runningId == item.id,
                            onToggle = { enabled ->
                                StartupStoreCore.setEnabled(DesktopPaths.dataDir(), item.id, enabled)
                                refresh++
                            },
                            onRun = {
                                runningId = item.id
                                scope.launch {
                                    try { DesktopStartupRunner.runNow(item) } finally {
                                        runningId = null; refresh++
                                    }
                                }
                            },
                            onEdit = { editing = item; showEditor = true },
                            onDelete = {
                                StartupStoreCore.remove(DesktopPaths.dataDir(), item.id)
                                refresh++
                            },
                            onMove = { delta ->
                                StartupStoreCore.move(DesktopPaths.dataDir(), item.id, delta)
                                refresh++
                            }
                        )
                    }
                }
            }
        }
    }

    if (showEditor) {
        StartupItemEditorDialog(
            initial = editing,
            onDismiss = { showEditor = false; editing = null },
            onSave = { saved ->
                StartupStoreCore.add(DesktopPaths.dataDir(), saved)
                refresh++; showEditor = false; editing = null
            }
        )
    }
}

@Composable
private fun StartupItemCard(
    item: StartupItem,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    isRunning: Boolean,
    onToggle: (Boolean) -> Unit,
    onRun: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onMove: (Int) -> Unit
) {
    val typeLabel = net.xinkong.furagent.shared.i18n.Localization.t(
        when (item.type) {
            StartupItem.TYPE_BUILTIN -> "ui.startup_type_builtin"
            StartupItem.TYPE_COMMAND -> "ui.startup_type_command"
            else -> "ui.startup_type_external"
        }
    )
    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.name.ifBlank { item.target }, fontSize = 14.sp,
                        fontWeight = FontWeight.Medium, color = TextPrimary())
                    Spacer(Modifier.height(3.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(typeLabel, fontSize = 10.sp, color = AccentColor(),
                            modifier = Modifier.clip(RoundedCornerShape(Radius.MICRO))
                                .background(AccentColor().copy(alpha = 0.1f)).padding(horizontal = 6.dp, vertical = 2.dp))
                        Text("${net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout")} ${item.timeoutSec}s",
                            fontSize = 10.sp, color = TextMuted())
                    }
                }
                Switch(checked = item.enabled, onCheckedChange = onToggle,
                    colors = glassSwitchColors(), modifier = Modifier.height(24.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(item.target, fontSize = 11.sp, color = TextSecondary(),
                fontFamily = FontFamily.Monospace, maxLines = 2)
            if (item.lastRunAt > 0) {
                Spacer(Modifier.height(6.dp))
                val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                val status = if (item.lastOk == true)
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_last_ok")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_last_fail")
                Text("$status · ${fmt.format(Date(item.lastRunAt))}", fontSize = 10.sp,
                    color = if (item.lastOk == true) AccentColor() else MaterialTheme.colorScheme.error)
                if (item.lastOutput.isNotBlank()) {
                    Text(item.lastOutput.take(300), fontSize = 10.sp, color = TextMuted(), maxLines = 3)
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onRun, enabled = !isRunning) {
                    Text(if (isRunning) net.xinkong.furagent.shared.i18n.Localization.t("ui.running")
                         else net.xinkong.furagent.shared.i18n.Localization.t("ui.run_now"), fontSize = 11.sp)
                }
                TextButton(onClick = onEdit) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit"), fontSize = 11.sp) }
                IconButton(onClick = { onMove(-1) }, enabled = canMoveUp, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.KeyboardArrowUp, null, modifier = Modifier.size(16.dp), tint = TextSecondary())
                }
                IconButton(onClick = { onMove(1) }, enabled = canMoveDown, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, null, modifier = Modifier.size(16.dp), tint = TextSecondary())
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Delete, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun StartupItemEditorDialog(
    initial: StartupItem?,
    onDismiss: () -> Unit,
    onSave: (StartupItem) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var type by remember { mutableStateOf(initial?.type ?: StartupItem.TYPE_BUILTIN) }
    var target by remember { mutableStateOf(initial?.target ?: "") }
    var args by remember { mutableStateOf(initial?.args ?: "") }
    var timeout by remember { mutableStateOf((initial?.timeoutSec ?: 60).toString()) }
    var expanded by remember { mutableStateOf(false) }

    val typeLabel = net.xinkong.furagent.shared.i18n.Localization.t(
        when (type) {
            StartupItem.TYPE_BUILTIN -> "ui.startup_type_builtin"
            StartupItem.TYPE_COMMAND -> "ui.startup_type_command"
            else -> "ui.startup_type_external"
        }
    )
    val canSave = target.isNotBlank()

    GlassDialog(
        title = if (initial == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.add_startup_item")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_startup_item"),
        onDismiss = onDismiss,
        actions = {
            TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            TextButton(onClick = {
                onSave(StartupItem(
                    id = initial?.id ?: StartupStoreCore.newId(),
                    name = name.trim(), type = type, target = target.trim(),
                    args = args.trim(), enabled = initial?.enabled ?: true,
                    timeoutSec = timeout.toIntOrNull()?.coerceIn(1, 3600) ?: 60,
                    order = initial?.order ?: 999
                ))
            }, enabled = canSave) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save")) }
        },
        content = {
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_name"), fontSize = 12.sp, color = TextSecondary())
        OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_type"), fontSize = 12.sp, color = TextSecondary())
        Box {
            OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text(typeLabel) }
            androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                listOf(StartupItem.TYPE_BUILTIN, StartupItem.TYPE_COMMAND, StartupItem.TYPE_EXTERNAL).forEach { t ->
                    androidx.compose.material3.DropdownMenuItem(text = {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t(
                            when (t) {
                                StartupItem.TYPE_BUILTIN -> "ui.startup_type_builtin"
                                StartupItem.TYPE_COMMAND -> "ui.startup_type_command"
                                else -> "ui.startup_type_external"
                            }))
                    }, onClick = { type = t; expanded = false })
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_target"), fontSize = 12.sp, color = TextSecondary())
        OutlinedTextField(value = target, onValueChange = { target = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t(
                when (type) {
                    StartupItem.TYPE_BUILTIN -> "ui.startup_target_builtin_hint"
                    StartupItem.TYPE_COMMAND -> "ui.startup_target_command_hint"
                    else -> "ui.startup_target_external_hint"
                })) })
        if (type == StartupItem.TYPE_BUILTIN) {
            Spacer(Modifier.height(8.dp))
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_args"), fontSize = 12.sp, color = TextSecondary())
            OutlinedTextField(value = args, onValueChange = { args = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), placeholder = { Text("{}") })
        }
        Spacer(Modifier.height(8.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout"), fontSize = 12.sp, color = TextSecondary())
        OutlinedTextField(value = timeout, onValueChange = { timeout = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        }
    )
}
