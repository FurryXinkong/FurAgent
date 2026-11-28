package net.xinkong.furagent.ui.pages

import net.xinkong.furagent.shared.ui.FurSectionTitle

import net.xinkong.furagent.shared.ui.FurDivider

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.data.appPrefs
import net.xinkong.furagent.ui.ConfirmDeleteDialog
import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.ui.Button
import net.xinkong.furagent.ui.OutlinedButton
import net.xinkong.furagent.shared.data.Workflow

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.xinkong.furagent.data.*
import net.xinkong.furagent.system.NotificationHelper
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.tools.ToolRegistry
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.shared.ui.Radius

/**
 * 高级设置 —— 整屏页面。
 *
 * UI 统一约定
 *   - 卡片统一 PocoCard
 *   - 页背景 glassPageBg() + 顶部 GlassSheen
 */
@Composable
fun AdvancedSettingsPage(
    settings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onImportRequested: (String) -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenEnhancements: () -> Unit,
    onOpenEnvStore: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.appPrefs() }
    val scope = rememberCoroutineScope()
    var local by remember { mutableStateOf(settings) }
    var showPromptAdvanced by remember { mutableStateOf(false) }
    var showNotifyToolsAdvanced by remember { mutableStateOf(false) }
    var showToolsAdvanced by remember { mutableStateOf(false) }
    var wfRefreshKey by remember { mutableIntStateOf(0) }
    var editingWorkflow by remember { mutableStateOf<Workflow?>(null) }
    var showWorkflowEditor by remember { mutableStateOf(false) }
    var pendingDeleteWorkflow by remember { mutableStateOf<Workflow?>(null) }

    LaunchedEffect(settings) {
        if (settings != local) local = settings
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            scope.launch(Dispatchers.IO) {
                try {
                    // 放宽到 512MB：备份含 base64 图片时很容易超过旧的 50MB，
                    // 旧上限会把正常备份直接判为「文件过大」而拒绝导入。
                    // 仍保留上限：readText() + JSONObject 峰值约为文件大小 ×2。
                    // 另外 afd.length 可能为 -1（虚拟文件/压缩流），此时下面 size > 上限 为 false，
                    // 自然跳过检查，不会误拒。
                    val size = try {
                        val afd = context.contentResolver.openAssetFileDescriptor(it, "r")
                        val len = afd?.length ?: -1L
                        afd?.close()
                        len
                    } catch (_: Exception) { -1L }
                    if (size > 512L * 1024 * 1024) {
                        notifyToast(
                            context,
                            "备份文件过大（${size / 1024 / 1024}MB），上限 512MB"
                        )
                        return@launch
                    }
                    val inputStream = context.contentResolver.openInputStream(it)
                    val text = inputStream?.bufferedReader()?.use { reader -> reader.readText() }
                    if (text.isNullOrBlank()) {
                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_to_read_file"))
                        return@launch
                    }
                    onImportRequested(text)
                } catch (e: Exception) {
                    notifyToast(context, "读取失败：${e.message}")
                }
            }
        }
    }

    fun quickSave(newSettings: AppSettings) {
        local = newSettings
        SettingsStore.save(prefs, newSettings)
        onSettingsChanged(newSettings)
    }

    fun flushAndBack() {
        onSettingsChanged(local)
        onBack()
    }

    ApplyBackgroundBlur(true)

    if (showWorkflowEditor) {
        WorkflowEditorDialog(
            initial = editingWorkflow,
            onDismiss = { showWorkflowEditor = false; editingWorkflow = null },
            onSave = { wf ->
                WorkflowStore.save(context, wf)
                wfRefreshKey++
                showWorkflowEditor = false
                editingWorkflow = null
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.saved"))
            }
        )
    }

    pendingDeleteWorkflow?.let { w ->
        ConfirmDeleteDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_workflow"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_p_cannot_be_undone_p1", w.name),
            onConfirm = {
                WorkflowStore.delete(context, w.id)
                wfRefreshKey++
                pendingDeleteWorkflow = null
            },
            onDismiss = { pendingDeleteWorkflow = null }
        )
    }

    PocoPageScaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.advanced_settings"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.security_permissions_prompts_tools_workflows"),
                onBack = { flushAndBack() },
                actions = {
                    TextButton(onClick = { flushAndBack() }) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("common.done"),
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            )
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
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {

                // ============ 记忆 ============
                // 去重 安全确认开关已统一到「设置 → 安全确认」，
                // 这里不再重复一份（之前两处都有，用户看到两个“安全确认”很困惑，
                // 且这里缺 requireConfirmPython，两边不一致）。
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("nav.memory")) }
                item {
                    PocoCard {
                        PocoSwitchRow(
                            "启用长期记忆", net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_automatically_reads_saved_memories"),
                            local.enableMemory
                        ) { quickSave(local.copy(enableMemory = it)) }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 权限 ============
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.permissions")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.view_and_manage_system_permissions_such_as_notifications_ove"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = onOpenPermissions,
                                shape = RoundedCornerShape(Radius.SM),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_permission_settings"))
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 增强组件 ============
                // Shizuku / Termux 属于「可选但决定上限」的依赖：没有它们 FurAgent
                // 也能跑，但拿不到 shell 与完整 Linux 环境。这里只做入口，
                // 具体渠道与合规声明放独立页面，避免高级设置越堆越长。
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.enhancements")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.shizuku_provides_shell_access_termux_provides_a_full_linux_e") +
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.both_are_optional_this_app_does_not_bundle_or_redistribute_t"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = onOpenEnhancements,
                                shape = RoundedCornerShape(Radius.SM),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.manage_enhancements"))
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.additional_user_instructions")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp).animateContentSize()) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.the_default_system_prompt_always_applies_text_entered_here_i") +
                                        "用于额外指令（例如\"回答尽量简短\"），而不是覆盖默认规则。" +
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.supports_time_and_paths_placeholders"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { showPromptAdvanced = !showPromptAdvanced }) {
                                Text(
                                    if (showPromptAdvanced) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand_editor"),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            AnimatedVisibility(
                                visible = showPromptAdvanced,
                                enter = expandVertically(furSpec(Motion.EXPAND_MS)) + fadeIn(furSpec(Motion.NORMAL_MS)),
                                exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                            ) {
                                PocoTextField(
                                    local.customSystemPrompt,
                                    { quickSave(local.copy(customSystemPrompt = it)) },
                                    minLines = 6
                                )
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 工具 ============
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.disabling_unused_tools_reduces_mis_invocations_and_saves_tok"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { showToolsAdvanced = !showToolsAdvanced }) {
                                Text(
                                    if (showToolsAdvanced) net.xinkong.furagent.shared.i18n.Localization.t("ui.collapse_tool_list") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand_tool_list"),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
                item {
                    AnimatedVisibility(
                        visible = showToolsAdvanced,
                        enter = expandVertically(furSpec(Motion.EXPAND_MS)) + fadeIn(furSpec(Motion.NORMAL_MS)),
                        exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                    ) {
                        PocoCard {
                            val toolList = ToolRegistry.allToolNames()
                            Column {
                                toolList.forEachIndexed { index, (toolName, displayName) ->
                                    PocoSwitchRow(
                                        title = displayName,
                                        subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_enable_hint"),
                                        checked = toolName !in local.disabledTools
                                    ) { enabled ->
                                        val newDisabled = if (enabled) {
                                            local.disabledTools - toolName
                                        } else {
                                            local.disabledTools + toolName
                                        }
                                        quickSave(local.copy(disabledTools = newDisabled))
                                    }
                                    if (index != toolList.lastIndex) FurDivider(startIndent = 16.dp)
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 环境变量 ============
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.environment_variables")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.key_value_pairs_read_and_written_by_ai_via_the_env_store_too"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = onOpenEnvStore,
                                shape = RoundedCornerShape(Radius.SM),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_environment_variable_manager"))
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 工具通知白名单 ============
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_notification_whitelist")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp).animateContentSize()) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.empty_means_notify_for_all_tools_otherwise_only_notify_for_c"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { showNotifyToolsAdvanced = !showNotifyToolsAdvanced }) {
                                Text(
                                    if (showNotifyToolsAdvanced) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand_whitelist"),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            AnimatedVisibility(
                                visible = showNotifyToolsAdvanced,
                                enter = expandVertically(furSpec(Motion.EXPAND_MS)) + fadeIn(furSpec(Motion.NORMAL_MS)),
                                exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                            ) {
                                Column {
                                    val tools = ToolRegistry.allToolNames()
                                    tools.forEachIndexed { idx, (toolName, displayName) ->
                                        PocoSwitchRow(
                                            title = displayName,
                                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_enable_hint"),
                                            checked = toolName in local.notifyTools
                                        ) { enabled ->
                                            val newSet = if (enabled) {
                                                local.notifyTools + toolName
                                            } else {
                                                local.notifyTools - toolName
                                            }
                                            quickSave(local.copy(notifyTools = newSet))
                                        }
                                        if (idx != tools.lastIndex) FurDivider(startIndent = 16.dp)
                                    }
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 工作流 ============
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.workflow")) }
                item {
                    PocoCard {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.workflows_chain_multiple_tool_calls_into_named_flows_that_ai"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val workflows = remember(wfRefreshKey) { WorkflowStore.list(context) }
                            if (workflows.isEmpty()) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_workflows_yet_tap_the_button_below_to_add_one"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                workflows.forEach { w ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .animateContentSize()
                                        ) {
                                            Text(w.name, style = MaterialTheme.typography.bodyMedium)
                                            if (w.description.isNotBlank()) {
                                                Text(
                                                    w.description,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Text(
                                                "${w.steps.size} 步 · 参数：${
                                                    w.params.joinToString(", ").ifBlank { "无" }
                                                }",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(onClick = {
                                            editingWorkflow = w
                                            showWorkflowEditor = true
                                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.edit")) }
                                        TextButton(onClick = {
                                            pendingDeleteWorkflow = w
                                        }) {
                                            Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    editingWorkflow = null
                                    showWorkflowEditor = true
                                },
                                shape = RoundedCornerShape(Radius.SM),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_workflow")) }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 备份与恢复 ============
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.backup_restore")) }
                item {
                    PocoCard {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Button(
                                onClick = {
                                    val f = SessionStore.exportFull(context)
                                    if (f != null) {
                                        NotificationHelper.showFileReadyNotification(
                                            context, net.xinkong.furagent.shared.i18n.Localization.t("ui.configuration_and_conversations_exported"), f, "点击打开：${f.name}"
                                        )
                                    } else {
                                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.export_failed_no_storage_permission_or_path_not_writable"))
                                    }
                                },
                                shape = RoundedCornerShape(Radius.SM),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_all_config_conversations")) }

                            OutlinedButton(
                                // 用 */* 而非 application/json：SAF 对下载目录里的 .json
                                // 常返回 application/octet-stream 或 text/plain，
                                // 旧的 MIME 过滤会让备份文件根本选不到 / 读不出。
                                onClick = { importLauncher.launch("*/*") },
                                shape = RoundedCornerShape(Radius.SM),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_config_json")) }

                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.api_keys_are_obfuscated_on_export_and_restored_automatically") +
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.full_backup_includes_everything_all_settings_conversations_m"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(32.dp)) }
            }
        }
    }
}