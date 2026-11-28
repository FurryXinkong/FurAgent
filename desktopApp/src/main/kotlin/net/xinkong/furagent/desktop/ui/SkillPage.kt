package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.skill.BrokenSkill
import net.xinkong.furagent.shared.skill.SkillConfig
import net.xinkong.furagent.shared.skill.SkillMeta

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import net.xinkong.furagent.shared.ui.contextMenuAnchor
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ui.FurEmptyState
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.skill.SkillTools

/**
 * 自定义脚本 —— 整屏页面。
 *
 * 新格式 2026-10-15 脚本直接放 scripts/ 根目录，一个 .py 一个脚本，
 * 元数据写在文件头部（NAME / DESCRIPTION / PARAMS / TIMEOUT / CONFIG）。
 * 每个脚本会注册成一个独立工具 pytool_<name>，AI 可直接调用。
 *
 * 配置 2026-10-18 每个脚本的开关 / 超时 / 配置项存在
 * scripts/<name>.config.json，不再写 settings.json 的 disabledTools。
 * 卡片上的「配置」按钮可以编辑这些值。
 */
@Composable
fun SkillPage(
    disabledTools: Set<String>,
    onDisabledToolsChange: (Set<String>) -> Unit,
    embedded: Boolean = false
) {
    var refreshKey by remember { mutableIntStateOf(0) }
    var searchText by remember { mutableStateOf("") }
    // SkillStore.list() 会 spawn Python 子进程做 AST 解析，
    // 同步在 remember 里执行会卡 UI 线程（点击导航即卡一下）→ 改为异步加载。
    var skills by remember { mutableStateOf<List<SkillMeta>>(emptyList()) }
    var broken by remember { mutableStateOf<List<BrokenSkill>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    // 配置 脚本名 → 配置（异步加载，避免主线程读盘）
    var configs by remember { mutableStateOf<Map<String, SkillConfig>>(emptyMap()) }
    LaunchedEffect(refreshKey) {
        loading = true
        val loaded = withContext(Dispatchers.IO) { SkillStore.list() }
        val brokenLoaded = withContext(Dispatchers.IO) { SkillStore.listBroken() }
        val cfgLoaded = withContext(Dispatchers.IO) {
            loaded.associate { it.name to SkillStore.loadConfig(it.name) }
        }
        skills = loaded
        broken = brokenLoaded
        configs = cfgLoaded
        loading = false
    }
    // 从示例创建脚本
    fun createExample() {
        SkillRunBus.createExample { refreshKey++ }
    }
    val rootDir = remember { DesktopPaths.scriptsDir() }
    val running by SkillRunBus.running.collectAsState()

    // 先按搜索词过滤，再把关闭的脚本沉到底部，其余按名称 A-Z。
    // 排序依赖 configs（开关会实时变），所以 configs 必须是 remember 的 key。
    val filtered = remember(skills, searchText, configs) {
        val matched = if (searchText.isBlank()) skills
        else skills.filter {
            it.name.contains(searchText, ignoreCase = true) ||
                    it.description.contains(searchText, ignoreCase = true)
        }
        matched.sortedWith(
            compareBy(
                { meta -> !(configs[meta.name]?.enabled ?: true) },
                { meta -> meta.name.lowercase() }
            )
        )
    }

    val enabledCount = skills.count { configs[it.name]?.enabled ?: true }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_total_p_enabled_lets_ai_call_your_python_scripts_p2", skills.size, enabledCount),
            actions = {
                SecondaryButton(
                    text = net.xinkong.furagent.shared.i18n.Localization.t("ui.create_from_example"),
                    icon = Icons.Default.ContentCopy
                ) { createExample() }
                SecondaryButton(
                    text = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_scripts_directory"),
                    icon = Icons.Default.FolderOpen
                ) { SkillRunBus.openDir(rootDir.absolutePath) }
                SecondaryButton(
                    text = net.xinkong.furagent.shared.i18n.Localization.t("ui.rescan"),
                    icon = Icons.Default.Refresh
                ) { refreshKey++ }
            }
        )

        ScrollableLazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                horizontal = Spacing.PAGE_H,
                vertical = Spacing.PAGE_V,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (skills.isNotEmpty()) {
                item {
                    GlassTextField(
                        value = searchText,
                        onValueChange = { searchText = it },
                        placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.search_script_names_or_descriptions"),
                        leadingIcon = Icons.Default.Search,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            when {
                loading -> item {
                    Box(
                        Modifier.fillMaxWidth().height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.5.dp,
                            color = AccentColor()
                        )
                    }
                }

                skills.isEmpty() -> item {
                    EmptySkillState { refreshKey++ }
                }

                filtered.isEmpty() -> item {
                    Box(
                        Modifier.fillMaxWidth().height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "没有匹配「$searchText」的脚本",
                            fontSize = 13.sp,
                            color = TextMuted()
                        )
                    }
                }

                else -> items(filtered, key = { it.name }) { meta ->
                    SkillCard(
                        meta = meta,
                        runningName = running,
                        config = configs[meta.name] ?: SkillConfig(),
                        onToggleEnabled = { en ->
                            // 配置 开关写脚本自己的 config.json，不再动 disabledTools
                            configs = configs + (meta.name to (configs[meta.name] ?: SkillConfig()).copy(enabled = en))
                            SkillRunBus.setEnabled(meta.name, en) { err ->
                                if (err != null) refreshKey++
                            }
                        },
                        onConfigSaved = { newCfg ->
                            configs = configs + (meta.name to newCfg)
                        },
                        onDeleted = { refreshKey++ }
                    )
                }
            }

            if (broken.isNotEmpty()) {
                item {
                    BrokenSection(broken = broken, onRefresh = { refreshKey++ })
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

// 无效目录区块

@Composable
private fun BrokenSection(broken: List<BrokenSkill>, onRefresh: () -> Unit) {
    var confirmClearAll by remember { mutableStateOf(false) }

    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                tint = WarningColor(),
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "${broken.size} 个脚本无法加载",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary(),
                modifier = Modifier.weight(1f)
            )
            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.clean_all")) { confirmClearAll = true }
        }
        Spacer(Modifier.height(4.dp))
        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.these_scripts_have_python_syntax_errors_and_cannot_be_used_b"))
        Spacer(Modifier.height(12.dp))

        broken.forEachIndexed { idx, b ->
            BrokenRow(b = b, onDeleted = onRefresh)
            if (idx != broken.lastIndex) Spacer(Modifier.height(8.dp))
        }
    }

    if (confirmClearAll) {
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.clean_all_invalid_scripts"),
            message = "将删除以下 ${broken.size} 个脚本文件，无法恢复：\n\n" +
                    broken.joinToString("\n") { "· ${it.fileName}（${it.reason}）" },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_all"),
            danger = true,
            onConfirm = {
                confirmClearAll = false
                SkillRunBus.deleteBrokenAll(broken.map { it.fileName }) { onRefresh() }
            },
            onDismiss = { confirmClearAll = false }
        )
    }
}

