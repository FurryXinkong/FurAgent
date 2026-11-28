package net.xinkong.furagent.ui
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.data.*
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.TaskCondition
import net.xinkong.furagent.tools.ToolRegistry
import net.xinkong.furagent.shared.ui.Radius
import java.util.*

// 编辑模型对话框

@Composable
fun EditModelDialog(
    title: String,
    initial: ModelProfile,
    onDismiss: () -> Unit,
    onConfirm: (ModelProfile) -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var model by remember { mutableStateOf(initial.model) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var keyRevealed by remember { mutableStateOf(false) }
    var supportsThinking by remember { mutableStateOf(initial.supportsThinking) }
    var supportsVision by remember { mutableStateOf(initial.supportsVision) }
    var protocol by remember { mutableStateOf(initial.protocol.ifBlank { "openai" }) }
    var balanceUrl by remember { mutableStateOf(initial.balanceUrl) }
    val isImageModel = initial.kind == "image"

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        shape = RoundedCornerShape(Radius.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.display_name")) },
                    placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_local_ollama")) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    shape = RoundedCornerShape(Radius.SM),
                    colors = pocoFieldColors()
                )
                OutlinedTextField(
                    value = baseUrl, onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    placeholder = { Text("https://api.xiaomimimo.com/v1") },
                    modifier = Modifier.fillMaxWidth(), singleLine = false, maxLines = 3,
                    shape = RoundedCornerShape(Radius.SM),
                    colors = pocoFieldColors()
                )
                if (!isImageModel) {
                    // 协议选择：同一个服务商可能同时提供两种兼容协议
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.api_protocol"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.openai_uses_chat_completions_anthropic_uses_v1_messages") +
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.filling_in_only_a_version_like_v1_auto_completes_the_path"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("openai" to net.xinkong.furagent.shared.i18n.Localization.t("ui.openai_format"), "anthropic" to net.xinkong.furagent.shared.i18n.Localization.t("ui.anthropic_format"))
                                .forEach { (value, label) ->
                                    val selected = protocol == value
                                    OutlinedButton(
                                        onClick = { protocol = value },
                                        shape = RoundedCornerShape(Radius.SM),
                                        colors = if (selected) {
                                            ButtonDefaults.outlinedButtonColors(
                                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                        } else {
                                            ButtonDefaults.outlinedButtonColors()
                                        }
                                    ) { Text(label) }
                                }
                        }
                    }
                }
                OutlinedTextField(
                    value = model, onValueChange = { model = it },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.model_name")) },
                    placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_qwen2_5_7b")) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    shape = RoundedCornerShape(Radius.SM),
                    colors = pocoFieldColors()
                )
                OutlinedTextField(
                    value = apiKey, onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.sk_or_leave_blank")) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    shape = RoundedCornerShape(Radius.SM),
                    colors = pocoFieldColors(),
                    visualTransformation = if (keyRevealed) VisualTransformation.None
                        else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { keyRevealed = !keyRevealed }) {
                            Icon(
                                if (keyRevealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (keyRevealed) net.xinkong.furagent.shared.i18n.Localization.t("ui.hide") else net.xinkong.furagent.shared.i18n.Localization.t("ui.show")
                            )
                        }
                    }
                )
                OutlinedTextField(
                    value = balanceUrl, onValueChange = { balanceUrl = it },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.balance_url")) },
                    placeholder = { Text("https://api.deepseek.com/user/balance") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    shape = RoundedCornerShape(Radius.SM), colors = pocoFieldColors()
                )
                if (!isImageModel) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { supportsThinking = !supportsThinking },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = supportsThinking,
                        onCheckedChange = { supportsThinking = it }
                    )
                    Spacer(Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.supports_deep_thinking"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.when_off_hides_the_deep_thinking_toggle_e_g_non_thinking_dee"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { supportsVision = !supportsVision },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = supportsVision,
                        onCheckedChange = { supportsVision = it }
                    )
                    Spacer(Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.supports_image_input_multimodal"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.when_off_disables_screenshot_view_image_tools_and_rejects_ma"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // 模型名允许为空：用户只填了裸 base（如 https://api.xiaomimimo.com/v1）时，
                // 保存后会自动探测 /models 并弹窗批量添加。
                // 旧逻辑要求 model 非空，导致点保存毫无反应，探测永远不触发。
                if (name.isNotBlank() && baseUrl.isNotBlank()) {
                    onConfirm(initial.copy(
                        name = name.trim(),
                        apiKey = apiKey.trim(),
                        baseUrl = baseUrl.trim(),
                        model = model.trim(),
                        supportsThinking = supportsThinking,
                        supportsVision = supportsVision,
                        // 采样参数已移到「会话设置」弹窗，这里保留原值不要覆盖。
                        temperature = initial.temperature,
                        presencePenalty = initial.presencePenalty,
                        frequencyPenalty = initial.frequencyPenalty,
                        protocol = protocol,
                        balanceUrl = balanceUrl.trim()
                    ))
                }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) } }
    )
}

