package net.xinkong.furagent.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.startup.StartupItem
import net.xinkong.furagent.shared.startup.StartupStoreCore
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.startup.AndroidStartupRunner
import net.xinkong.furagent.tools.AndroidPaths
import net.xinkong.furagent.ui.Button
import net.xinkong.furagent.ui.PocoCard
import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.ui.PocoPageTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动项管理页（手机端，与桌面 StartupItemsPage 对等）。
 *
 * 数据/存储/调度全走 shared；本页只负责增删改、启停、排序、立即执行与结果展示。
 * embedded=true 时由功能页宿主提供标题栏。
 */
@Composable
fun StartupItemsPage(onBack: () -> Unit, embedded: Boolean = false) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<StartupItem?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var runningId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val baseDir = remember { AndroidPaths.dataDir(context) }
    val items = remember(refresh) { StartupStoreCore.load(baseDir) }

    PocoPageScaffold(
        topBar = {
            if (!embedded) {
                PocoPageTopBar(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_items"),
                    subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_items_subtitle"),
                    onBack = onBack
                )
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            net.xinkong.furagent.ui.GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter), height = 100.dp, alpha = 0.06f
            )
            Column(Modifier.fillMaxSize()) {
                if (!embedded) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        contentAlignment = Alignment.CenterEnd) {
                        Button(onClick = { editing = null; showEditor = true }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_startup_item"))
                        }
                    }
                }
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (items.isEmpty()) {
                        item(key = "startup_empty") {
                            net.xinkong.furagent.shared.ui.FurEmptyState(
                                icon = Icons.Default.PlayArrow,
                                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_startup_items"),
                                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_items_empty_hint"),
                                action = {
                                    Button(onClick = { editing = null; showEditor = true }) {
                                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_startup_item"))
                                    }
                                }
                            )
                        }
                    } else {
                        itemsIndexed(items) { idx, entry ->
                            StartupItemCard(
                                item = entry,
                                canMoveUp = idx > 0,
                                canMoveDown = idx < items.size - 1,
                                isRunning = runningId == entry.id,
                                onToggle = { enabled ->
                                    StartupStoreCore.setEnabled(baseDir, entry.id, enabled); refresh++
                                },
                                onRun = {
                                    runningId = entry.id
                                    scope.launch {
                                        try { AndroidStartupRunner.runNow(entry) } finally {
                                            runningId = null; refresh++
                                        }
                                    }
                                },
                                onEdit = { editing = entry; showEditor = true },
                                onDelete = { StartupStoreCore.remove(baseDir, entry.id); refresh++ },
                                onMove = { delta -> StartupStoreCore.move(baseDir, entry.id, delta); refresh++ }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showEditor) {
        StartupItemEditor(
            initial = editing,
            onDismiss = { showEditor = false; editing = null },
            onSave = { saved ->
                StartupStoreCore.add(baseDir, saved)
                refresh++; showEditor = false; editing = null
            }
        )
    }
}

@Composable
private fun StartupItemCard(
    item: StartupItem, canMoveUp: Boolean, canMoveDown: Boolean, isRunning: Boolean,
    onToggle: (Boolean) -> Unit, onRun: () -> Unit, onEdit: () -> Unit,
    onDelete: () -> Unit, onMove: (Int) -> Unit
) {
    val typeLabel = net.xinkong.furagent.shared.i18n.Localization.t(
        when (item.type) {
            StartupItem.TYPE_BUILTIN -> "ui.startup_type_builtin"
            StartupItem.TYPE_COMMAND -> "ui.startup_type_command"
            else -> "ui.startup_type_external"
        }
    )
    PocoCard {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.name.ifBlank { item.target }, fontSize = 14.sp,
                        fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(3.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(typeLabel, fontSize = 10.sp, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clip(RoundedCornerShape(Radius.MICRO))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f))
                                .padding(horizontal = 6.dp, vertical = 2.dp))
                        Text("${net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout")} ${item.timeoutSec}s",
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Switch(checked = item.enabled, onCheckedChange = onToggle,
                    modifier = Modifier.height(24.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(item.target, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace, maxLines = 2)
            if (item.lastRunAt > 0) {
                Spacer(Modifier.height(6.dp))
                val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                val status = if (item.lastOk == true)
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_last_ok")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_last_fail")
                Text("$status · ${fmt.format(Date(item.lastRunAt))}", fontSize = 10.sp,
                    color = if (item.lastOk == true) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error)
                if (item.lastOutput.isNotBlank()) {
                    Text(item.lastOutput.take(300), fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onRun, enabled = !isRunning) {
                    Text(if (isRunning) net.xinkong.furagent.shared.i18n.Localization.t("ui.running")
                         else net.xinkong.furagent.shared.i18n.Localization.t("ui.run_now"), fontSize = 11.sp)
                }
                TextButton(onClick = onEdit) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit"), fontSize = 11.sp) }
                IconButton(onClick = { onMove(-1) }, enabled = canMoveUp, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.KeyboardArrowUp, null, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = { onMove(1) }, enabled = canMoveDown, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, null, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Delete, null, modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun StartupItemEditor(
    initial: StartupItem?, onDismiss: () -> Unit, onSave: (StartupItem) -> Unit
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

    net.xinkong.furagent.ui.PocoAlertDialog(
        onDismiss = onDismiss,
        title = if (initial == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.add_startup_item")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_startup_item"),
        text = {
            Column {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_name")) },
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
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
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(value = target, onValueChange = { target = it }, singleLine = true,
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_target")) },
                    modifier = Modifier.fillMaxWidth())
                if (type == StartupItem.TYPE_BUILTIN) {
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(value = args, onValueChange = { args = it }, singleLine = true,
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_args")) },
                        modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(value = timeout, onValueChange = { timeout = it }, singleLine = true,
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout")) },
                    modifier = Modifier.fillMaxWidth())
            }
        },
        confirmEnabled = target.isNotBlank(),
        onConfirm = {
            onSave(StartupItem(
                id = initial?.id ?: StartupStoreCore.newId(),
                name = name.trim(), type = type, target = target.trim(),
                args = args.trim(), enabled = initial?.enabled ?: true,
                timeoutSec = timeout.toIntOrNull()?.coerceIn(1, 3600) ?: 60,
                order = initial?.order ?: 999
            ))
        }
    )
}