@Composable
private fun BrokenRow(b: BrokenSkill, onDeleted: () -> Unit) {
    var pending by remember { mutableStateOf(false) }

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Radius.SM))
            .background(CardStrongColor())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                b.fileName,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                color = TextPrimary()
            )
            Spacer(Modifier.height(2.dp))
            Text(b.reason, fontSize = 11.sp, color = WarningColor())
        }
        Spacer(Modifier.width(10.dp))
        DangerButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.clean_up")) { pending = true }
    }

    if (pending) {
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.clean_invalid_scripts"),
            message = "将删除：\n\n${b.file.absolutePath}\n\n原因：${b.reason}",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
            danger = true,
            onConfirm = {
                pending = false
                SkillRunBus.deleteBroken(b.fileName) { err -> if (err == null) onDeleted() }
            },
            onDismiss = { pending = false }
        )
    }
}

// 空状态

@Composable
private fun EmptySkillState(onRefresh: () -> Unit) {
    FurEmptyState(
        icon = Icons.Default.Extension,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_custom_scripts_yet"),
        subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.tell_ai_make_a_script_for_this_workflow_to_create_one") +
                "\n" + net.xinkong.furagent.shared.i18n.Localization.t("ui.or_drop_a_py_into_the_scripts_folder_with_name_description_p"),
        action = {
            PrimaryButton(
                text = net.xinkong.furagent.shared.i18n.Localization.t("ui.placed_it_scan_again"),
                icon = Icons.Default.Refresh
            ) { onRefresh() }
        }
    )
}