// 编辑定时任务对话框

@Composable
fun EditScheduleDialog(
    initial: ScheduledTask,
    onDismiss: () -> Unit,
    onConfirm: (ScheduledTask) -> Unit
) {
    val sdf = DateFormats.dateTimeFormatter()
    var timeText by remember { mutableStateOf(sdf.format(Date(initial.triggerTime))) }
    var timeError by remember { mutableStateOf<String?>(null) }
    var repeatMode by remember { mutableStateOf(initial.repeatMode) }
    var repeatDays by remember { mutableStateOf(initial.repeatDays) }
    var intervalText by remember {
        mutableStateOf(
            if (initial.intervalSeconds > 0) initial.intervalSeconds.toString()
            else "60"
        )
    }

    // 启用状态
    var enabled by remember { mutableStateOf(initial.enabled) }
    var conditions by remember { mutableStateOf(initial.conditions) }
    var condTypeDraft by remember { mutableStateOf("time_between") }
    var condValueDraft by remember { mutableStateOf("") }
    var condExpanded by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        shape = RoundedCornerShape(Radius.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_scheduled_task")) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 触发条件：只暴露普通人能填写的条件，技术型条件由后端继续支持
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.trigger_conditions"),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (conditions.isEmpty()) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.no_conditions_run_every_time"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        conditions.forEachIndexed { idx, c ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t(
                                        net.xinkong.furagent.shared.ui.ConditionUi.labelKey(c.type)
                                    ),
                                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)
                                )
                                Text(
                                    net.xinkong.furagent.shared.ui.ConditionUi.display(
                                        c.type, c.value
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                IconButton(onClick = { conditions = conditions.filterIndexed { i, _ -> i != idx } }) {
                                    Icon(Icons.Default.Delete, net.xinkong.furagent.shared.i18n.Localization.t("common.delete"))
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            OutlinedButton(onClick = { condExpanded = true }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(Radius.SM)) {
                                Text(condTypeDraft, maxLines = 1)
                            }
                            CompactDropdownMenu(expanded = condExpanded, onDismissRequest = { condExpanded = false }) {
                                net.xinkong.furagent.shared.ui.ConditionUi.visibleTypes.forEach { k ->
                                    CompactDropdownMenuItem(
                                        text = {
                                            Text(net.xinkong.furagent.shared.i18n.Localization.t(
                                                net.xinkong.furagent.shared.ui.ConditionUi.labelKey(k)
                                            ))
                                        },
                                        onClick = {
                                            condTypeDraft = k
                                            if (net.xinkong.furagent.shared.ui.ConditionUi.isBoolean(k) && condValueDraft.isBlank()) {
                                                condValueDraft = "true"
                                            }
                                            condExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                        if (net.xinkong.furagent.shared.ui.ConditionUi.isBoolean(condTypeDraft)) {
                            Row(
                                Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_yes"),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = condValueDraft.equals("true", ignoreCase = true),
                                    onCheckedChange = { condValueDraft = if (it) "true" else "false" }
                                )
                            }
                        } else {
                            val hintKey = net.xinkong.furagent.shared.ui.ConditionUi.hintKey(condTypeDraft)
                            OutlinedTextField(
                                condValueDraft, { condValueDraft = it },
                                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_value")) },
                                placeholder = if (hintKey == null) null else {
                                    { Text(net.xinkong.furagent.shared.i18n.Localization.t(hintKey)) }
                                },
                                modifier = Modifier.weight(1f), singleLine = true,
                                shape = RoundedCornerShape(Radius.SM), colors = pocoFieldColors()
                            )
                        }
                        Button(
                            onClick = {
                                if (condValueDraft.isNotBlank()) {
                                    conditions = conditions + TaskCondition(type = condTypeDraft, value = condValueDraft.trim())
                                    condValueDraft = ""
                                }
                            },
                            enabled = condValueDraft.isNotBlank(),
                            shape = RoundedCornerShape(Radius.SM)
                        ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.add")) }
                    }
                }

                Column {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.goal"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    val target = when (initial.action) {
                        "run_command", "run_cron" -> initial.command
                        else -> initial.appName.ifBlank { initial.packageName }
                    }
                    Text(
                        target,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                // 启用开关
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { enabled = !enabled },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.enable_this_task"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (enabled) net.xinkong.furagent.shared.i18n.Localization.t("ui.the_task_will_run_as_scheduled") else net.xinkong.furagent.shared.i18n.Localization.t("ui.the_task_is_paused_but_remains_in_the_list"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        colors = pocoSwitchColors()
                    )
                }

                OutlinedTextField(
                    value = timeText,
                    onValueChange = { timeText = it; timeError = null },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.first_trigger_time")) },
                    placeholder = { Text("yyyy-MM-dd HH:mm:ss") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(Radius.SM),
                    isError = timeError != null,
                    supportingText = timeError?.let { { Text(it) } },
                    colors = pocoFieldColors()
                )
                Column {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.repeat"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.one_time"), "once", repeatMode) { repeatMode = it }
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.daily"), "daily", repeatMode) { repeatMode = it }
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.weekly"), "weekly", repeatMode) { repeatMode = it }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.interval"), "interval", repeatMode) { repeatMode = it }
                    }
                }

                AnimatedVisibility(
                    visible = repeatMode == "interval",
                    enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.NORMAL_MS)),
                    exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                ) {
                    Column {
                        OutlinedTextField(
                            value = intervalText,
                            onValueChange = { intervalText = it.filter { c -> c.isDigit() } },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.interval_s")) },
                            placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.min_1_second")) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                        Spacer(Modifier.height(4.dp))
                        val sec = intervalText.toIntOrNull() ?: 0
                        Text(
                            if (sec > 0) "即：${ScheduleStore.formatInterval(sec)}"
                            else net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_positive_integer_number_of_seconds"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.tip_intervals_under_60_seconds_may_be_delayed_by_several_min"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                    }
                }

                AnimatedVisibility(
                    visible = repeatMode == "weekly",
                    enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.NORMAL_MS)),
                    exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                ) {
                    Column {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.day_of_week"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("日", "一", "二", "三", "四", "五", "六").forEachIndexed { idx, label ->
                                val sel = repeatDays.contains(idx)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .widthIn(max = 36.dp)
                                        .aspectRatio(1f)
                                        .clip(CircleShape)
                                        .background(
                                            if (sel) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        )
                                        .clickable {
                                            repeatDays = if (sel) repeatDays - idx else repeatDays + idx
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        label,
                                        fontSize = 13.sp,
                                        color = if (sel) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsed = try { sdf.parse(timeText)?.time } catch (_: Exception) { null }
                val sec = intervalText.toIntOrNull() ?: 0
                when {
                    parsed == null -> {
                        timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_time_format_use_yyyy_mm_dd_hh_mm_ss")
                    }
                    repeatMode == "interval" && sec < ScheduleStore.MIN_INTERVAL_SECONDS -> {
                        timeError = "间隔不能小于 ${ScheduleStore.MIN_INTERVAL_SECONDS} 秒"
                    }
                    repeatMode == "interval" && sec > ScheduleStore.MAX_INTERVAL_SECONDS -> {
                        timeError = "间隔不能超过 ${ScheduleStore.MAX_INTERVAL_SECONDS} 秒（30 天）"
                    }
                    repeatMode == "weekly" && repeatDays.isEmpty() -> {
                        timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.weekly_mode_requires_at_least_one_day")
                    }
                    else -> {
                        val interval = if (repeatMode == "interval") sec else 0
                        onConfirm(initial.copy(
                            triggerTime = parsed,
                            repeatMode = repeatMode,
                            repeatDays = if (repeatMode == "weekly") repeatDays else emptyList(),
                            intervalSeconds = interval,
                            enabled = enabled,
                            conditions = conditions
                        ))
                    }
                }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) } }
    )
}


