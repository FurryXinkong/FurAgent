package net.xinkong.furagent.ui.pages

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.ui.Button

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.skill.*
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.shared.ui.Radius

/**
 * 自定义脚本 —— 整屏页面（安卓端）。
 *
 * 与桌面端 SkillPage 功能一致：
 *   - 列出 scripts/ 下所有 .py 脚本（元数据来自文件头部 NAME/DESCRIPTION/PARAMS/CONFIG）
 *   - 每个脚本可启用/禁用（写 scripts/<name>.config.json）
 *   - 可编辑配置项（API Key 等，敏感项打码）
 *   - 可试运行（填参数直接跑，看返回）
 *   - 可删除、可创建示例脚本、可清理无效脚本
 *
 * 脚本格式与桌面端完全一致，同一份 .py 两端通用。
 */
@Composable
fun SkillPage(onBack: () -> Unit, embedded: Boolean = false) {
    ApplyBackgroundBlur(true)
    val context = androidx.compose.ui.platform.LocalContext.current
    // 用 Composable 作用域的 scope，避免每次执行脚本新建 MainScope() 泄漏
    val scope = rememberCoroutineScope()
    var refreshKey by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var skills by remember { mutableStateOf<List<SkillMeta>>(emptyList()) }
    var broken by remember { mutableStateOf<List<BrokenSkill>>(emptyList()) }
    var configs by remember { mutableStateOf<Map<String, SkillConfig>>(emptyMap()) }

    var runningName by remember { mutableStateOf<String?>(null) }
    var runResult by remember { mutableStateOf<String?>(null) }
    var configEditing by remember { mutableStateOf<SkillMeta?>(null) }
    var runEditing by remember { mutableStateOf<SkillMeta?>(null) }
    var deleteTarget by remember { mutableStateOf<SkillMeta?>(null) }
    var docEditing by remember { mutableStateOf<SkillMeta?>(null) }
    // 软超时警告：安卓端 Python 是进程内执行，超时只返回失败，
    // 线程还在后台跑。这里给用户一个持续警告 banner。
    var backgroundWarning by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshKey) {
        loading = true
        val loaded = withContext(Dispatchers.IO) {
            try { SkillStore.list() } catch (_: Throwable) { emptyList() }
        }
        val brokenLoaded = withContext(Dispatchers.IO) {
            try { SkillStore.listBroken() } catch (_: Throwable) { emptyList() }
        }
        val cfgLoaded = withContext(Dispatchers.IO) {
            loaded.associate { it.name to SkillStore.loadConfig(it.name) }
        }
        skills = loaded
        broken = brokenLoaded
        configs = cfgLoaded
        loading = false
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(glassPageBg())
    ) {
        Column(Modifier.fillMaxSize()) {
            if (!embedded) PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_total_shared_with_desktop_p1", skills.size),
                onBack = onBack,
                actions = {
                    IconButton(onClick = {
                        // 创建示例脚本
                        val err = SkillStore.createExample()
                        notifyToast(context, err ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.created_sample_script_example_hello"))
                        refreshKey++
                    }) {
                        Icon(Icons.Default.Add, contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.create_example"))
                    }
                    IconButton(onClick = { refreshKey++ }) {
                        Icon(Icons.Default.Refresh, contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.refresh"))
                    }
                }
            )

            // 软超时警告 banner
            backgroundWarning?.let { warn ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(Radius.SM),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            warn,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                            lineHeight = 18.sp
                        )
                        IconButton(
                            onClick = { backgroundWarning = null },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.disable_warnings"),
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }

            if (loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (skills.isEmpty() && broken.isEmpty()) {
                PocoEmptyState(
                    icon = Icons.Default.Extension,
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_custom_scripts_yet"),
                    subtitle = "脚本放在 App 私有目录 scripts/ 下，一个 .py 一个脚本。\n" +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.tap_at_top_right_to_create_a_sample_script_or_let_ai_create"),
                    action = {
                        Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                            val err = SkillStore.createExample()
                            notifyToast(context, err ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.created_sample_script_example_hello"))
                            refreshKey++
                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.create_example_script")) }
                    }
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(skills, key = { it.name }) { meta ->
                        Box(Modifier.animateItem()) {
                            SkillCard(
                                meta = meta,
                                config = configs[meta.name] ?: SkillConfig(),
                                running = runningName == meta.name,
                                onToggleEnabled = { en ->
                                    val updated = (configs[meta.name] ?: SkillConfig()).copy(enabled = en)
                                    configs = configs + (meta.name to updated)
                                    SkillStore.saveConfig(meta.name, updated)
                                },
                                onConfig = { configEditing = meta },
                                onDoc = { docEditing = meta },
                                onRun = { runEditing = meta },
                                onDelete = { deleteTarget = meta }
                            )
                        }
                    }
                    if (broken.isNotEmpty()) {
                        item {
                            Text(
                                "无效脚本（${broken.size}）",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 8.dp, start = 4.dp)
                            )
                        }
                        items(broken, key = { "broken_" + it.fileName }) { b ->
                            Box(Modifier.animateItem()) {
                                PocoCard {
                                    Row(
                                        Modifier.fillMaxWidth().padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.ErrorOutline,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(b.fileName, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                            Text(
                                                b.reason,
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(onClick = {
                                            SkillStore.deleteBroken(b.fileName)
                                            refreshKey++
                                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), color = MaterialTheme.colorScheme.error) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 教程弹窗（skill.md）
    docEditing?.let { meta ->
        SkillDocDialog(
            name = meta.name,
            onDismiss = { docEditing = null }
        )
    }

    // 配置弹窗
    configEditing?.let { meta ->
        SkillConfigDialog(
            meta = meta,
            config = configs[meta.name] ?: SkillConfig(),
            onDismiss = { configEditing = null },
            onSaved = { cfg ->
                configs = configs + (meta.name to cfg)
                SkillStore.saveConfig(meta.name, cfg)
                configEditing = null
                refreshKey++
            }
        )
    }

    // 试运行弹窗
    runEditing?.let { meta ->
        SkillRunDialog(
            meta = meta,
            onDismiss = { runEditing = null; runResult = null },
            onRun = { values ->
                runningName = meta.name
                runResult = null
                // 后台执行
                scope.launch {
                    val args = buildArgs(meta, values)
                    val cfg = SkillStore.loadConfig(meta.name)
                    val timeout = SkillStore.effectiveTimeout(meta, cfg)
                    val r = withContext(Dispatchers.IO) {
                        try {
                            SkillTools.doRunByName(meta.name, args)
                        } catch (e: Throwable) {
                            if (e is CancellationException) {
                                ensureActive()
                            }
                            net.xinkong.furagent.shared.tools.ToolResult.fail(
                                "执行异常：${e.describe}"
                            )
                        }
                    }
                    runResult = r.output
                    runningName = null
                    // 软超时提示：安卓端是进程内执行，超时只返回失败，
                    // 线程还在后台跑。给一个持续警告，避免用户误以为已终止。
                    if (!r.success && r.output.contains("后台继续运行")) {
                        backgroundWarning =
                            "脚本「${meta.name}」执行超时，Python 线程可能仍在后台运行。\n" +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.make_sure_the_script_has_no_infinite_loop_if_stuck_restart_t")
                    }
                }
            },
            running = runningName == meta.name,
            result = runResult
        )
    }

    // 删除确认
    deleteTarget?.let { meta ->
        PocoAlertDialog(
            onDismiss = { deleteTarget = null },
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_script"),
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_p_script_files_and_config_will_be_removed_together_ca_p1", meta.name)) },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
            confirmColor = MaterialTheme.colorScheme.error,
            onConfirm = {
                SkillStore.delete(meta.name)
                deleteTarget = null
                refreshKey++
            }
        )
    }
}

@Composable
private fun SkillCard(
    meta: SkillMeta,
    config: SkillConfig,
    running: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onConfig: () -> Unit,
    onDoc: () -> Unit,
    onRun: () -> Unit,
    onDelete: () -> Unit
) {
    PocoCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Extension,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        meta.name,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        "工具名 pytool_${meta.name} · 超时 ${SkillStore.effectiveTimeout(meta, config)}s",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = config.enabled,
                    onCheckedChange = onToggleEnabled
                )
            }

            if (meta.description.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    meta.description,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (meta.params.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.parameters") + meta.params.entries.joinToString(", ") { (k, p) ->
                        k + if (p.required) net.xinkong.furagent.shared.i18n.Localization.t("ui.required") else ""
                    },
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(12.dp))
            // 主操作 + 溢出菜单：避免按钮挤一行导致文字竖排。
            var actionsOpen by remember { mutableStateOf(false) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onRun, enabled = !running,
                    shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                ) {
                    if (running) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (running) net.xinkong.furagent.shared.i18n.Localization.t("ui.running") else net.xinkong.furagent.shared.i18n.Localization.t("ui.dry_run"), fontSize = 12.sp)
                }
                Spacer(Modifier.weight(1f))
                Box {
                    net.xinkong.furagent.shared.ui.CompactDropdownMenu(
                        expanded = actionsOpen,
                        onDismissRequest = { actionsOpen = false }
                    ) {
                        net.xinkong.furagent.shared.ui.CompactDropdownMenuItem(
                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.skill_doc"), fontSize = 12.sp) },
                            onClick = { actionsOpen = false; onDoc() }
                        )
                        if (meta.configSpec.isNotEmpty()) {
                            net.xinkong.furagent.shared.ui.CompactDropdownMenuItem(
                                text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.configure"), fontSize = 12.sp) },
                                onClick = { actionsOpen = false; onConfig() }
                            )
                        }
                        net.xinkong.furagent.shared.ui.CompactDropdownMenuItem(
                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), fontSize = 12.sp, color = MaterialTheme.colorScheme.error) },
                            onClick = { actionsOpen = false; onDelete() }
                        )
                    }
                    IconButton(onClick = { actionsOpen = true }) {
                        Icon(Icons.Default.MoreVert, net.xinkong.furagent.shared.i18n.Localization.t("ui.more_options"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillDocDialog(name: String, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(net.xinkong.furagent.shared.skill.SkillStore.readDoc(name)) }
    var editing by remember { mutableStateOf(false) }
    PocoAlertDialog(
        onDismiss = onDismiss,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.skill_doc") + " · $name",
        text = {
            if (editing) {
                OutlinedTextField(
                    text, { text = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 320.dp),
                    label = { Text("skill.md") },
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                )
            } else {
                Text(
                    text.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.skill_doc_hint") },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())
                )
            }
        },
        confirmText = if (editing) net.xinkong.furagent.shared.i18n.Localization.t("common.save") else net.xinkong.furagent.shared.i18n.Localization.t("ui.configure"),
        onConfirm = {
            if (editing) {
                net.xinkong.furagent.shared.skill.SkillStore.saveDoc(name, text)
                editing = false
            } else editing = true
        },
        dismissText = net.xinkong.furagent.shared.i18n.Localization.t("common.close"),
        onDismissClick = onDismiss
    )
}

@Composable
private fun SkillConfigDialog(
    meta: SkillMeta,
    config: SkillConfig,
    onDismiss: () -> Unit,
    onSaved: (SkillConfig) -> Unit
) {
    var values by remember {
        mutableStateOf(
            meta.configSpec.keys.associateWith { k ->
                (config.values[k] ?: meta.configSpec[k]?.default)?.toString() ?: ""
            }
        )
    }
    var timeoutText by remember { mutableStateOf(config.timeout?.toString() ?: "") }

    PocoAlertDialog(
        onDismiss = onDismiss,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_p_p1", meta.name),
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    "这些值存在 ${SkillStore.configFile(meta.name).name}，运行时自动传给脚本。",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                meta.configSpec.forEach { (k, spec) ->
                    // 原来用 k + if(...) + if(...) 链，因 if 表达式优先级低于 +，
                    // secret=true 时后面 description 丢失（label 只有 "k（敏感）"）。
                    val labelText = buildString {
                        append(k)
                        if (spec.secret) append(net.xinkong.furagent.shared.i18n.Localization.t("ui.sensitive"))
                        if (spec.description.isNotBlank()) {
                            append(" · ").append(spec.description)
                        }
                    }
                    if (spec.secret) {
                        // 敏感项：默认显示打码值（能看出已配置），点小眼睛才显示完整明文
                        var revealed by remember(meta.name, k) { mutableStateOf(false) }
                        val actual = config.valueOf(k, meta.configSpec)?.toString().orEmpty()
                        val shown = when {
                            revealed -> values[k] ?: ""
                            actual.isNotEmpty() -> SkillTools.maskSecret(actual)
                            else -> ""
                        }
                        PocoTextField(
                            value = shown,
                            onValueChange = { values = values + (k to it) },
                            label = labelText,
                            visualTransformation = if (revealed) VisualTransformation.None
                                else PasswordVisualTransformation(),
                            trailingContent = {
                                IconButton(
                                    onClick = {
                                        if (!revealed && (values[k] ?: "").isEmpty()) {
                                            values = values + (k to actual)
                                        }
                                        revealed = !revealed
                                    }
                                ) {
                                    Icon(
                                        if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = if (revealed) net.xinkong.furagent.shared.i18n.Localization.t("ui.hide") else net.xinkong.furagent.shared.i18n.Localization.t("ui.show")
                                    )
                                }
                            }
                        )
                    } else {
                        PocoTextField(
                            value = values[k] ?: "",
                            onValueChange = { values = values + (k to it) },
                            label = labelText
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }
                PocoTextField(
                    value = timeoutText,
                    onValueChange = { timeoutText = it },
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout_seconds_blank_uses_script_default_p_s_p1", meta.timeout)
                )
            }
        },
        confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.save"),
        onConfirm = {
            val newValues = mutableMapOf<String, Any?>()
            meta.configSpec.forEach { (k, spec) ->
                val raw = values[k]?.trim().orEmpty()
                // 敏感项留空 = 保留原值（与桌面端一致）
                if (spec.secret && raw.isEmpty()) {
                    config.values[k]?.let { newValues[k] = it }
                    return@forEach
                }
                if (raw.isNotEmpty()) {
                    newValues[k] = when (spec.type) {
                        "integer" -> raw.toLongOrNull() ?: raw
                        "number" -> raw.toDoubleOrNull() ?: raw
                        "boolean" -> raw.equals("true", ignoreCase = true)
                        else -> raw
                    }
                }
            }
            onSaved(
                config.copy(
                    values = newValues,
                    timeout = timeoutText.trim().toIntOrNull()?.takeIf { it > 0 }
                )
            )
        }
    )
}

@Composable
private fun SkillRunDialog(
    meta: SkillMeta,
    onDismiss: () -> Unit,
    onRun: (Map<String, String>) -> Unit,
    running: Boolean,
    result: String?
) {
    var values by remember { mutableStateOf(meta.params.keys.associateWith { "" }) }

    PocoAlertDialog(
        onDismiss = onDismiss,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.dry_run_p_p1", meta.name),
        text = {
            Column(Modifier.fillMaxWidth()) {
                if (meta.params.isEmpty()) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.this_script_has_no_parameters_just_run_it"), fontSize = 12.sp)
                } else {
                    meta.params.forEach { (k, p) ->
                        // 同上，required=true 时 description 丢失
                        val labelText = buildString {
                            append(k)
                            if (p.required) append(net.xinkong.furagent.shared.i18n.Localization.t("ui.required_2"))
                            if (p.description.isNotBlank()) {
                                append(" · ").append(p.description)
                            }
                        }
                        PocoTextField(
                            value = values[k] ?: "",
                            onValueChange = { values = values + (k to it) },
                            label = labelText
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
                if (result != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.result"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .clip(RoundedCornerShape(Radius.XS))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            .padding(8.dp)
                    ) {
                        Text(
                            result,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        },
        confirmText = if (running) net.xinkong.furagent.shared.i18n.Localization.t("ui.running_2") else net.xinkong.furagent.shared.i18n.Localization.t("ui.run_2"),
        confirmEnabled = !running,
        onConfirm = { onRun(values) }
    )
}

/** 把界面上的字符串按声明的类型转成 JSON。 */
private fun buildArgs(meta: SkillMeta, values: Map<String, String>): org.json.JSONObject {
    val o = org.json.JSONObject()
    meta.params.forEach { (k, p) ->
        val raw = values[k]?.trim().orEmpty()
        when (p.type) {
            "integer" -> {
                val n = raw.toLongOrNull()
                if (n != null) o.put(k, n) else if (raw.isNotEmpty()) o.put(k, raw)
            }
            "number" -> {
                val n = raw.toDoubleOrNull()
                if (n != null) o.put(k, n) else if (raw.isNotEmpty()) o.put(k, raw)
            }
            "boolean" -> o.put(k, raw.equals("true", ignoreCase = true))
            else -> o.put(k, raw)
        }
    }
    return o
}