/** 技能教程查看/编辑：skill.md 是 skill 的使用说明。 */
@Composable
private fun SkillDocDialog(name: String, onDismiss: () -> Unit) {
    val doc = remember { mutableStateOf(SkillStore.readDoc(name)) }
    var editing by remember { mutableStateOf(false) }
    GlassDialog(
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.skill_doc") + " · $name",
        onDismiss = onDismiss,
        fullScreen = true,
        width = 640.dp,
        dismissOnOutside = false,
        content = {
            if (editing) {
                OutlinedTextField(
                    doc.value, { doc.value = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 400.dp),
                    label = { Text("skill.md") }
                )
            } else {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        doc.value.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.skill_doc_hint") },
                        fontSize = 12.sp,
                        color = net.xinkong.furagent.desktop.ui.TextSecondary()
                    )
                }
            }
        },
        actions = {
            OutlinedButton(shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { editing = !editing }) {
                Text(if (editing) net.xinkong.furagent.shared.i18n.Localization.t("common.cancel") else net.xinkong.furagent.shared.i18n.Localization.t("ui.configure"))
            }
            if (editing) {
                Button(
                    shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius),
                    onClick = {
                        SkillStore.saveDoc(name, doc.value)
                        editing = false
                    }
                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save")) }
            }
            OutlinedButton(shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { EditorPageBus.close() }) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.close"))
            }
        }
    )
}

// 单个脚本卡片

@Composable
private fun SkillCard(
    meta: SkillMeta,
    runningName: String?,
    config: SkillConfig,
    onToggleEnabled: (Boolean) -> Unit,
    onConfigSaved: (SkillConfig) -> Unit,
    onDeleted: () -> Unit
) {
    var showInfo by remember { mutableStateOf(false) }
    var showRun by remember { mutableStateOf(false) }
    var showConfig by remember { mutableStateOf(false) }
    var showDoc by remember { mutableStateOf(false) }
    val menu = rememberContextMenuState()
    var pendingDelete by remember { mutableStateOf(false) }

    val enabled = config.enabled
    val isRunning = runningName == meta.name

    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(menu.rightClick(meta.name)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(36.dp)
                    .clip(RoundedCornerShape(Radius.SM))
                    .background(if (enabled) AccentSoft() else CardStrongColor()),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.Extension,
                    contentDescription = null,
                    tint = if (enabled) AccentColor() else TextMuted(),
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        meta.name,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (enabled) TextPrimary() else TextSecondary(),
                        maxLines = 1,
                        softWrap = false,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isRunning) {
                        Spacer(Modifier.width(8.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.running"), fontSize = 11.sp, color = AccentColor())
                    }
                    if (!enabled) {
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
                    if (meta.params.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        net.xinkong.furagent.shared.ui.FurBadgeText(net.xinkong.furagent.shared.i18n.Localization.t("ui.p_parameters_p1", meta.params.size), fontSize = 11.sp, color = TextMuted())
                    }
                    if (meta.configSpec.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        net.xinkong.furagent.shared.ui.FurBadgeText(net.xinkong.furagent.shared.i18n.Localization.t("ui.p_config_items_p1", meta.configSpec.size), fontSize = 11.sp, color = TextMuted())
                    }
                }
                if (meta.description.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        meta.description,
                        fontSize = 12.sp,
                        color = if (enabled) TextSecondary() else TextMuted()
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "${meta.file.parentFile?.name ?: meta.name} · 超时 ${SkillStore.effectiveTimeout(meta, config)}s",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextMuted()
                )
            }

            Spacer(Modifier.width(12.dp))

            Switch(
                checked = enabled,
                onCheckedChange = onToggleEnabled,
                colors = glassSwitchColors()
            )

            Spacer(Modifier.width(8.dp))

            // 主操作 + 溢出菜单：避免 5 个按钮挤一行导致文字竖排。
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { showRun = true },
                    enabled = !isRunning,
                    shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.dry_run"), fontSize = 12.sp) }
                Box(menu.anchor()) {
                    CompactContextMenu(
                        expanded = menu.expanded,
                        onDismiss = { menu.dismiss() },
                        offset = menu.position.offset
                    ) {
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_scripts_directory"),
                            icon = Icons.Default.Folder,
                            onClick = {
                                menu.dismiss()
                                val dir = java.io.File(DesktopPaths.scriptsDir(), "skills/${meta.name}")
                                net.xinkong.furagent.desktop.openPathInSystem(dir.absolutePath)
                            }
                        )
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.skill_doc"),
                            icon = Icons.Default.Description,
                            onClick = { menu.dismiss(); showDoc = true }
                        )
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.details"),
                            icon = Icons.Default.Info,
                            onClick = { menu.dismiss(); showInfo = !showInfo }
                        )
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.configure"),
                            icon = Icons.Default.Settings,
                            onClick = { menu.dismiss(); showConfig = true }
                        )
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                            icon = Icons.Default.Delete,
                            danger = true,
                            onClick = {
                                if (!isRunning) {
                                    menu.dismiss()
                                    pendingDelete = true
                                }
                            }
                        )
                    }
                    IconActionButton(
                        Icons.Default.MoreVert,
                        onClick = { menu.openAtAnchor() },
                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.more_options")
                    )
                }
            }
        }
        if (showInfo) {
            Spacer(Modifier.height(10.dp))
            Text(buildSkillInfo(meta, config), fontSize = 11.sp, color = TextSecondary())
        }
    }

    if (showDoc) {
        SkillDocDialog(
            name = meta.name,
            onDismiss = { showDoc = false }
        )
    }

    if (showConfig) {
        SkillConfigDialog(
            meta = meta,
            config = config,
            onDismiss = { showConfig = false },
            onSaved = { newCfg ->
                showConfig = false
                onConfigSaved(newCfg)
            }
        )
    }

    if (showRun) {
        SkillRunDialog(
            meta = meta,
            requireConfirm = DesktopSettingsHolder.current.requireConfirmSkill,
            onDismiss = { showRun = false }
        )
    }

    if (pendingDelete) {
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_script"),
            message = "将删除脚本文件，无法恢复：\n\n" +
                    "${meta.file.absolutePath}\n\n" +
                    "脚本名：${meta.name}",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
            danger = true,
            onConfirm = {
                pendingDelete = false
                SkillRunBus.delete(meta.name) { err ->
                    if (err == null) onDeleted()
                }
            },
            onDismiss = { pendingDelete = false }
        )
    }
}