// 新建定时任务对话框

// 新建默认 enabled=true，不加开关（想关的用户建完到列表里关即可）。

/**
 * 新建定时任务。
 *
 * 与桌面端对齐 旧版只支持「打开应用 / Shell 命令」两种动作、
 * 「单次 / 间隔」两种重复，而 ScheduleStore 和 TaskExecutionService
 * 早就支持 notify / run_tool / run_workflow / run_agent 和 daily / weekly / cron。
 * 结果就是：用户在安卓上根本建不出 AI 定时任务，只能靠 AI 自己调工具建。
 *
 * 现在动作和重复方式全部对齐桌面端 ScheduleEditorDialog。
 */
@Composable
fun NewScheduleDialog(
    onDismiss: () -> Unit,
    onConfirm: (ScheduledTask) -> Unit
) {
    val context = LocalContext.current
    val sdf = DateFormats.dateTimeFormatter()

    var description by remember { mutableStateOf("") }
    var action by remember { mutableStateOf("notify") }
    var packageName by remember { mutableStateOf("") }
    var appName by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var notifTitle by remember { mutableStateOf("") }
    var notifContent by remember { mutableStateOf("") }
    var toolName by remember { mutableStateOf("") }
    var toolArgs by remember { mutableStateOf("{}") }
    var workflowName by remember { mutableStateOf("") }
    var agentPrompt by remember { mutableStateOf("") }
    var agentSessionId by remember { mutableStateOf("") }
    var conditions by remember { mutableStateOf(emptyList<TaskCondition>()) }
    var condTypeDraft by remember { mutableStateOf("time_between") }
    var condValueDraft by remember { mutableStateOf("") }
    var condExpanded by remember { mutableStateOf(false) }

    var timeText by remember {
        mutableStateOf(sdf.format(Date(System.currentTimeMillis() + 60_000L)))
    }
    var timeError by remember { mutableStateOf<String?>(null) }
    var repeatMode by remember { mutableStateOf("once") }
    var intervalText by remember { mutableStateOf("60") }
    var cronText by remember { mutableStateOf("") }
    var repeatDays by remember { mutableStateOf(emptyList<Int>()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        shape = RoundedCornerShape(Radius.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.new_scheduled_task")) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = description, onValueChange = { description = it; timeError = null },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.task_description")) },
                    placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_remind_me_to_drink_water_every_morning")) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    shape = RoundedCornerShape(Radius.SM),
                    colors = pocoFieldColors()
                )

                // 触发条件：只暴露普通人能填写的条件，技术型条件由后端继续支持
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.trigger_conditions"),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (conditions.isEmpty()) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.no_conditions_run_every_time"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        conditions.forEachIndexed { idx, c ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t(
                                        net.xinkong.furagent.shared.ui.ConditionUi.labelKey(c.type)
                                    ),
                                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)
                                )
                                Text(
                                    net.xinkong.furagent.shared.ui.ConditionUi.display(
                                        c.type, c.value
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                IconButton(onClick = { conditions = conditions.filterIndexed { i, _ -> i != idx } }) {
                                    Icon(Icons.Default.Delete, net.xinkong.furagent.shared.i18n.Localization.t("common.delete"))
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            OutlinedButton(onClick = { condExpanded = true }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(Radius.SM)) {
                                Text(condTypeDraft, maxLines = 1)
                            }
                            CompactDropdownMenu(expanded = condExpanded, onDismissRequest = { condExpanded = false }) {
                                net.xinkong.furagent.shared.ui.ConditionUi.visibleTypes.forEach { k ->
                                    CompactDropdownMenuItem(
                                        text = {
                                            Text(net.xinkong.furagent.shared.i18n.Localization.t(
                                                net.xinkong.furagent.shared.ui.ConditionUi.labelKey(k)
                                            ))
                                        },
                                        onClick = {
                                            condTypeDraft = k
                                            if (net.xinkong.furagent.shared.ui.ConditionUi.isBoolean(k) && condValueDraft.isBlank()) {
                                                condValueDraft = "true"
                                            }
                                            condExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                        if (net.xinkong.furagent.shared.ui.ConditionUi.isBoolean(condTypeDraft)) {
                            Row(
                                Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_yes"),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = condValueDraft.equals("true", ignoreCase = true),
                                    onCheckedChange = { condValueDraft = if (it) "true" else "false" }
                                )
                            }
                        } else {
                            val hintKey = net.xinkong.furagent.shared.ui.ConditionUi.hintKey(condTypeDraft)
                            OutlinedTextField(
                                condValueDraft, { condValueDraft = it },
                                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.condition_value")) },
                                placeholder = if (hintKey == null) null else {
                                    { Text(net.xinkong.furagent.shared.i18n.Localization.t(hintKey)) }
                                },
                                modifier = Modifier.weight(1f), singleLine = true,
                                shape = RoundedCornerShape(Radius.SM), colors = pocoFieldColors()
                            )
                        }
                        Button(
                            onClick = {
                                if (condValueDraft.isNotBlank()) {
                                    conditions = conditions + TaskCondition(type = condTypeDraft, value = condValueDraft.trim())
                                    condValueDraft = ""
                                }
                            },
                            enabled = condValueDraft.isNotBlank(),
                            shape = RoundedCornerShape(Radius.SM)
                        ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.add")) }
                    }
                }

                // 动作
                Column {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.action_2"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.notification"), "notify", action) { action = it }
                        RepeatOption("AI", "run_agent", action) { action = it }
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools"), "run_tool", action) { action = it }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.workflow"), "run_workflow", action) { action = it }
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.app"), "open_app", action) { action = it }
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.command"), "run_command", action) { action = it }
                    }
                }

                when (action) {
                    "notify" -> {
                        OutlinedTextField(
                            value = notifTitle, onValueChange = { notifTitle = it },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.notification_title")) },
                            placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.furagent_reminder")) },
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                        OutlinedTextField(
                            value = notifContent, onValueChange = { notifContent = it },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.notification_content")) },
                            placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.time_to_drink_water")) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
                            minLines = 2,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                    }

                    "run_agent" -> {
                        OutlinedTextField(
                            value = agentPrompt,
                            onValueChange = { agentPrompt = it; timeError = null },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.content_to_send_to_ai")) },
                            placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_summarize_today_tasks_and_remind_me")) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 88.dp),
                            minLines = 3,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                        // 会话绑定：绑定后 AI 有上下文，回复写回该会话
                        val sessions = remember { SessionStore.list(context) }
                        var sessionExpanded by remember { mutableStateOf(false) }
                        val boundTitle = sessions.firstOrNull { it.id == agentSessionId }?.title
                        Box {
                            OutlinedButton(
                                onClick = { sessionExpanded = true },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(Radius.SM)
                            ) {
                                Text(
                                    boundTitle?.let { "已绑定：$it" } ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.unbound_no_context_notification_only"),
                                    maxLines = 1
                                )
                            }
                            CompactDropdownMenu(
                                expanded = sessionExpanded,
                                onDismissRequest = { sessionExpanded = false },
                                containerColor = MaterialTheme.colorScheme.surface
                            ) {
                                CompactDropdownMenuItem(
                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.unbound_no_context_notification_only")) },
                                    onClick = { agentSessionId = ""; sessionExpanded = false }
                                )
                                sessions.forEach { s ->
                                    CompactDropdownMenuItem(
                                        text = { Text(s.title, maxLines = 1) },
                                        onClick = { agentSessionId = s.id; sessionExpanded = false }
                                    )
                                }
                            }
                        }
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.when_bound_to_a_session_ai_includes_that_session_s_context_a") +
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.unbound_means_a_fresh_conversation_each_time_whether_replies"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                        )
                    }

                    "run_tool" -> {
                        val tools = remember { ToolRegistry.allToolNames() }
                        var toolExpanded by remember { mutableStateOf(false) }
                        Box {
                            OutlinedButton(
                                onClick = { toolExpanded = true },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(Radius.SM)
                            ) {
                                Text(
                                    if (toolName.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.select_tool")
                                    else ToolRegistry.displayName(toolName),
                                    maxLines = 1
                                )
                            }
                            CompactDropdownMenu(
                                expanded = toolExpanded,
                                onDismissRequest = { toolExpanded = false },
                                containerColor = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.heightIn(max = 360.dp)
                            ) {
                                tools.forEach { (name, display) ->
                                    CompactDropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(display, style = MaterialTheme.typography.bodyMedium)
                                                Text(
                                                    name,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        },
                                        onClick = { toolName = name; toolExpanded = false }
                                    )
                                }
                            }
                        }
                        OutlinedTextField(
                            value = toolArgs, onValueChange = { toolArgs = it },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_parameters_json")) },
                            placeholder = { Text("{}") },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
                            minLines = 2,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                    }

                    "run_workflow" -> {
                        val workflows = remember { WorkflowStore.list(context) }
                        if (workflows.isEmpty()) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_workflows_yet_create_one_in_settings"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            var wfExpanded by remember { mutableStateOf(false) }
                            Box {
                                OutlinedButton(
                                    onClick = { wfExpanded = true },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(Radius.SM)
                                ) {
                                    Text(workflowName.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.select_workflow") }, maxLines = 1)
                                }
                                CompactDropdownMenu(
                                    expanded = wfExpanded,
                                    onDismissRequest = { wfExpanded = false },
                                    containerColor = MaterialTheme.colorScheme.surface
                                ) {
                                    workflows.forEach { w ->
                                        CompactDropdownMenuItem(
                                            text = { Text(w.name) },
                                            onClick = { workflowName = w.name; wfExpanded = false }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    "open_app" -> {
                        OutlinedTextField(
                            value = packageName,
                            onValueChange = { packageName = it; timeError = null },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.package_name")) },
                            placeholder = { Text("com.example.app") },
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                        OutlinedTextField(
                            value = appName, onValueChange = { appName = it },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.display_name_optional")) },
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                    }

                    else -> {
                        OutlinedTextField(
                            value = command,
                            onValueChange = { command = it; timeError = null },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.shell_command")) },
                            placeholder = { Text("am start -n ...") },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
                            minLines = 3,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.shizuku_permission_is_required_to_run_shell_commands"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                        )
                    }
                }

                // 重复方式
                Column {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.repeat"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.one_time"), "once", repeatMode) { repeatMode = it }
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.interval"), "interval", repeatMode) { repeatMode = it }
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.daily"), "daily", repeatMode) { repeatMode = it }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RepeatOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.weekly"), "weekly", repeatMode) { repeatMode = it }
                        RepeatOption("cron", "cron", repeatMode) { repeatMode = it }
                    }
                }

                if (repeatMode == "cron") {
                    OutlinedTextField(
                        value = cronText, onValueChange = { cronText = it; timeError = null },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.cron_expression_min_hour_day_month_weekday")) },
                        placeholder = { Text("0 9 * * *") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        shape = RoundedCornerShape(Radius.SM),
                        colors = pocoFieldColors()
                    )
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.example_0_9_9_00_daily_5_every_5_min"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    OutlinedTextField(
                        value = timeText,
                        onValueChange = { timeText = it; timeError = null },
                        label = {
                            Text(if (repeatMode == "interval") net.xinkong.furagent.shared.i18n.Localization.t("ui.first_trigger_time") else net.xinkong.furagent.shared.i18n.Localization.t("ui.trigger_time"))
                        },
                        placeholder = { Text("yyyy-MM-dd HH:mm:ss") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(Radius.SM),
                        isError = timeError != null,
                        supportingText = timeError?.let { { Text(it) } },
                        colors = pocoFieldColors()
                    )
                }

                AnimatedVisibility(
                    visible = repeatMode == "interval",
                    enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.NORMAL_MS)),
                    exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                ) {
                    Column {
                        OutlinedTextField(
                            value = intervalText,
                            onValueChange = { intervalText = it.filter { c -> c.isDigit() } },
                            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.interval_s")) },
                            placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.min_1_second")) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(Radius.SM),
                            colors = pocoFieldColors()
                        )
                        Spacer(Modifier.height(4.dp))
                        val sec = intervalText.toIntOrNull() ?: 0
                        Text(
                            if (sec > 0) "即：${ScheduleStore.formatInterval(sec)}"
                            else net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_positive_integer_number_of_seconds"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                AnimatedVisibility(
                    visible = repeatMode == "weekly",
                    enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.NORMAL_MS)),
                    exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                ) {
                    Column {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.day_of_week"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("日", "一", "二", "三", "四", "五", "六").forEachIndexed { idx, label ->
                                val sel = repeatDays.contains(idx)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .widthIn(max = 36.dp)
                                        .aspectRatio(1f)
                                        .clip(CircleShape)
                                        .background(
                                            if (sel) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        )
                                        .clickable {
                                            repeatDays = if (sel) repeatDays - idx else repeatDays + idx
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        label,
                                        fontSize = 13.sp,
                                        color = if (sel) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsed = try { sdf.parse(timeText)?.time } catch (_: Exception) { null }
                val sec = intervalText.toIntOrNull() ?: 0
                when {
                    repeatMode != "cron" && parsed == null -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_time_format")
                    repeatMode == "cron" && cronText.isBlank() -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_cron_expression")
                    repeatMode == "weekly" && repeatDays.isEmpty() -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.weekly_mode_requires_at_least_one_day")
                    action == "open_app" && packageName.isBlank() -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_package_name")
                    action == "run_command" && command.isBlank() -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_command")
                    action == "run_tool" && toolName.isBlank() -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_a_tool")
                    action == "run_workflow" && workflowName.isBlank() -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_a_workflow")
                    action == "run_agent" && agentPrompt.isBlank() -> timeError = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_the_content_to_send_to_ai")
                    repeatMode == "interval" && sec < ScheduleStore.MIN_INTERVAL_SECONDS ->
                        timeError = "间隔不能小于 ${ScheduleStore.MIN_INTERVAL_SECONDS} 秒"
                    repeatMode == "interval" && sec > ScheduleStore.MAX_INTERVAL_SECONDS ->
                        timeError = "间隔不能超过 ${ScheduleStore.MAX_INTERVAL_SECONDS} 秒"
                    else -> {
                        val triggerTime = when (repeatMode) {
                            "cron" -> System.currentTimeMillis() + 60_000L
                            else -> parsed ?: System.currentTimeMillis()
                        }
                        val task = ScheduledTask(
                            id = UUID.randomUUID().toString(),
                            triggerTime = triggerTime,
                            packageName = if (action == "open_app") packageName.trim() else "",
                            appName = if (action == "open_app")
                                appName.trim().ifBlank { packageName.trim() }
                            else description.trim(),
                            repeatMode = repeatMode,
                            repeatDays = if (repeatMode == "weekly") repeatDays else emptyList(),
                            intervalSeconds = if (repeatMode == "interval") sec else 0,
                            cronExpression = if (repeatMode == "cron") cronText.trim() else "",
                            action = action,
                            command = if (action == "run_command") command.trim() else "",
                            toolName = if (action == "run_tool") toolName else "",
                            toolArgs = if (action == "run_tool") toolArgs.trim().ifBlank { "{}" } else "",
                            workflowName = if (action == "run_workflow") workflowName else "",
                            notificationTitle = if (action == "notify") notifTitle.trim() else "",
                            notificationContent = if (action == "notify") notifContent.trim() else "",
                            prompt = if (action == "run_agent") agentPrompt.trim() else "",
                            sessionId = if (action == "run_agent") agentSessionId else "",
                            description = description.trim(),
                            conditions = conditions,
                            // enabled 缺省 true，不用显式传
                        )
                        onConfirm(task)
                    }
                }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.create")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) } }
    )
}

// RepeatOption（统一 12dp 圆角）

@Composable
private fun RowScope.RepeatOption(
    label: String, value: String, current: String, onChange: (String) -> Unit
) {
    val selected = current == value
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        shape = RoundedCornerShape(Radius.SM),
        modifier = Modifier.weight(1f).clickable { onChange(value) }
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                label,
                color = if (selected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurface,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}
