package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.FurSectionTitle
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.data.ScheduleStore
import net.xinkong.furagent.desktop.data.ScheduledTask
import net.xinkong.furagent.desktop.data.WorkflowStore
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.TaskCondition
import java.util.*

// 定时任务编辑器

@Composable
fun ScheduleEditorDialog(
    initial: ScheduledTask?,
    onDismiss: () -> Unit,
    onSave: (ScheduledTask) -> Unit
) {
    val sdf = DateFormats.dateTimeFormatter()

    var description by remember { mutableStateOf(initial?.description ?: "") }
    var action by remember { mutableStateOf(initial?.action ?: "notify") }
    var repeatMode by remember { mutableStateOf(initial?.repeatMode ?: "once") }
    var triggerText by remember {
        mutableStateOf(
            if (initial != null) sdf.format(Date(initial.triggerTime))
            else sdf.format(Date(System.currentTimeMillis() + 60_000L))
        )
    }
    var intervalText by remember {
        mutableStateOf(if ((initial?.intervalSeconds ?: 0) > 0) initial!!.intervalSeconds.toString() else "60")
    }
    var cronText by remember { mutableStateOf(initial?.cronExpression ?: "") }

    var toolName by remember { mutableStateOf(initial?.toolName ?: "") }
    var toolArgs by remember { mutableStateOf(initial?.toolArgs ?: "{}") }
    var workflowName by remember { mutableStateOf(initial?.workflowName ?: "") }
    var appPath by remember { mutableStateOf(initial?.appPath ?: "") }
    var command by remember { mutableStateOf(initial?.command ?: "") }
    var notifTitle by remember { mutableStateOf(initial?.notificationTitle ?: "") }
    var notifContent by remember { mutableStateOf(initial?.notificationContent ?: "") }
    var agentPrompt by remember { mutableStateOf(initial?.prompt ?: "") }
    var agentSessionId by remember { mutableStateOf(initial?.sessionId ?: "") }

    var conditions by remember { mutableStateOf(initial?.conditions ?: emptyList()) }
    var conditionMode by remember { mutableStateOf(initial?.conditionMode ?: "and") }
    var skipIfNotMet by remember { mutableStateOf(initial?.skipIfNotMet ?: true) }

    // 启用状态（新建默认 true）
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }

    var errorMsg by remember { mutableStateOf<String?>(null) }
    var editingConditionIndex by remember { mutableIntStateOf(-1) }
    var editingCondition by remember { mutableStateOf<TaskCondition?>(null) }

    GlassDialog(
        title = if (initial == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.new_scheduled_task") else net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_scheduled_task"),
        onDismiss = onDismiss,
        fullScreen = true,
        width = 640.dp,
        content = {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                GlassTextField(
                    description, { description = it; errorMsg = null },
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.task_description"), placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_remind_me_to_drink_water_every_hour")
                )

                // 启用开关
                GlassSwitchRow(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.enable_this_task"),
                    if (enabled) net.xinkong.furagent.shared.i18n.Localization.t("ui.the_task_will_run_as_scheduled") else "任务暂时不执行，但仍保留在列表里",
                    enabled
                ) { enabled = it }

                Spacer(Modifier.height(4.dp))
                FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.trigger_method"))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RepeatChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.one_time"), "once", repeatMode) { repeatMode = it }
                    RepeatChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.interval"), "interval", repeatMode) { repeatMode = it }
                    RepeatChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.daily"), "daily", repeatMode) { repeatMode = it }
                    RepeatChip("cron", "cron", repeatMode) { repeatMode = it }
                }

                if (repeatMode == "interval") {
                    GlassTextField(
                        intervalText,
                        { intervalText = it.filter { c -> c.isDigit() } },
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.interval_seconds_min_1"),
                        placeholder = "60"
                    )
                    val sec = intervalText.toIntOrNull() ?: 0
                    if (sec > 0) {
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.i_e_p_p1", ScheduleStore.formatInterval(sec)))
                    }
                }

                if (repeatMode == "cron") {
                    GlassTextField(
                        cronText, { cronText = it },
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.cron_expression_5_fields_min_hour_day_month_weekday"),
                        placeholder = "0 9 * * *"
                    )
                    HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.example_0_9_9_00_daily_5_every_5_min"))
                } else {
                    GlassTextField(
                        triggerText, { triggerText = it },
                        label = if (repeatMode == "interval") net.xinkong.furagent.shared.i18n.Localization.t("ui.first_trigger_time") else net.xinkong.furagent.shared.i18n.Localization.t("ui.trigger_time"),
                        placeholder = "yyyy-MM-dd HH:mm:ss"
                    )
                }

                Spacer(Modifier.height(4.dp))
                FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.action_2"))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ActionChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.notification"), "notify", action) { action = it }
                    ActionChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools"), "run_tool", action) { action = it }
                    ActionChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.workflow"), "run_workflow", action) { action = it }
                    ActionChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.app"), "open_app", action) { action = it }
                    ActionChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.command"), "run_command", action) { action = it }
                    ActionChip("AI", "run_agent", action) { action = it }
                }

                when (action) {
                    "notify" -> {
                        GlassTextField(
                            notifTitle, { notifTitle = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.notification_title"), placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.furagent_reminder")
                        )
                        GlassTextField(
                            notifContent, { notifContent = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.notification_content"), placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.time_to_drink_water"),
                            singleLine = false, minLines = 2
                        )
                    }
                    "run_tool" -> {
                        ToolPicker(toolName) { toolName = it }
                        GlassTextField(
                            toolArgs, { toolArgs = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_parameters_json"),
                            placeholder = "{}",
                            singleLine = false, minLines = 2, maxLines = 4, monospace = true
                        )
                        HintText("例：{\"path\":\"/tmp/a.txt\",\"content\":\"hi\"}")
                    }
                    "run_workflow" -> {
                        val workflows = remember { WorkflowStore.list() }
                        if (workflows.isEmpty()) {
                            HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_workflows_yet_create_one_in_settings"))
                        } else {
                            var expanded by remember { mutableStateOf(false) }
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_workflow"), fontSize = 12.sp, color = TextSecondary())
                            Box {
                                SecondaryButton(
                                    workflowName.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.select") },
                                    onClick = { expanded = true },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                CompactDropdownMenu(
                                    expanded = expanded,
                                    onDismissRequest = { expanded = false },
                                    containerColor = CardColor()
                                ) {
                                    workflows.forEach { w ->
                                        CompactDropdownMenuItem(
                                            text = { Text(w.name, fontSize = 12.sp) },
                                            onClick = { workflowName = w.name; expanded = false }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    "open_app" -> {
                        GlassTextField(
                            appPath, { appPath = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.app_path_or_command"),
                            placeholder = "C:\\Program Files\\...\\app.exe"
                        )
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.on_windows_use_a_full_exe_path_or_a_system_command_like_note"))
                    }
                    "run_command" -> {
                        GlassTextField(
                            command, { command = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.shell_command"),
                            placeholder = "echo hello >> log.txt",
                            singleLine = false, minLines = 2, maxLines = 4, monospace = true
                        )
                    }
                    "run_agent" -> {
                        GlassTextField(
                            agentPrompt, { agentPrompt = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.content_to_send_to_ai_prompt"),
                            placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_summarize_today_tasks_and_remind_me"),
                            singleLine = false, minLines = 2, maxLines = 4
                        )
                        val sessions = remember { DesktopSessionStore.list() }
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.write_result_to_conversation_optional"), fontSize = 12.sp, color = TextSecondary())
                        Box {
                            var sessionExpanded by remember { mutableStateOf(false) }
                            val boundTitle = sessions.firstOrNull { it.id == agentSessionId }?.title
                            SecondaryButton(
                                boundTitle?.let { "已绑定：$it" } ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.unbound_notification_only"),
                                onClick = { sessionExpanded = true },
                                modifier = Modifier.fillMaxWidth()
                            )
                            CompactDropdownMenu(
                                expanded = sessionExpanded,
                                onDismissRequest = { sessionExpanded = false },
                                containerColor = CardColor()
                            ) {
                                CompactDropdownMenuItem(
                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.unbound_notification_only"), fontSize = 12.sp) },
                                    onClick = { agentSessionId = ""; sessionExpanded = false }
                                )
                                sessions.forEach { s ->
                                    CompactDropdownMenuItem(
                                        text = { Text(s.title, fontSize = 12.sp) },
                                        onClick = { agentSessionId = s.id; sessionExpanded = false }
                                    )
                                }
                            }
                        }
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.when_bound_ai_replies_are_appended_as_assistant_messages_oth"))
                    }
                }

                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.trigger_condition"))
                    Spacer(Modifier.weight(1f))
                    SecondaryButton(net.xinkong.furagent.shared.i18n.Localization.t("common.add"), onClick = {
                        editingConditionIndex = -1
                        editingCondition = TaskCondition(type = "time_between")
                    })
                }

                if (conditions.isEmpty()) {
                    HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_condition_run_on_every_trigger"))
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        RepeatChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.all_satisfied"), "and", conditionMode) { conditionMode = it }
                        RepeatChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.any_satisfied"), "or", conditionMode) { conditionMode = it }
                    }
                    conditions.forEachIndexed { i, c ->
                        key("cond_$i") {
                            AnimatedVisibility(
                                visible = true,
                                enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                                        expandVertically(furSpec(Motion.NORMAL_MS)),
                                exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                                        shrinkVertically(furSpec(Motion.QUICK_MS))
                            ) {
                                GlassCard(padding = PaddingValues(10.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(conditionLabel(c), fontSize = 12.sp, color = TextPrimary())
                                        }
                                        IconActionButton(Icons.Default.Edit, {
                                            editingConditionIndex = i
                                            editingCondition = c
                                        }, size = 24.dp)
                                        IconActionButton(Icons.Default.Close, {
                                            conditions = conditions.toMutableList().also { it.removeAt(i) }
                                        }, tint = ErrorColor(), size = 24.dp)
                                    }
                                }
                            }
                        }
                    }
                    GlassSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.skip_this_run_when_conditions_are_not_met"), null, skipIfNotMet) { skipIfNotMet = it }
                }

                // 条件编辑器就地展开，取代原来的二级模态弹窗。
                AnimatedVisibility(visible = editingCondition != null,
                    enter = fadeIn(furSpec(Motion.QUICK_MS)) + expandVertically(furSpec(Motion.NORMAL_MS)),
                    exit = fadeOut(furSpec(Motion.QUICK_MS)) + shrinkVertically(furSpec(Motion.QUICK_MS))
                ) {
                    editingCondition?.let { cond ->
                        ConditionEditorCard(
                            initial = cond,
                            onDismiss = { editingCondition = null; editingConditionIndex = -1 },
                            onSave = { newCond ->
                                conditions = if (editingConditionIndex >= 0) {
                                    conditions.toMutableList().also { it[editingConditionIndex] = newCond }
                                } else conditions + newCond
                                editingCondition = null
                                editingConditionIndex = -1
                            }
                        )
                    }
                }

                AnimatedVisibility(
                    visible = errorMsg != null,
                    enter = fadeIn(furSpec(Motion.QUICK_MS)) + expandVertically(furSpec(Motion.NORMAL_MS)),
                    exit = fadeOut(furSpec(Motion.QUICK_MS)) + shrinkVertically(furSpec(Motion.QUICK_MS))
                ) {
                    Text(errorMsg ?: "", color = ErrorColor(), fontSize = 12.sp)
                }
            }
        },
        actions = {
            TextButton(onClick = { EditorPageBus.close() }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), color = TextSecondary()) }
            TextButton(onClick = {
                val parsed = try { sdf.parse(triggerText)?.time } catch (_: Exception) { null }
                val intervalSec = intervalText.toIntOrNull() ?: 0

                when {
                    description.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.description_cannot_be_empty")
                    repeatMode != "cron" && parsed == null -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_time_format")
                    repeatMode == "interval" && intervalSec < ScheduleStore.MIN_INTERVAL_SECONDS ->
                        errorMsg = "间隔不能小于 ${ScheduleStore.MIN_INTERVAL_SECONDS} 秒"
                    repeatMode == "cron" && cronText.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_cron_expression")
                    action == "run_tool" && toolName.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_a_tool")
                    action == "run_workflow" && workflowName.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_a_workflow")
                    action == "open_app" && appPath.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_the_app_path")
                    action == "run_command" && command.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_command")
                    action == "run_agent" && agentPrompt.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_the_content_to_send_to_ai")
                    else -> {
                        val triggerTime = when (repeatMode) {
                            "interval" -> parsed ?: System.currentTimeMillis()
                            "cron" -> System.currentTimeMillis() + 60_000L
                            else -> parsed ?: System.currentTimeMillis()
                        }
                        val task = ScheduledTask(
                            id = initial?.id ?: ScheduleStore.newId(),
                            triggerTime = triggerTime,
                            repeatMode = repeatMode,
                            intervalSeconds = if (repeatMode == "interval") intervalSec else 0,
                            cronExpression = if (repeatMode == "cron") cronText else "",
                            action = action,
                            toolName = if (action == "run_tool") toolName else "",
                            toolArgs = if (action == "run_tool") toolArgs else "",
                            workflowName = if (action == "run_workflow") workflowName else "",
                            appPath = if (action == "open_app") appPath else "",
                            command = if (action == "run_command") command else "",
                            notificationTitle = if (action == "notify") notifTitle else "",
                            notificationContent = if (action == "notify") notifContent else "",
                            prompt = if (action == "run_agent") agentPrompt else "",
                            sessionId = if (action == "run_agent") agentSessionId else "",
                            conditions = conditions,
                            conditionMode = conditionMode,
                            skipIfNotMet = skipIfNotMet,
                            enabled = enabled,
                            description = description
                        )
                        onSave(task)
                        EditorPageBus.close()
                    }
                }
            }, shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save"), fontWeight = FontWeight.SemiBold)
            }
        }
    )

}

// Chip —— 薄包装，实际渲染复用公共库 GlassChip（Glass.kt）

@Composable
private fun RowScope.RepeatChip(
    label: String, value: String, current: String, onChange: (String) -> Unit
) {
    GlassChip(label, value == current, Modifier.weight(1f)) { onChange(value) }
}

@Composable
private fun RowScope.ActionChip(
    label: String, value: String, current: String, onChange: (String) -> Unit
) {
    GlassChip(label, value == current, Modifier.weight(1f)) { onChange(value) }
}

// 工具选择器

@Composable
private fun ToolPicker(currentTool: String, onChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools"), fontSize = 12.sp, color = TextSecondary())
    Box {
        SecondaryButton(
            if (currentTool.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.select_tool") else DesktopTools.displayName(currentTool),
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth()
        )
        CompactDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = CardColor(),
            modifier = Modifier.heightIn(max = 400.dp)
        ) {
            DesktopTools.TOOLS.forEach { t ->
                CompactDropdownMenuItem(
                    text = {
                        Column {
                            Text(t.displayName, fontSize = 12.sp, color = TextPrimary())
                            Text(
                                t.name,
                                fontSize = 10.sp,
                                color = TextMuted(),
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    },
                    onClick = { onChange(t.name); expanded = false }
                )
            }
        }
    }
}

// 条件描述

private fun conditionLabel(c: TaskCondition): String {
    val label = net.xinkong.furagent.shared.i18n.Localization.t(
        net.xinkong.furagent.shared.ui.ConditionUi.labelKey(c.type)
    )
    return "$label：${net.xinkong.furagent.shared.ui.ConditionUi.display(c.type, c.value)}"
}

// 条件编辑器

@Composable
private fun ConditionEditorCard(
    initial: TaskCondition,
    onDismiss: () -> Unit,
    onSave: (TaskCondition) -> Unit
) {
    var type by remember { mutableStateOf(initial.type.ifBlank { "time_between" }) }
    var value by remember { mutableStateOf(initial.value) }
    var operator by remember { mutableStateOf(
        if (initial.type == "battery_level" && initial.operator == "eq") "lte" else initial.operator
    ) }
    var weekdays by remember {
        mutableStateOf(initial.value.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet())
    }

    GlassCard(padding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_condition"), fontSize = 13.sp,
                    color = TextPrimary(), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                IconActionButton(Icons.Default.Close, onDismiss, tint = TextSecondary(), size = 22.dp)
            }
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_type"), fontSize = 12.sp, color = TextSecondary())
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                net.xinkong.furagent.shared.ui.ConditionUi.visibleTypes.forEach { key ->
                    val hintKey = net.xinkong.furagent.shared.ui.ConditionUi.hintKey(key)
                    ConditionTypeRow(
                        net.xinkong.furagent.shared.i18n.Localization.t(
                            net.xinkong.furagent.shared.ui.ConditionUi.labelKey(key)
                        ),
                        key,
                        if (hintKey == null) "" else net.xinkong.furagent.shared.i18n.Localization.t(hintKey),
                        type
                    ) { picked ->
                        type = picked
                        operator = if (picked == "battery_level") "lte" else "eq"
                        if (picked == "weekday_in") value = weekdays.sorted().joinToString(",")
                        if (net.xinkong.furagent.shared.ui.ConditionUi.isBoolean(picked) && value.isBlank()) value = "true"
                    }
                }
            }

            when {
                net.xinkong.furagent.shared.ui.ConditionUi.isBoolean(type) -> {
                    GlassSwitchRow(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_yes"),
                        null,
                        value.lowercase() in setOf("true", "1", "yes", "是", "on")
                    ) { on -> value = if (on) "true" else "false" }
                }
                type == "weekday_in" -> {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_weekdays_hint"),
                        fontSize = 12.sp, color = TextSecondary()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        (1..7).forEach { d ->
                            val on = d in weekdays
                            Button(onClick = {
                                weekdays = if (on) weekdays - d else weekdays + d
                                value = weekdays.sorted().joinToString(",")
                            }) {
                                Text(
                                    "周" + ("一二三四五六日".getOrNull(d - 1)?.toString() ?: ""),
                                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }
                else -> {
                    val hintKey = net.xinkong.furagent.shared.ui.ConditionUi.hintKey(type)
                    GlassTextField(
                        value, { value = it },
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_value"),
                        placeholder = if (hintKey == null) "" else net.xinkong.furagent.shared.i18n.Localization.t(hintKey)
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), color = TextSecondary()) }
                Button(
                    onClick = {
                        if (value.isNotBlank()) {
                            onSave(TaskCondition(type = type, operator = operator, value = value))
                        }
                    },
                    enabled = value.isNotBlank(),
                    shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.confirm"), fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
private fun ConditionTypeRow(
    label: String, typeValue: String, hint: String, current: String,
    onSelect: (String) -> Unit
) {
    val selected = current == typeValue
    val bg by animateColorAsState(
        if (selected) AccentSoft() else CardColor(),
        furSpec(Motion.QUICK_MS), label = "condTypeRowBg"
    )
    val borderColor by animateColorAsState(
        if (selected) AccentColor() else BorderColor(),
        furSpec(Motion.QUICK_MS), label = "condTypeRowBorder"
    )

    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ItemRadius))
            .background(bg)
            .border(
                net.xinkong.furagent.shared.ui.FurUi.BorderWidth,
                borderColor,
                RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ItemRadius)
            )
            .clickable { onSelect(typeValue) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                fontSize = 13.sp,
                color = TextPrimary(),
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
            )
            Text(
                hint,
                fontSize = net.xinkong.furagent.shared.ui.FurUi.CaptionText,
                color = TextMuted()
            )
        }
        if (selected) {
            Icon(
                Icons.Default.CheckCircle,
                contentDescription = null,
                tint = AccentColor(),
                modifier = Modifier.size(18.dp)
            )
        }
    }
}