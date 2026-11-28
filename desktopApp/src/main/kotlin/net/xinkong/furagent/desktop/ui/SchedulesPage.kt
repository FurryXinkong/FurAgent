package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.data.ScheduleStore
import net.xinkong.furagent.desktop.data.ScheduledTask
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.util.DateFormats

/**
 * 定时任务页面（从 Pages.kt 拆分）。
 *
 * 包含 SchedulesPage / EmptyScheduleState / ScheduleCard。
 */

@Composable
fun SchedulesPage(embedded: Boolean = false) {
    var refreshKey by remember { mutableIntStateOf(0) }
    var editingTask by remember { mutableStateOf<ScheduledTask?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    val tasks = remember(refreshKey) { ScheduleStore.list() }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.scheduled_tasks"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_tasks_supports_second_level_polling_p1", tasks.size),
            actions = {
                PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.new_task"), icon = Icons.Default.Add) {
                    editingTask = null; showEditor = true
                }
            }
        )

        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            if (tasks.isEmpty()) {
                EmptyScheduleState(onCreate = { editingTask = null; showEditor = true })
            } else {
                ScrollableColumn(
                    Modifier.widthIn(max = 1400.dp).fillMaxWidth()
                        .padding(
                            horizontal = Spacing.PAGE_H,
                            vertical = Spacing.PAGE_V,
                        ),
                    verticalArrangement = Arrangement.spacedBy(Spacing.CARD_GAP)
                ) {
                    tasks.forEach { t ->
                        AnimatedVisibility(
                            visible = true,
                            enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                                    expandVertically(furSpec(Motion.EXPAND_MS)),
                            exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                                    shrinkVertically(furSpec(Motion.NORMAL_MS))
                        ) {
                            key(t.id) {
                                ScheduleCard(
                                    task = t,
                                    onToggleEnabled = { enabled ->
                                        ScheduleStore.setEnabled(t.id, enabled)
                                        refreshKey++
                                    },
                                    onEdit = { editingTask = t; showEditor = true },
                                    onDelete = {
                                        ScheduleStore.delete(t.id)
                                        refreshKey++
                                        ToastBus.undo(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancelled") + "「${t.description}」") {
                                            ScheduleStore.add(t)
                                            refreshKey++
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEditor) {
        ScheduleEditorDialog(
            initial = editingTask,
            onDismiss = { showEditor = false; editingTask = null },
            onSave = { t -> ScheduleStore.add(t); refreshKey++; showEditor = false; editingTask = null }
        )
    }
}

@Composable
private fun EmptyScheduleState(onCreate: () -> Unit) {
    net.xinkong.furagent.shared.ui.FurEmptyState(
        icon = Icons.Default.Schedule,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_scheduled_tasks"),
        subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.schedule_empty_hint"),
        action = {
            PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.new_task"), icon = Icons.Default.Add) { onCreate() }
        }
    )
}

@Composable
private fun ScheduleCard(
    task: ScheduledTask,
    onToggleEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val repeatLabel = when (task.repeatMode) {
        "interval" -> ScheduleStore.formatInterval(task.intervalSeconds)
        "daily" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.daily")
        "cron" -> "cron: ${task.cronExpression}"
        else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.one_time")
    }
    val actionLabel = when (task.action) {
        "notify" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.send_notification")
        "run_tool" -> "调用工具：${DesktopTools.displayName(task.toolName)}"
        "run_workflow" -> "执行工作流：${task.workflowName}"
        "open_app" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.open_app")
        "run_command" -> "执行命令：${task.command.take(30)}"
        else -> task.action
    }

    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(
                    if (task.enabled) AccentSoft() else CardStrongColor()
                ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.Schedule,
                    contentDescription = null,
                    tint = if (task.enabled) AccentColor() else TextMuted(),
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        task.description.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.no_description") },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (task.enabled) TextPrimary() else TextSecondary(),
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (!task.enabled) {
                        Spacer(Modifier.width(8.dp))
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(Radius.XS))
                                .background(CardStrongColor())
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled_2"),
                                fontSize = 9.sp,
                                color = TextMuted(),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        actionLabel,
                        fontSize = 11.sp,
                        color = if (task.enabled) TextSecondary() else TextMuted()
                    )
                    Text("·", fontSize = 11.sp, color = TextMuted())
                    Text(
                        repeatLabel,
                        fontSize = 11.sp,
                        color = if (task.enabled) AccentColor() else TextMuted()
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    "下次：${DateFormats.formatDateTime(task.triggerTime)}",
                    fontSize = 11.sp,
                    color = TextMuted()
                )
                if (task.conditions.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "条件：${task.conditions.size} 个（${if (task.conditionMode == "or") "任意" else "全部"}满足）",
                        fontSize = 11.sp,
                        color = TextMuted()
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            Switch(
                checked = task.enabled,
                onCheckedChange = onToggleEnabled,
                colors = glassSwitchColors()
            )

            Spacer(Modifier.width(4.dp))

            IconActionButton(Icons.Default.Edit, onEdit, tint = TextSecondary())
            IconActionButton(Icons.Default.Delete, onDelete, tint = ErrorColor())
        }
    }
}