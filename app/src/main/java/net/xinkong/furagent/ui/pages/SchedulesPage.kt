package net.xinkong.furagent.ui.pages
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.ui.Button
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import net.xinkong.furagent.data.ScheduleStore
import net.xinkong.furagent.data.ScheduledTask
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.tools.ToolRegistry
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.shared.ui.Radius
import kotlin.time.Duration.Companion.milliseconds

/**
 * 定时任务列表 —— 整屏页面。
 *
 * 每条任务右侧加 Switch：关闭后不注册 alarm（setEnabled 里 cancel），
 * TaskReceiver 触发时也会跳过。任务保留在列表，可随时重开。
 */
/**
 * 定时任务列表。embedded=true 时由功能页宿主提供标题栏与背景，
 * 本页只渲染内容——与桌面端 SchedulesPage(embedded) 一致。
 */
@Composable
fun SchedulesPage(onBack: () -> Unit, embedded: Boolean = false) {
    val context = LocalContext.current
    var refreshKey by remember { mutableIntStateOf(0) }
    var editingTask by remember { mutableStateOf<ScheduledTask?>(null) }
    var showNewTask by remember { mutableStateOf(false) }

    val tasks = remember(refreshKey) { ScheduleStore.list(context) }
    val enabledCount = tasks.count { it.enabled }
    // 嵌入功能页时宿主已申请模糊，这里不重复申请。
    ApplyBackgroundBlur(!embedded)

    PocoPageScaffold(
        topBar = {
            if (embedded) {
                // 宿主（功能页）已有标题栏：这里只放新建按钮，避免双层标题。
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Button(
                        onClick = { showNewTask = true },
                        shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                    ) {
                        Icon(Icons.Default.Add, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.new_task"))
                    }
                }
            } else {
                PocoPageTopBar(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.scheduled_tasks"),
                    subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_total_p_enabled_p2", tasks.size, enabledCount),
                    onBack = onBack,
                    actions = {
                        Button(
                            onClick = { showNewTask = true },
                            shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.new_task"),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                )
            }
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter),
                height = 100.dp,
                alpha = 0.06f
            )
            if (tasks.isEmpty()) {
                PocoEmptyState(
                    icon = Icons.Default.Schedule,
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_scheduled_tasks"),
                    subtitle = "点右上角\"新建\"，或让 AI 帮你设置",
                    modifier = Modifier.fillMaxSize(),
                    action = {
                        Button(
                            onClick = { showNewTask = true },
                            shape = RoundedCornerShape(Radius.SM)
                        ) {
                            Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.new_task"))
                        }
                    }
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(tasks, key = { _, t -> t.id }) { index, t ->
                        var visible by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) {
                            delay((40L * index.coerceAtMost(10)).milliseconds)
                            visible = true
                        }
                        AnimatedVisibility(
                            visible = visible,
                            modifier = Modifier.animateItem(),
                            enter = fadeIn(furSpec(Motion.NORMAL_MS)) + slideInVertically(
                                animationSpec = furSpec(Motion.EXPAND_MS),
                                initialOffsetY = { it / 3 }
                            )
                        ) {
                            ScheduleCard(
                                task = t,
                                onToggleEnabled = { enabled ->
                                    val err = ScheduleStore.setEnabled(context, t.id, enabled)
                                    if (err == null) {
                                        refreshKey++
                                    } else {
                                        notifyToast(context, err)
                                    }
                                },
                                onEdit = { editingTask = t },
                                onDelete = {
                                    ScheduleStore.cancelAlarm(context, t.id)
                                    ScheduleStore.remove(context, t.id)
                                    refreshKey++
                                    ToastBus.undo(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancelled") + "「${t.description}」") {
                                        ScheduleStore.add(context, t)
                                        ScheduleStore.scheduleAlarm(context, t)
                                        refreshKey++
                                    }
                                }
                            )
                        }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    editingTask?.let { task ->
        EditScheduleDialog(
            initial = task,
            onDismiss = { editingTask = null },
            onConfirm = { updated ->
                ScheduleStore.add(context, updated)
                ScheduleStore.scheduleAlarm(context, updated)
                refreshKey++
                editingTask = null
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.saved"))
            }
        )
    }

    if (showNewTask) {
        NewScheduleDialog(
            onDismiss = { showNewTask = false },
            onConfirm = { t ->
                ScheduleStore.add(context, t)
                ScheduleStore.scheduleAlarm(context, t)
                refreshKey++
                showNewTask = false
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.created"))
            }
        )
    }

}


// 定时任务卡片

@Composable
private fun ScheduleCard(
    task: ScheduledTask,
    onToggleEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }
    val time = DateFormats.formatDateTime(task.triggerTime)
    val repeatLabel = when (task.repeatMode) {
        "daily" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.daily")
        "weekly" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.weekly") + task.repeatDays.sorted().joinToString(" ") { d ->
            listOf("日", "一", "二", "三", "四", "五", "六")[d]
        }
        "interval" -> ScheduleStore.formatInterval(task.intervalSeconds)
        "cron" -> "cron: ${task.cronExpression}"
        else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.one_time")
    }
    val title = when (ScheduleStore.normalizeAction(task.action)) {
        "run_command" -> "执行命令：${task.command.take(30)}"
        "notify" -> "通知：${task.notificationTitle.ifBlank { task.description }}"
        "run_workflow" -> "工作流：${task.workflowName}"
        "run_tool" -> "工具：${ToolRegistry.displayName(task.toolName)}"
        "run_agent" -> "AI：${task.prompt.take(30)}"
        else -> "打开 ${task.appName.ifBlank { task.packageName }}"
    }

    PocoCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = if (task.enabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                        },
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (!task.enabled) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(Radius.MICRO))
                                .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled_2"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.8f),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    time,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    repeatLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (task.enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                if (task.conditions.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "条件：${task.conditions.size} 个（${if (task.conditionMode == "or") "任意" else "全部"}满足）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // AI 任务：标出是否绑定了会话（绑定才有上下文，回复会写回该会话）
                if (ScheduleStore.normalizeAction(task.action) == "run_agent") {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (task.sessionId.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.no_session_bound_no_context")
                        else net.xinkong.furagent.shared.i18n.Localization.t("ui.session_bound_has_context_replies_written_back"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            // 启用/禁用开关
            Switch(
                checked = task.enabled,
                onCheckedChange = onToggleEnabled,
                colors = pocoSwitchColors()
            )

            Box {
                IconButton(
                    onClick = { showMenu = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.more"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                CompactDropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.edit")) },
                        onClick = { showMenu = false; onEdit() }
                    )
                    CompactDropdownMenuItem(
                        text = {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancel_task"), color = MaterialTheme.colorScheme.error)
                        },
                        onClick = { showMenu = false; onDelete() }
                    )
                }
            }
        }
    }
}