private fun buildSkillInfo(meta: SkillMeta, config: SkillConfig): String {
    val sb = StringBuilder()
    sb.append(net.xinkong.furagent.shared.i18n.Localization.t("ui.description")).append(meta.description.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.none_2") }).append("\n")
    sb.append(net.xinkong.furagent.shared.i18n.Localization.t("ui.file_3")).append(meta.file.absolutePath).append("\n")
    sb.append(net.xinkong.furagent.shared.i18n.Localization.t("ui.config_file")).append(SkillStore.configFile(meta.name).absolutePath).append("\n")
    sb.append(net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_name")).append(SkillStore.TOOL_PREFIX).append(meta.name).append("\n")
    sb.append(net.xinkong.furagent.shared.i18n.Localization.t("ui.enabled")).append(if (config.enabled) "是" else "否").append("\n")
    sb.append(net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout")).append(SkillStore.effectiveTimeout(meta, config)).append(" 秒\n")
    if (meta.params.isEmpty()) {
        sb.append(net.xinkong.furagent.shared.i18n.Localization.t("ui.parameters_none"))
    } else {
        sb.append("参数：\n")
        meta.params.forEach { (k, p) ->
            sb.append("  · ").append(k)
            sb.append("（").append(p.type)
            if (p.required) sb.append("，必填")
            sb.append("）")
            if (p.description.isNotBlank()) sb.append("：").append(p.description)
            sb.append("\n")
        }
    }
    return sb.toString().trim()
}

// 配置弹窗

/**
 * 脚本配置编辑弹窗。
 *
 * 按脚本头部 CONFIG 声明渲染表单：
 *   - boolean → Switch
 *   - 其它 → 文本框（integer/number 提示数字）
 *   - secret:true → 密码框（打码显示，留空表示不修改）
 * 另外可以改超时（留空 = 用脚本默认）。
 */
@Composable
private fun SkillConfigDialog(
    meta: SkillMeta,
    config: SkillConfig,
    onDismiss: () -> Unit,
    onSaved: (SkillConfig) -> Unit
) {
    // 初始值：声明里的项 + 配置里多出来的项
    val keys = remember(meta.name) {
        LinkedHashSet<String>().apply {
            addAll(meta.configSpec.keys)
            addAll(config.values.keys)
        }.toList()
    }
    val values = remember(meta.name) {
        mutableStateMapOf<String, String>().apply {
            keys.forEach { k ->
                val spec = meta.configSpec[k]
                val v = config.valueOf(k, meta.configSpec)
                put(
                    k,
                    when {
                        spec?.secret == true -> ""          // 敏感项不回显，留空=不改
                        v == null -> ""
                        else -> v.toString()
                    }
                )
            }
        }
    }
    var timeoutText by remember(meta.name) {
        mutableStateOf(config.timeout?.toString() ?: "")
    }
    var saving by remember { mutableStateOf(false) }

    GlassDialog(
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_p_p1", meta.name),
        onDismiss = onDismiss,
        fullScreen = true,
        width = 520.dp,
        content = {
            Column(Modifier.fillMaxWidth()) {
                HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.these_values_are_stored_in_p_and_passed_to_the_script_at_run_p1", SkillStore.configFile(meta.name).name))
                Spacer(Modifier.height(16.dp))

                if (keys.isEmpty()) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.this_script_declares_no_config_items_no_config_in_the_header"),
                        fontSize = 13.sp,
                        color = TextSecondary()
                    )
                } else {
                    keys.forEach { k ->
                        val spec = meta.configSpec[k]
                        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    k,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = TextPrimary()
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    (spec?.type ?: "string") + if (spec?.secret == true) net.xinkong.furagent.shared.i18n.Localization.t("ui.sensitive_2") else "",
                                    fontSize = 11.sp,
                                    color = TextMuted()
                                )
                            }
                            if (spec != null && spec.description.isNotBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(spec.description, fontSize = 11.sp, color = TextSecondary())
                            }
                            Spacer(Modifier.height(6.dp))
                            if (spec?.type == "boolean") {
                                val cur = values[k] == "true"
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(
                                        checked = cur,
                                        onCheckedChange = { values[k] = it.toString() },
                                        colors = glassSwitchColors()
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        if (cur) "true" else "false",
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = TextSecondary()
                                    )
                                }
                            } else if (spec?.secret == true) {
                                // 敏感项：默认显示打码值（能看出已配置），点小眼睛才显示完整明文
                                var revealed by remember(meta.name, k) { mutableStateOf(false) }
                                val actual = config.valueOf(k, meta.configSpec)?.toString().orEmpty()
                                val shown = when {
                                    revealed -> values[k] ?: ""
                                    actual.isNotEmpty() -> SkillTools.maskSecret(actual)
                                    else -> ""
                                }
                                GlassTextField(
                                    value = shown,
                                    placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.not_configured"),
                                    monospace = true,
                                    visualTransformation = if (revealed) VisualTransformation.None
                                        else PasswordVisualTransformation(),
                                    trailingContent = {
                                        IconButton(
                                            onClick = {
                                                // 首次展开时把真实值填进编辑框，否则用户看到的是打码串
                                                if (!revealed && (values[k] ?: "").isEmpty()) {
                                                    values[k] = actual
                                                }
                                                revealed = !revealed
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                contentDescription = if (revealed) net.xinkong.furagent.shared.i18n.Localization.t("ui.hide") else net.xinkong.furagent.shared.i18n.Localization.t("ui.show"),
                                                tint = TextSecondary(),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    },
                                    onValueChange = { values[k] = it }
                                )
                            } else {
                                GlassTextField(
                                    value = values[k] ?: "",
                                    placeholder = when {
                                        spec?.type == "integer" || spec?.type == "number" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.number")
                                        else -> ""
                                    },
                                    onValueChange = { values[k] = it }
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                GlassTextField(
                    value = timeoutText,
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout_seconds_blank_uses_script_default_p_s_p1_2", meta.timeout),
                    placeholder = meta.timeout.toString(),
                    onValueChange = { timeoutText = it }
                )
            }
        },
        actions = {
            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), onClick = { EditorPageBus.close() })
            PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("common.save"), loading = saving) {
                // 组装新配置：敏感项留空则保留原值
                val newValues = LinkedHashMap<String, Any?>()
                keys.forEach { k ->
                    val spec = meta.configSpec[k]
                    val raw = values[k]?.trim().orEmpty()
                    if (spec?.secret == true && raw.isEmpty()) {
                        // 保留原值
                        config.values[k]?.let { newValues[k] = it }
                        return@forEach
                    }
                    if (raw.isEmpty()) return@forEach
                    newValues[k] = when (spec?.type) {
                        "integer" -> raw.toLongOrNull() ?: raw
                        "number" -> raw.toDoubleOrNull() ?: raw
                        "boolean" -> raw.equals("true", ignoreCase = true)
                        else -> raw
                    }
                }
                val newTimeout = timeoutText.trim().toIntOrNull()?.coerceIn(1, 3600)
                val newCfg = config.copy(timeout = newTimeout, values = newValues)
                saving = true
                SkillRunBus.saveConfig(meta.name, newCfg) { err ->
                    saving = false
                    if (err == null) {
                        onSaved(newCfg)
                        EditorPageBus.close()
                    }
                }
            }
        }
    )
}

// 试运行弹窗

@Composable
private fun SkillRunDialog(
    meta: SkillMeta,
    requireConfirm: Boolean,
    onDismiss: () -> Unit
) {
    val values = remember {
        mutableStateMapOf<String, String>().apply {
            meta.params.forEach { (k, p) ->
                put(k, if (p.type == "boolean") "true" else "")
            }
        }
    }
    var confirming by remember { mutableStateOf(false) }

    GlassDialog(
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.dry_run_p_p1", meta.name),
        onDismiss = onDismiss,
        content = {
            Column(Modifier.fillMaxWidth()) {
                HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.fill_in_parameters_before_running_this_actually_executes_the"))
                Spacer(Modifier.height(16.dp))

                if (meta.params.isEmpty()) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.this_script_needs_no_parameters"), fontSize = 13.sp, color = TextSecondary())
                } else {
                    meta.params.forEach { (k, p) ->
                        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    k,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = TextPrimary()
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    p.type + if (p.required) net.xinkong.furagent.shared.i18n.Localization.t("ui.required_3") else "",
                                    fontSize = 11.sp,
                                    color = TextMuted()
                                )
                            }
                            if (p.description.isNotBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(p.description, fontSize = 11.sp, color = TextSecondary())
                            }
                            Spacer(Modifier.height(6.dp))
                            if (p.type == "boolean") {
                                val cur = values[k] == "true"
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(
                                        checked = cur,
                                        onCheckedChange = { values[k] = it.toString() },
                                        colors = glassSwitchColors()
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        if (cur) "true" else "false",
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = TextSecondary()
                                    )
                                }
                            } else {
                                GlassTextField(
                                    value = values[k] ?: "",
                                    placeholder = if (p.type == "string") "" else net.xinkong.furagent.shared.i18n.Localization.t("ui.number"),
                                    onValueChange = { values[k] = it }
                                )
                            }
                        }
                    }
                }
            }
        },
        actions = {
            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), onClick = { EditorPageBus.close() })
            PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.run"), icon = Icons.Default.PlayArrow) {
                // 二次确认受 requireConfirmSkill 控制
                if (requireConfirm) {
                    confirming = true
                } else {
                    EditorPageBus.close()
                    SkillRunBus.run(meta, values.toMap())
                }
            }
        }
    )

    if (confirming) {
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_script_execution"),
            message = "将运行：${meta.file.absolutePath}\n\n" +
                    if (meta.params.isEmpty()) net.xinkong.furagent.shared.i18n.Localization.t("ui.no_parameters")
                    else meta.params.keys.joinToString("\n") { k -> "$k = ${values[k].orEmpty()}" },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.run"),
            danger = true,
            onConfirm = {
                confirming = false
                EditorPageBus.close()
                SkillRunBus.run(meta, values.toMap())
            },
            onDismiss = { confirming = false }
        )
    }
}