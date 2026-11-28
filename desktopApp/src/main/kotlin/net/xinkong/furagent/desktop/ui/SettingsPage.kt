package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.desktop.system.DesktopPlatform
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem
import net.xinkong.furagent.shared.data.Workflow

import androidx.compose.animation.*
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.desktop.system.DesktopVersion
import net.xinkong.furagent.desktop.system.TempCleaner
import net.xinkong.furagent.desktop.system.openExternalUrl
import net.xinkong.furagent.shared.ui.FeatureTab
import net.xinkong.furagent.shared.ui.SettingsNav
import net.xinkong.furagent.shared.ui.KnowledgeNavItem
import net.xinkong.furagent.shared.ui.KnowledgeNavGroupTitle
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ExpertPreset
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.update.UpdateChecker
import net.xinkong.furagent.shared.util.ApiUrlResolver
import net.xinkong.furagent.shared.util.ModelDiscovery
import java.io.File

// Store i18n keys, not resolved strings. Resolving at class load locks labels to
// the language active at startup and ignores later language changes.
val HIDDEN_GROUPS: List<Pair<String, String>> = listOf(
    "appearance" to "ui.appearance",
    "files" to "ui.file",
    "model" to "ui.model",
    "agent" to "ui.agent",
    "image" to "ui.image_compression",
    "notification" to "ui.notifications_voice",
    "security" to "ui.security_confirmation",
    "env" to "ui.environment_detection",
    "storage" to "ui.file_storage_location",
    "workflow" to "ui.workflow",
    "backup" to "ui.backup_restore",
    "service" to "ui.service"
)

@Composable
fun SettingsPage(
    settings: DesktopSettings,
    onSettingsChange: (DesktopSettings) -> Unit,
    onExportAll: () -> Unit,
    onImport: () -> Unit,
    /** 是否检测到新版本，用于在「关于我们」分组标题上点红点 */
    hasUpdate: Boolean = false,
    /** 手动检查更新（忽略缓存） */
    onCheckUpdate: () -> Unit = {},
    /** 一键下载更新包（检测到更新时可用） */
    onDownloadUpdate: () -> Unit = {}
) {
    var wfRefreshKey by remember { mutableIntStateOf(0) }
    var showWorkflowEditor by remember { mutableStateOf(false) }
    var editingWorkflow by remember { mutableStateOf<Workflow?>(null) }
    var editingProfile by remember { mutableStateOf<DesktopModelProfile?>(null) }
    var showAddProfile by remember { mutableStateOf(false) }
    var showAddImageProfile by remember { mutableStateOf(false) }
    var pendingDeleteProfileId by remember { mutableStateOf<String?>(null) }
    var infoMsg by remember { mutableStateOf<String?>(null) }

    // 模型自动发现：保存裸 base 后探测 /models，弹窗让用户确认批量添加
    var discoveryResult by remember { mutableStateOf<ModelDiscovery.Result?>(null) }
    var discoverySource by remember { mutableStateOf<DesktopModelProfile?>(null) }
    val discoveryScope = rememberCoroutineScope()

    val hidden = settings.hiddenSettings
    fun isVisible(key: String) = key !in hidden

    // 分组导航：设置组按 SettingsNav 归类，只渲染当前选中分组。
    // 各组的展开状态保存在 settings.collapsedGroups，切分组不会丢失。
    var selectedSection by rememberSaveable { mutableStateOf(SettingsNav.sections.first().key) }
    fun inSection(groupKey: String): Boolean {
        val section = SettingsNav.sectionOf(groupKey) ?: return true
        return section == selectedSection
    }

    fun toggleGroup(key: String) {
        val newCollapsed = if (key in settings.collapsedGroups) {
            settings.collapsedGroups - key
        } else {
            settings.collapsedGroups + key
        }
        onSettingsChange(settings.copy(collapsedGroups = newCollapsed))
    }

    fun isExpanded(key: String) = key !in settings.collapsedGroups

    fun sectionSubtitle(key: String): String = when (key) {
        "basics" -> "ui.settings_group_basics_hint"
        "intelligence" -> "ui.settings_group_intelligence_hint"
        "privacy" -> "ui.settings_group_privacy_hint"
        "system" -> "ui.settings_group_system_hint"
        else -> "ui.settings_subtitle_configure_agent"
    }

    Row(Modifier.fillMaxSize()) {
        // 左侧分组导航：与知识库页同一套设计语言（196dp / 34dp 行 / hover 显底 / 12sp）。
        Column(
            Modifier
                .width(196.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .padding(horizontal = 8.dp, vertical = 12.dp)
        ) {
            KnowledgeNavGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("common.settings"))
            SettingsNav.sections.forEach { section ->
                KnowledgeNavItem(
                    label = net.xinkong.furagent.shared.i18n.Localization.t(section.titleKey),
                    icon = section.icon,
                    selected = section.key == selectedSection,
                    onClick = { selectedSection = section.key }
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.settings_subtitle_configure_agent"),
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }

        Column(Modifier.weight(1f).fillMaxHeight()) {
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("common.settings"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t(sectionSubtitle(selectedSection))
        )

        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val reduceMotion = net.xinkong.furagent.shared.ui.LocalReducedMotion.current
            val sectionFadeMs = net.xinkong.furagent.shared.ui.Motion.duration(
                net.xinkong.furagent.shared.ui.Motion.NORMAL_MS, reduceMotion
            )
            androidx.compose.animation.AnimatedContent(
                targetState = selectedSection,
                transitionSpec = {
                    fadeIn(tween(sectionFadeMs)) togetherWith fadeOut(tween(sectionFadeMs))
                },
                label = "settingsSection"
            ) { activeSection ->
            ScrollableColumn(
                Modifier
                    .widthIn(max = 1400.dp)
                    .fillMaxWidth()
                    .padding(
                        horizontal = Spacing.PAGE_H,
                        vertical = Spacing.PAGE_V,
                    )
                    .animateContentSize(
                        animationSpec = furSpec(Motion.SLOW_MS)
                    ),
                verticalArrangement = Arrangement.spacedBy(Spacing.CARD_GAP)
            ) {
                // 外观
                if (isVisible("appearance") && inSection("appearance")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.appearance"),
                        groupKey = "appearance",
                        expanded = isExpanded("appearance"),
                        onToggle = { toggleGroup("appearance") }
                    ) {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.theme"), fontSize = 13.sp, color = TextSecondary())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_system"), "system", settings.themeMode) {
                                onSettingsChange(settings.copy(themeMode = it))
                            }
                            ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.light"), "light", settings.themeMode) {
                                onSettingsChange(settings.copy(themeMode = it))
                            }
                            ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.dark"), "dark", settings.themeMode) {
                                onSettingsChange(settings.copy(themeMode = it))
                            }
                        }

                        // 语言切换：跟随系统 / 中文 / English，切换即时生效并持久化。
                        Spacer(Modifier.height(10.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.language"), fontSize = 13.sp, color = TextSecondary())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val langOptions = listOf(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_system") to "system",
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.chinese") to "zh",
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.english") to "en"
                            )
                            langOptions.forEach { (label, value) ->
                                ThemeOption(label, value, settings.languageMode) {
                                    net.xinkong.furagent.shared.i18n.Localization.setLanguageMode(
                                        net.xinkong.furagent.shared.i18n.Localization.LanguageMode.from(value)
                                    )
                                    onSettingsChange(settings.copy(languageMode = value))
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))
                        GlassDivider(color = BorderSubtle())
                        Spacer(Modifier.height(4.dp))

                        GlassSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.desktop_overlay"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.always_on_top_ai_status_draggable_and_snap_to_edge") +
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.once_closed_it_can_only_be_reopened_here_in_settings"),
                            checked = settings.floatingWindowEnabled
                        ) { onSettingsChange(settings.copy(floatingWindowEnabled = it)) }
                    }
                }

                // 文件
                if (isVisible("files") && inSection("files")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.file"),
                        groupKey = "files",
                        expanded = isExpanded("files"),
                        onToggle = { toggleGroup("files") }
                    ) {
                        SubSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.download_directory")) {
                            HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.files_pushed_from_phone_and_ai_downloads_land_here_leave_bla"))
                            var dirInput by remember { mutableStateOf(settings.receiveDir) }
                            LaunchedEffect(settings.receiveDir) {
                                if (dirInput != settings.receiveDir) dirInput = settings.receiveDir
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                GlassTextField(
                                    value = dirInput,
                                    onValueChange = { dirInput = it },
                                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.download_directory"),
                                    placeholder = DesktopPaths.receivedDir().absolutePath,
                                    monospace = true,
                                    modifier = Modifier.weight(1f)
                                )
                                SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.app")) {
                                    val v = dirInput.trim().ifBlank { DesktopPaths.receivedDir().absolutePath }
                                    onSettingsChange(settings.copy(receiveDir = v))
                                }
                                SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.default")) {
                                    val v = DesktopPaths.receivedDir().absolutePath
                                    dirInput = v
                                    onSettingsChange(settings.copy(receiveDir = v))
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "当前：${settings.receiveDir}",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted()
                            )
                        }
                    }
                }

                // 模型
                if (isVisible("model") && inSection("model")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.model"),
                        groupKey = "model",
                        expanded = isExpanded("model"),
                        onToggle = { toggleGroup("model") }
                    ) {
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.tap_a_card_to_switch_model_chat_and_image_models_are_separat"))

                        // 对话模型组
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_model"), fontSize = 12.sp, color = TextMuted())
                        Spacer(Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            settings.chatProfiles().forEach { profile ->
                                key(profile.id) {
                                    ModelProfileCard(
                                        profile = profile,
                                        isCurrent = profile.id == settings.currentProfileId,
                                        onSetCurrent = {
                                            onSettingsChange(settings.copy(currentProfileId = profile.id))
                                        },
                                        onEdit = { editingProfile = profile },
                                        onDelete = { pendingDeleteProfileId = profile.id }
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        SecondaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_chat_model"),
                            icon = Icons.Default.Add,
                            modifier = Modifier.fillMaxWidth()
                        ) { showAddProfile = true }

                        Spacer(Modifier.height(14.dp))

                        // 文生图模型组：卡片上直接选中，不再另设下拉框
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.image_generation_model"), fontSize = 12.sp, color = TextMuted())
                        Spacer(Modifier.height(6.dp))
                        val imageProfiles = settings.imageProfiles()
                        if (imageProfiles.isEmpty()) {
                            HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_image_model_yet_add_one_to_enable_ai_image_generation"))
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                imageProfiles.forEach { profile ->
                                    key(profile.id) {
                                        ModelProfileCard(
                                            profile = profile,
                                            isCurrent = false,
                                            isImageSelected = profile.id == settings.imageProfileId,
                                            onSetCurrent = { },
                                            onSetImage = {
                                                // 再点一次已选中的 → 取消选择（不启用生图）
                                                val newId = if (settings.imageProfileId == profile.id) "" else profile.id
                                                onSettingsChange(settings.copy(imageProfileId = newId))
                                            },
                                            onEdit = { editingProfile = profile },
                                            onDelete = { pendingDeleteProfileId = profile.id }
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        SecondaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_image_model"),
                            icon = Icons.Default.Add,
                            modifier = Modifier.fillMaxWidth()
                        ) { showAddImageProfile = true }

                        Spacer(Modifier.height(8.dp))
                        GlassDivider(color = BorderSubtle())
                        Spacer(Modifier.height(8.dp))

                        ApiKeySourceSection(
                            settings = settings,
                            onSettingsChange = onSettingsChange
                        )

                    }
                }

                // 智能体
                if (isVisible("agent") && inSection("agent")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.agent"),
                        groupKey = "agent",
                        expanded = isExpanded("agent"),
                        onToggle = { toggleGroup("agent") }
                    ) {
                        SubSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.context")) {
                            var loopsInput by remember { mutableStateOf(settings.maxToolCallLoops.toString()) }
                            LaunchedEffect(settings.maxToolCallLoops) {
                                if (loopsInput != settings.maxToolCallLoops.toString()) {
                                    loopsInput = settings.maxToolCallLoops.toString()
                                }
                            }
                            // 上下文预算不再在此重复：输入框右下角的用量胶囊点开后可直接调节，
                            // 那里能看到实际占用率，调节反馈更直观。
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.max_tool_call_loops"), fontSize = 13.sp, color = TextPrimary())
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.higher_values_allow_more_consecutive_steps_recommended_20_50"),
                                        fontSize = 11.sp,
                                        color = TextMuted()
                                    )
                                }
                                OutlinedTextField(
                                    value = loopsInput,
                                    onValueChange = { s ->
                                        val filtered = s.filter { it.isDigit() }.take(10)
                                        loopsInput = filtered
                                        val v = filtered.toIntOrNull()
                                        if (v != null && v >= 1) {
                                            onSettingsChange(settings.copy(maxToolCallLoops = v))
                                        }
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(Radius.SM),
                                    modifier = Modifier.width(110.dp),
                                    textStyle = androidx.compose.ui.text.TextStyle(
                                        color = TextPrimary(),
                                        fontSize = 13.sp,
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = CardColor(),
                                        unfocusedContainerColor = CardColor(),
                                        focusedBorderColor = AccentColor(),
                                        unfocusedBorderColor = BorderColor()
                                    )
                                )
                            }

                            // 会话摘要模型选择
                            Spacer(Modifier.height(8.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_summary_model"), fontSize = 13.sp, color = TextPrimary())
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.on_first_open_each_day_compress_history_into_a_one_line_tag"),
                                        fontSize = 11.sp,
                                        color = TextMuted()
                                    )
                                }
                                var summaryMenuOpen by remember { mutableStateOf(false) }
                                val summaryName = settings.profiles
                                    .firstOrNull { it.id == settings.summaryProfileId }?.name ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled")
                                Box {
                                    SecondaryButton(
                                        text = summaryName,
                                        icon = Icons.Default.ExpandMore,
                                        modifier = Modifier.width(160.dp)
                                    ) { summaryMenuOpen = true }
                                    CompactDropdownMenu(
                                        expanded = summaryMenuOpen,
                                        onDismissRequest = { summaryMenuOpen = false },
                                        containerColor = CardColor()
                                    ) {
                                        CompactDropdownMenuItem(
                                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled"), fontSize = 12.sp, color = TextPrimary()) },
                                            onClick = {
                                                summaryMenuOpen = false
                                                onSettingsChange(settings.copy(summaryProfileId = ""))
                                            }
                                        )
                                        settings.profiles.forEach { p ->
                                            CompactDropdownMenuItem(
                                                text = { Text(p.name, fontSize = 12.sp, color = TextPrimary()) },
                                                onClick = {
                                                    summaryMenuOpen = false
                                                    onSettingsChange(settings.copy(summaryProfileId = p.id))
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            // 上下文压缩模型（同会话摘要模型样式）
                            Spacer(Modifier.height(8.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.context_compaction_model"), fontSize = 13.sp, color = TextPrimary())
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.model_used_to_compress_older_conversations_into_fact_summari"),
                                        fontSize = 11.sp,
                                        color = TextMuted()
                                    )
                                }
                                var compactMenuOpen by remember { mutableStateOf(false) }
                                val compactName = settings.chatProfiles()
                                    .firstOrNull { it.id == settings.compactProfileId }?.name ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_summary_model")
                                Box {
                                    SecondaryButton(
                                        text = compactName,
                                        icon = Icons.Default.ExpandMore,
                                        modifier = Modifier.width(160.dp)
                                    ) { compactMenuOpen = true }
                                    CompactDropdownMenu(
                                        expanded = compactMenuOpen,
                                        onDismissRequest = { compactMenuOpen = false },
                                        containerColor = CardColor()
                                    ) {
                                        CompactDropdownMenuItem(
                                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_summary_model"), fontSize = 12.sp, color = TextPrimary()) },
                                            onClick = {
                                                compactMenuOpen = false
                                                onSettingsChange(settings.copy(compactProfileId = ""))
                                            }
                                        )
                                        settings.chatProfiles().forEach { p ->
                                            CompactDropdownMenuItem(
                                                text = { Text(p.name, fontSize = 12.sp, color = TextPrimary()) },
                                                onClick = {
                                                    compactMenuOpen = false
                                                    onSettingsChange(settings.copy(compactProfileId = p.id))
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            // 子代理模型选择（同会话摘要模型样式）
                            Spacer(Modifier.height(8.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.sub_agent_model"), fontSize = 13.sp, color = TextPrimary())
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.model_used_when_ai_dispatches_sub_agents_run_sub_session"),
                                        fontSize = 11.sp,
                                        color = TextMuted()
                                    )
                                }
                                var subAgentMenuOpen by remember { mutableStateOf(false) }
                                val subAgentName = settings.profiles
                                    .firstOrNull { it.id == settings.subAgentProfileId && it.kind != "image" }?.name
                                    ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_main_model")
                                Box {
                                    SecondaryButton(
                                        text = subAgentName,
                                        icon = Icons.Default.ExpandMore,
                                        modifier = Modifier.width(160.dp)
                                    ) { subAgentMenuOpen = true }
                                    CompactDropdownMenu(
                                        expanded = subAgentMenuOpen,
                                        onDismissRequest = { subAgentMenuOpen = false },
                                        containerColor = CardColor()
                                    ) {
                                        CompactDropdownMenuItem(
                                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_main_model"), fontSize = 12.sp, color = TextPrimary()) },
                                            onClick = {
                                                subAgentMenuOpen = false
                                                onSettingsChange(settings.copy(subAgentProfileId = ""))
                                            }
                                        )
                                        settings.chatProfiles().forEach { p ->
                                            CompactDropdownMenuItem(
                                                text = { Text(p.name, fontSize = 12.sp, color = TextPrimary()) },
                                                onClick = {
                                                    subAgentMenuOpen = false
                                                    onSettingsChange(settings.copy(subAgentProfileId = p.id))
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        SubSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.system_prompt_2")) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PromptModeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.append_default_rules"), "append", settings.systemPromptMode) {
                                    onSettingsChange(settings.copy(systemPromptMode = it))
                                }
                                PromptModeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.fully_replace"), "replace", settings.systemPromptMode) {
                                    onSettingsChange(settings.copy(systemPromptMode = it))
                                }
                            }

                            if (settings.systemPromptMode == "replace") {
                                HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.fully_replaces_built_in_rules_supports_time_and_os_placehold"))
                                GlassTextField(
                                    settings.systemPromptFull,
                                    { onSettingsChange(settings.copy(systemPromptFull = it)) },
                                    placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_you_are_an_assistant_that_only_handles_files"),
                                    singleLine = false, minLines = 8, maxLines = 16
                                )
                            } else {
                                HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.the_following_is_appended_after_the_built_in_rules_supports"))
                                GlassTextField(
                                    settings.systemPromptAddon,
                                    { onSettingsChange(settings.copy(systemPromptAddon = it)) },
                                    placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_keep_answers_brief"),
                                    singleLine = false, minLines = 3, maxLines = 6
                                )
                            }
                        }
                    }
                }

                // 图片压缩
                if (isVisible("image") && inSection("image")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.image_compression"),
                        groupKey = "image",
                        expanded = isExpanded("image"),
                        onToggle = { toggleGroup("image") }
                    ) {
                        GlassSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_compress_before_sending"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.reduce_size_and_jpeg_quality"),
                            settings.imageCompress
                        ) {
                            onSettingsChange(settings.copy(imageCompress = it))
                        }
                        Spacer(Modifier.height(4.dp))
                        Column {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t(
                                    "ui.compression_quality", settings.imageCompressQuality
                                ),
                                fontSize = 13.sp,
                                color = if (settings.imageCompress) TextPrimary() else TextMuted()
                            )
                            GradientSlider(
                                value = settings.imageCompressQuality.toFloat(),
                                onValueChange = { v ->
                                    onSettingsChange(settings.copy(imageCompressQuality = v.toInt()))
                                },
                                valueRange = 30f..100f,
                                enabled = settings.imageCompress
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t(
                                    "ui.max_edge_limit", settings.imageCompressMaxDim
                                ),
                                fontSize = 13.sp,
                                color = if (settings.imageCompress) TextPrimary() else TextMuted()
                            )
                            GradientSlider(
                                value = settings.imageCompressMaxDim.toFloat(),
                                onValueChange = { v ->
                                    onSettingsChange(
                                        settings.copy(
                                            imageCompressMaxDim = ((v / 64).toInt() * 64).coerceIn(320, 4096)
                                        )
                                    )
                                },
                                valueRange = 320f..4096f,
                                enabled = settings.imageCompress
                            )
                        }
                    }
                }

                // 通知与语音
                if (isVisible("notification") && inSection("notification")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.notifications_voice"),
                        groupKey = "notification",
                        expanded = isExpanded("notification"),
                        onToggle = { toggleGroup("notification") }
                    ) {
                        GlassSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_read_ai_replies_aloud"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.read_content_aloud_after_each_ai_reply"),
                            settings.autoSpeak
                        ) {
                            onSettingsChange(settings.copy(autoSpeak = it))
                        }
                        Spacer(Modifier.height(10.dp))
                        GlassSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.notify_on_final_reply"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.notify_on_final_reply_desc"),
                            settings.notifyFinalReply
                        ) {
                            onSettingsChange(settings.copy(notifyFinalReply = it))
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.expert_presets"),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.injects_role_based_work_conventions_into_the_system_prompt_d"),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ExpertPreset.entries.forEach { preset ->
                                FeatureTab(
                                    label = net.xinkong.furagent.shared.i18n.Localization.t(preset.labelKey),
                                    selected = settings.expertPreset == preset.id,
                                    accent = MaterialTheme.colorScheme.primary,
                                    unselectedBorder = MaterialTheme.colorScheme.outline,
                                    unselectedText = MaterialTheme.colorScheme.onSurfaceVariant
                                ) {
                                    onSettingsChange(settings.copy(expertPreset = preset.id))
                                }
                            }
                        }
                    }
                }

                // 安全确认
                if (isVisible("security") && inSection("security")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.security_confirmation"),
                        groupKey = "security",
                        expanded = isExpanded("security"),
                        onToggle = { toggleGroup("security") }
                    ) {
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.when_off_ai_performs_the_action_without_a_confirmation_promp"))
                        GlassSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_deleting_files"), net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_on_ai_delete"), settings.requireConfirmDelete) {
                            onSettingsChange(settings.copy(requireConfirmDelete = it))
                        }
                        GlassSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_writing_files"), net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_on_overwrite_append"), settings.requireConfirmWrite) {
                            onSettingsChange(settings.copy(requireConfirmWrite = it))
                        }
                        GlassSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_shell_commands"), net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_on_system_commands"), settings.requireConfirmShell) {
                            onSettingsChange(settings.copy(requireConfirmShell = it))
                        }
                        GlassSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_running_custom_scripts"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.popup_before_ai_calls_skill_op_run_to_run_a_script"),
                            settings.requireConfirmSkill
                        ) {
                            onSettingsChange(settings.copy(requireConfirmSkill = it))
                        }
                        GlassSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_python_execution"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.popup_before_running_python_code_py_files_or_pip_installs"),
                            settings.requireConfirmPython
                        ) {
                            onSettingsChange(settings.copy(requireConfirmPython = it))
                        }

                        // —— 新功能开关 ——
                        // 「底部状态栏」「修改文件列表」已移除开关：功能强制常开；
                        // 「AI 建议新对话」已废弃（由子代理 run_sub_session 取代）；
                        // 「修改历史」入口已移到聊天页底栏。
                        GlassSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.pre_write_backup_restore"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_archive_before_overwriting_a_file_one_click_restore_fro"),
                            settings.fileBackupEnabled
                        ) {
                            onSettingsChange(settings.copy(fileBackupEnabled = it))
                        }
                    }
                }

                // 环境检测
                if (isVisible("env") && inSection("env")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.environment_detection"),
                        groupKey = "env",
                        expanded = isExpanded("env"),
                        onToggle = { toggleGroup("env") }
                    ) {
                        EnvDetectSection(
                            settings = settings,
                            onSettingsChange = onSettingsChange,
                            onInfo = { infoMsg = it }
                        )
                    }
                }

                // 工具开关已移至侧边栏「功能」页：内置工具按分类折叠，MCP 按服务器聚合。
                // 文件存储位置
                if (isVisible("storage") && inSection("storage")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.file_storage_location"),
                        groupKey = "storage",
                        expanded = isExpanded("storage"),
                        onToggle = { toggleGroup("storage") }
                    ) {
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.the_following_directories_are_managed_by_furagent_ai_places"))
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.config_files"), DesktopPaths.configDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_data"), DesktopPaths.sessionDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts"), DesktopPaths.scriptsDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.screenshot"), DesktopPaths.screenshotsDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.receive_files"), DesktopPaths.receivedDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_export_backup"), DesktopPaths.exportsDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_image"), DesktopPaths.importedImagesDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.temporary_files"), DesktopPaths.tempDir().absolutePath)
                            GlassDivider(color = BorderSubtle())
                            StoragePathRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.logs"), DesktopPaths.logsDir().absolutePath)
                        }

                        Spacer(Modifier.height(4.dp))
                        GlassDivider(color = BorderSubtle())
                        Spacer(Modifier.height(4.dp))

                        TempCleanupSection(
                            settings = settings,
                            onSettingsChange = onSettingsChange,
                            onInfo = { infoMsg = it }
                        )

                        Spacer(Modifier.height(4.dp))
                        GlassDivider(color = BorderSubtle())
                        Spacer(Modifier.height(4.dp))

                        SecondaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_furagent_root_directory"),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            try {
                                val dir = DesktopPaths.rootDir()
                                val os = DesktopPlatform.nameLower
                                val cmd = when {
                                    os.contains("win") -> arrayOf("explorer", dir.absolutePath)
                                    os.contains("mac") -> arrayOf("open", dir.absolutePath)
                                    else -> arrayOf("xdg-open", dir.absolutePath)
                                }
                                ProcessBuilder(*cmd).start()
                            } catch (_: Exception) { }
                        }
                    }
                }

                // 工作流
                if (isVisible("workflow") && inSection("workflow")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.workflow"),
                        groupKey = "workflow",
                        expanded = isExpanded("workflow"),
                        onToggle = { toggleGroup("workflow") }
                    ) {
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.workflows_chain_multiple_tool_calls_into_a_named_flow_execut"))
                        var workflows by remember { mutableStateOf(emptyList<Workflow>()) }
                        LaunchedEffect(wfRefreshKey) {
                            workflows = withContext(Dispatchers.IO) { WorkflowStore.list() }
                        }
                        if (workflows.isEmpty()) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_workflows"), fontSize = 12.sp, color = TextMuted())
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                workflows.forEach { w ->
                                    key(w.id) {
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(Radius.SM))
                                                .background(CardStrongColor())
                                                .padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    w.name,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = TextPrimary()
                                                )
                                                if (w.description.isNotBlank())
                                                    Text(
                                                        w.description,
                                                        fontSize = 11.sp,
                                                        color = TextSecondary()
                                                    )
                                                Text(
                                                    "${w.steps.size} 步 · 参数：${
                                                        w.params.joinToString(", ").ifBlank { "无" }
                                                    }",
                                                    fontSize = 11.sp,
                                                    color = TextMuted()
                                                )
                                            }
                                            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("common.edit")) {
                                                editingWorkflow = w; showWorkflowEditor = true
                                            }
                                            Spacer(Modifier.width(6.dp))
                                            DangerButton(text = net.xinkong.furagent.shared.i18n.Localization.t("common.delete")) {
                                                WorkflowStore.delete(w.id); wfRefreshKey++
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        SecondaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_workflow"),
                            modifier = Modifier.fillMaxWidth()
                        ) { editingWorkflow = null; showWorkflowEditor = true }
                    }
                }

                // 备份与恢复
                if (isVisible("backup") && inSection("backup")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.backup_restore"),
                        groupKey = "backup",
                        expanded = isExpanded("backup"),
                        onToggle = { toggleGroup("backup") }
                    ) {
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_to_furagent_exports_api_keys_obfuscated"))
                        PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.export_all_conversations_settings"), modifier = Modifier.fillMaxWidth()) { onExportAll() }
                        Spacer(Modifier.height(6.dp))
                        SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.import_backup_json"), modifier = Modifier.fillMaxWidth()) { onImport() }
                    }
                }

                // 服务
                if (isVisible("service") && inSection("service")) {
                    SettingGroup(
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.service"),
                        groupKey = "service",
                        expanded = isExpanded("service"),
                        onToggle = { toggleGroup("service") }
                    ) {
                        GlassTextField(
                            settings.port.toString(),
                            { s ->
                                val p = s.toIntOrNull()
                                if (p != null && p in 1..65535) onSettingsChange(settings.copy(port = p))
                            },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.listen_port"), placeholder = "8425"
                        )
                        HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.restart_the_app_after_changing_the_port"))

                        GlassDivider(color = BorderSubtle())

                        // reg query 会 fork 进程并 waitFor(3s)，绝不能在组合期跑。
                        var autostartEnabled by remember { mutableStateOf(false) }
                        val autostartSupported = isAutoStartSupported()
                        LaunchedEffect(Unit) {
                            autostartEnabled = withContext(Dispatchers.IO) { isAutoStartEnabled() }
                        }

                        GlassSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.launch_at_startup"),
                            subtitle = when {
                                !autostartSupported -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_supported_on_this_system_windows_only")
                                autostartEnabled -> net.xinkong.furagent.shared.i18n.Localization.t("ui.enabled_furagent_runs_automatically_after_login")
                                else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.once_closed_it_must_be_started_manually")
                            },
                            checked = autostartEnabled,
                            enabled = autostartSupported
                        ) { want ->
                            discoveryScope.launch {
                                val (ok, msg) = withContext(Dispatchers.IO) { setAutoStartEnabled(want) }
                                val enabled = withContext(Dispatchers.IO) { isAutoStartEnabled() }
                                autostartEnabled = enabled
                                if (ok) {
                                    infoMsg = if (enabled) net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_start_at_boot_enabled") else net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_start_at_boot_disabled")
                                } else {
                                    infoMsg = msg
                                }
                            }
                        }

                        GlassDivider(color = BorderSubtle())

                        // 关闭行为 关闭主窗口时是真退出，还是缩到托盘继续跑。
                        // 放在「服务」组：它和开机自启动一样，都属于
                        // 「这个程序在后台怎么活着」。
                        GlassSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.minimize_to_tray_on_close"),
                            subtitle = if (settings.closeToTray) {
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.clicking_only_hides_the_window_background_tasks_keep_running")
                            } else {
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.clicking_exits_directly_running_tasks_will_be_interrupted")
                            },
                            checked = settings.closeToTray
                        ) { want ->
                            // 开关本身就是结果，不再弹提示框
                            onSettingsChange(settings.copy(closeToTray = want))
                        }
                    }
                }

                // 关于我们
                if (inSection("about")) {
                SettingGroup(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.about_us"),
                    groupKey = "about",
                    expanded = isExpanded("about"),
                    onToggle = { toggleGroup("about") },
                    badge = hasUpdate
                ) {
                    Text(
                        "FurAgent v${DesktopVersion.current()}",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = TextPrimary()
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (hasUpdate) net.xinkong.furagent.shared.i18n.Localization.t("ui.a_new_version_is_available_tap_the_button_below_to_view") else net.xinkong.furagent.shared.i18n.Localization.t("ui.already_the_latest_version"),
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = if (hasUpdate) AccentColor() else TextSecondary()
                    )

                    Spacer(Modifier.height(12.dp))
                    GlassDivider(color = BorderSubtle())
                    Spacer(Modifier.height(12.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // 检测到更新时，主按钮直接下安装包；否则是普通项目页入口
                        if (hasUpdate) {
                            PrimaryButton(
                                text = net.xinkong.furagent.shared.i18n.Localization.t("ui.download_update"),
                                onClick = onDownloadUpdate
                            )
                        }
                        SecondaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.qq_group"),
                            onClick = { openExternalUrl(UpdateChecker.QQ_GROUP_URL) }
                        )
                        SecondaryButton(
                            text = if (hasUpdate) net.xinkong.furagent.shared.i18n.Localization.t("ui.update_page") else "GitHub",
                            onClick = {
                                openExternalUrl(
                                    if (hasUpdate) UpdateChecker.RELEASES_URL
                                    else UpdateChecker.PROJECT_URL
                                )
                            }
                        )
                        SecondaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.check_for_updates"),
                            onClick = onCheckUpdate
                        )
                    }
                }
                }

                // 高级
                if (inSection("advanced")) {
                SettingGroup(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.advanced"),
                    groupKey = "advanced",
                    expanded = isExpanded("advanced"),
                    onToggle = { toggleGroup("advanced") }
                ) {
                    HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.when_checked_the_group_is_hidden_above_this_group_cannot_be"))
                    // 体验优化 一键恢复所有隐藏分组
                    if (settings.hiddenSettings.isNotEmpty()) {
                        SecondaryButton(
                            text = net.xinkong.furagent.shared.i18n.Localization.t("ui.show_all"),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            onSettingsChange(settings.copy(hiddenSettings = emptySet()))
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        HIDDEN_GROUPS.forEachIndexed { i, (key, labelKey) ->
                            GlassSwitchRow(
                                title = net.xinkong.furagent.shared.i18n.Localization.t(labelKey),
                                subtitle = null,
                                checked = key in settings.hiddenSettings
                            ) { checked ->
                                val newSet = if (checked) settings.hiddenSettings + key
                                else settings.hiddenSettings - key
                                onSettingsChange(settings.copy(hiddenSettings = newSet))
                            }
                            if (i != HIDDEN_GROUPS.lastIndex) GlassDivider(color = BorderSubtle())
                        }
                    }
                }
                }

                Spacer(Modifier.height(32.dp))
            }
            }
        }
        }
    }

    // 弹窗
    editingProfile?.let { profile ->
        EditModelProfileDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_model"),
            initial = profile,
            onDismiss = { editingProfile = null },
            onConfirm = { updated ->
                onSettingsChange(
                    settings.copy(
                        profiles = settings.profiles.map { if (it.id == updated.id) updated else it }
                    )
                )
                editingProfile = null
            }
        )
    }

    if (showAddProfile) {
        EditModelProfileDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_chat_model"),
            initial = DesktopModelProfile(
                id = "custom_${System.currentTimeMillis()}",
                name = "", baseUrl = "", model = "", kind = "chat"
            ),
            onDismiss = { showAddProfile = false },
            onConfirm = { newProfile ->
                onSettingsChange(
                    settings.copy(
                        profiles = settings.profiles + newProfile,
                        currentProfileId = newProfile.id
                    )
                )
                showAddProfile = false
                // 只填了裸 base（如 https://api.xiaomimimo.com/v1）时，
                // 自动探测模型列表，弹窗让用户批量添加
                if (ApiUrlResolver.isBareBase(newProfile.baseUrl)) {
                    discoveryScope.launch {
                        val r = ModelDiscovery.discover(
                            baseUrl = newProfile.baseUrl,
                            protocol = newProfile.protocol,
                            apiKey = newProfile.apiKey
                        ) { url, headers ->
                            val req = okhttp3.Request.Builder().url(url).get().apply {
                                headers.forEach { (k, v) -> addHeader(k, v) }
                            }.build()
                            // discover 的 httpGet 是 suspend，但 lambda 仍跑在 launch 的 Main dispatcher：
                            // OkHttp execute() 是同步阻塞调用，必须显式切 IO，否则探测时整页卡死。
                            withContext(Dispatchers.IO) {
                                val client = okhttp3.OkHttpClient.Builder()
                                    .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                                    .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                                    .build()
                                client.newCall(req).execute().use { resp ->
                                    resp.code to resp.body.string()
                                }
                            }
                        }
                        if (r.ok) {
                            discoveryResult = r
                            discoverySource = newProfile
                        } else {
                            // 探测失败也要告诉用户，否则看起来像「什么都没发生」
                            infoMsg = "自动探测失败（${r.error}）。请手动填写模型名称。"
                        }
                    }
                }
            })
    }

    if (showAddImageProfile) {
        EditModelProfileDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_image_model"),
            initial = DesktopModelProfile(
                id = "image_${System.currentTimeMillis()}",
                name = "", baseUrl = "", model = "", kind = "image"
            ),
            onDismiss = { showAddImageProfile = false },
            onConfirm = { newProfile ->
                onSettingsChange(
                    settings.copy(
                        profiles = settings.profiles + newProfile,
                        imageProfileId = newProfile.id
                    )
                )
                showAddImageProfile = false
            }
        )
    }

    // 模型自动发现结果弹窗
    discoveryResult?.let { result ->
        val src = discoverySource
        // 过滤掉语音/嵌入等非对话模型
        val chatModels = result.modelIds.filter { !ModelDiscovery.isNonChatModel(it) }
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.detected_p_models_p1", chatModels.size),
            message = buildString {
                append("探测地址：${result.probeUrl}\n\n")
                append("是否把这些模型全部添加到模型列表？\n\n")
                chatModels.take(30).forEach { append("· $it\n") }
                if (chatModels.size > 30) append("...（还有 ${chatModels.size - 30} 个）")
            },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_all"),
            onConfirm = {
                if (src != null && chatModels.isNotEmpty()) {
                    val provider = ModelDiscovery.hostOf(src.baseUrl)
                    val chatEndpoint = ApiUrlResolver.toChatEndpoint(src.baseUrl, src.protocol)
                    val newProfiles = chatModels.map { mid ->
                        DesktopModelProfile(
                            id = "custom_${System.currentTimeMillis()}_${mid.hashCode()}",
                            name = if (provider.isBlank()) mid else "$provider · $mid",
                            baseUrl = chatEndpoint,
                            model = mid,
                            apiKey = src.apiKey,
                            protocol = src.protocol
                        )
                    }
                    // 去掉刚才手动加的那个空模型
                    val cleaned = settings.profiles.filter { it.id != src.id }
                    onSettingsChange(
                        settings.copy(
                            profiles = cleaned + newProfiles,
                            currentProfileId = newProfiles.first().id
                        )
                    )
                }
                discoveryResult = null
                discoverySource = null
            },
            onDismiss = {
                discoveryResult = null
                discoverySource = null
            }
        )
    }

    pendingDeleteProfileId?.let { id ->
        val p = settings.profiles.firstOrNull { it.id == id }
        val canDelete = settings.profiles.size > 1
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_model"),
            message = if (!canDelete) net.xinkong.furagent.shared.i18n.Localization.t("ui.keep_at_least_one_model")
            else "确定删除「${p?.name ?: ""}」？",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), danger = true,
            onConfirm = {
                if (canDelete) {
                    val newProfiles = settings.profiles.filter { it.id != id }
                    val newCurrent = if (settings.currentProfileId == id) newProfiles.first().id
                    else settings.currentProfileId
                    onSettingsChange(
                        settings.copy(profiles = newProfiles, currentProfileId = newCurrent)
                    )
                }
                pendingDeleteProfileId = null
            },
            onDismiss = { pendingDeleteProfileId = null }
        )
    }

    if (showWorkflowEditor) {
        WorkflowEditorDialog(
            initial = editingWorkflow,
            onDismiss = { showWorkflowEditor = false; editingWorkflow = null },
            onSave = { wf ->
                WorkflowStore.save(wf); wfRefreshKey++
                showWorkflowEditor = false; editingWorkflow = null
            }
        )
    }

    // 短提示无需全屏弹窗：用可点击 Toast，点一下才消失。
    infoMsg?.let { msg ->
        LaunchedEffect(msg) {
            ToastBus.info(msg)
            infoMsg = null
        }
    }
}

// 分组组件（唯一一层折叠）

// 内部卡片从"手写 Column + background + border"
// 改为统一用 GlassCard 承载，圆角/底色/边框/阴影自动和全站一致。

@Composable
private fun SettingGroup(
    title: String,
    groupKey: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    /** true 时在标题右侧点一个小红点（如「关于我们」检测到新版本） */
    badge: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.SM))
                .clickable(onClick = onToggle)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary(),
                modifier = Modifier.weight(1f)
            )
            if (badge) {
                Box(
                    Modifier
                        .padding(end = 8.dp)
                        .size(7.dp)
                        .background(AccentColor(), CircleShape)
                )
            }
            val rotation by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = furSpec(Motion.NORMAL_MS),
                label = "groupArrow"
            )
            Icon(
                Icons.Default.ExpandMore,
                contentDescription = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("ui.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                tint = TextSecondary(),
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer { rotationZ = rotation }
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                    expandVertically(
                        animationSpec = furSpec(Motion.EXPAND_MS),
                        expandFrom = Alignment.Top
                    ),
            exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                    shrinkVertically(
                        animationSpec = furSpec(Motion.NORMAL_MS),
                        shrinkTowards = Alignment.Top
                    )
        ) {
            GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
                content()
            }
        }
    }
}

@Composable
private fun SubSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(12.dp).background(AccentColor()))
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 12.sp, color = TextSecondary(), fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}


// 环境检测 → 已拆到 EnvDetectSection.kt

// API Key 来源

@Composable
private fun ApiKeySourceSection(
    settings: DesktopSettings,
    onSettingsChange: (DesktopSettings) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.api_key_source"),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = TextPrimary()
        )
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.environment_variables_avoid_writing_the_key_into_config_file"),
            fontSize = 11.sp, color = TextSecondary()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ApiKeySourceOption(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.use_model_config"), "profile", settings.apiKeySource,
                Modifier.weight(1f)
            ) { onSettingsChange(settings.copy(apiKeySource = it)) }
            ApiKeySourceOption(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.use_environment_variable"), "env", settings.apiKeySource,
                Modifier.weight(1f)
            ) { onSettingsChange(settings.copy(apiKeySource = it)) }
        }

        if (settings.apiKeySource == "env") {
            Spacer(Modifier.height(4.dp))
            EnvStatusBlock()
        }
    }
}

@Composable
private fun ApiKeySourceOption(
    label: String,
    value: String,
    current: String,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit
) {
    val selected = current == value
    val bg by animateColorAsState(
        if (selected) AccentColor() else CardStrongColor(),
        furSpec(Motion.QUICK_MS), label = "apiKeySourceBg"
    )
    Box(
        modifier
            .clip(RoundedCornerShape(Radius.SM))
            .background(bg)
            .clickable { onChange(value) }
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = 12.sp,
            color = if (selected) OnAccent() else TextPrimary(),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun EnvStatusBlock() {
    var refreshKey by remember { mutableIntStateOf(0) }

    val envKey = remember(refreshKey) {
        try { System.getenv(ApiKeyResolver.ENV_NAME) } catch (_: Throwable) { null }
    }
    val configKeyState = remember { mutableStateOf<String?>(null) }
    LaunchedEffect(refreshKey) {
        configKeyState.value = withContext(Dispatchers.IO) {
            try {
                val f = ApiKeyResolver.configFile()
                if (f.exists()) {
                    f.readText(Charsets.UTF_8).lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                } else null
            } catch (_: Exception) { null }
        }
    }
    val configKey = configKeyState.value

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!envKey.isNullOrBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(ResultColor()))
                Spacer(Modifier.width(8.dp))
                Text(
                    "已从环境变量 ${ApiKeyResolver.ENV_NAME} 加载",
                    fontSize = 12.sp, color = ResultColor()
                )
            }
        } else if (!configKey.isNullOrBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(ResultColor()))
                Spacer(Modifier.width(8.dp))
                Text(
                    "已从配置文件加载",
                    fontSize = 12.sp, color = ResultColor()
                )
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(ErrorColor()))
                Spacer(Modifier.width(8.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_environment_variable_or_config_file_detected"),
                    fontSize = 12.sp, color = ErrorColor()
                )
            }
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.SM))
                    .background(BgColor())
                    .padding(12.dp)
            ) {
                Text(
                    ApiKeyResolver.guideText(),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextSecondary(),
                    lineHeight = 16.sp
                )
            }
        }

        TextButton(
            onClick = { refreshKey++ },
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
        ) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.re_check"), fontSize = 11.sp, color = AccentColor())
        }
    }
}

// 存储路径行

@Composable
private fun StoragePathRow(label: String, path: String) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.width(140.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = TextPrimary()
            )
        }
        Text(
            path,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = TextSecondary(),
            modifier = Modifier.weight(1f)
        )
        HoverTip(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_folder")) {
            IconActionButton(
                icon = Icons.AutoMirrored.Filled.OpenInNew,
                onClick = { net.xinkong.furagent.desktop.openPathInSystem(path) },
                contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_folder"),
                tint = TextSecondary(),
                size = 28.dp
            )
        }
    }
}


// 模型卡片 → 已拆到 ModelProfileCard.kt

@Composable
internal fun PresetChip(
    preset: ModelPreset,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val reduceMotion = net.xinkong.furagent.shared.ui.LocalReducedMotion.current
    val bg by animateColorAsState(
        targetValue = if (selected) AccentSoft() else CardStrongColor(),
        animationSpec = net.xinkong.furagent.shared.ui.Motion.timed(
            net.xinkong.furagent.shared.ui.Motion.QUICK_MS, reduceMotion
        ),
        label = "presetChipBg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) AccentColor() else BorderColor(),
        animationSpec = net.xinkong.furagent.shared.ui.Motion.timed(
            net.xinkong.furagent.shared.ui.Motion.QUICK_MS, reduceMotion
        ),
        label = "presetChipBorder"
    )
    Column(
        modifier.clip(RoundedCornerShape(Radius.SM)).background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(Radius.SM))
            .clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            preset.name, fontSize = 11.sp,
            color = if (selected) AccentColor() else TextPrimary(),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1
        )
        Text(preset.hint, fontSize = 9.sp, color = TextMuted(), maxLines = 1)
    }
}

// Theme / Prompt 选项

@Composable
private fun RowScope.ThemeOption(
    label: String, value: String, current: String, onChange: (String) -> Unit
) {
    val selected = current == value
    val bg by animateColorAsState(
        if (selected) AccentColor() else CardStrongColor(),
        furSpec(Motion.QUICK_MS), label = "themeOptBg"
    )
    Box(
        Modifier.weight(1f).clip(RoundedCornerShape(Radius.SM))
            .background(bg)
            .clickable { onChange(value) }.padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label, fontSize = 12.sp,
            color = if (selected) OnAccent() else TextPrimary(),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun RowScope.PromptModeOption(
    label: String, value: String, current: String, onChange: (String) -> Unit
) {
    val selected = current == value
    val bg by animateColorAsState(
        if (selected) AccentColor() else CardStrongColor(),
        furSpec(Motion.QUICK_MS), label = "promptModeBg"
    )
    Box(
        Modifier.weight(1f).clip(RoundedCornerShape(Radius.SM))
            .background(bg)
            .clickable { onChange(value) }.padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label, fontSize = 12.sp,
            color = if (selected) OnAccent() else TextPrimary(),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

// 临时文件清理

@Composable
private fun TempCleanupSection(
    settings: DesktopSettings,
    onSettingsChange: (DesktopSettings) -> Unit,
    onInfo: (String) -> Unit
) {
    var usageKey by remember { mutableIntStateOf(0) }
    var cleaning by remember { mutableStateOf(false) }

    // generatedUsage 会遍历全部会话正文 + 整个 temp 目录，放 remember（UI 线程）会卡开页。
    var usage by remember { mutableStateOf(0 to 0L) }
    LaunchedEffect(usageKey) {
        usage = withContext(Dispatchers.IO) { TempCleaner.generatedUsage() }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.temporary_file_cleanup"),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = TextPrimary()
        )
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.only_cleans_temp_files_generated_by_the_program_run_py_conca") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.files_you_put_in_temp_yourself_are_not_deleted"),
            fontSize = 11.sp, color = TextSecondary(), lineHeight = 16.sp
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "当前占用：${usage.first} 个文件 · ${TempCleaner.formatSize(usage.second)}",
                fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                color = TextMuted(), modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = { usageKey++ },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.refresh"), fontSize = 11.sp, color = AccentColor())
            }
        }

        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_clean_interval"), fontSize = 12.sp, color = TextSecondary())
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TempCleanupOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.1_day"), 1, settings.tempCleanupDays, Modifier.weight(1f)) {
                onSettingsChange(settings.copy(tempCleanupDays = it))
            }
            TempCleanupOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.3_days"), 3, settings.tempCleanupDays, Modifier.weight(1f)) {
                onSettingsChange(settings.copy(tempCleanupDays = it))
            }
            TempCleanupOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.7_days_2"), 7, settings.tempCleanupDays, Modifier.weight(1f)) {
                onSettingsChange(settings.copy(tempCleanupDays = it))
            }
            TempCleanupOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.14_days"), 14, settings.tempCleanupDays, Modifier.weight(1f)) {
                onSettingsChange(settings.copy(tempCleanupDays = it))
            }
            TempCleanupOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.forever"), 0, settings.tempCleanupDays, Modifier.weight(1f)) {
                onSettingsChange(settings.copy(tempCleanupDays = it))
            }
        }
        Text(
            if (settings.tempCleanupDays <= 0) net.xinkong.furagent.shared.i18n.Localization.t("ui.never_clean_temporary_files_are_kept_indefinitely")
            else "启动时自动删除超过 ${settings.tempCleanupDays} 天未修改的临时文件。",
            fontSize = 11.sp, color = TextMuted()
        )

        SecondaryButton(
            text = if (cleaning) net.xinkong.furagent.shared.i18n.Localization.t("ui.cleaning") else net.xinkong.furagent.shared.i18n.Localization.t("ui.clean_now"),
            enabled = !cleaning,
            modifier = Modifier.fillMaxWidth()
        ) {
            cleaning = true
            val days = settings.tempCleanupDays
            if (days <= 0) {
                onInfo(net.xinkong.furagent.shared.i18n.Localization.t("ui.currently_set_to_never_clean_choose_a_cleanup_interval_first"))
                // 永久模式下「立即清理」按 0 天处理 = 删除全部程序生成的临时文件
                val r = TempCleaner.cleanup(1)
                onInfo(r.summary())
            } else {
                val r = TempCleaner.cleanup(days)
                onInfo(r.summary())
            }
            usageKey++
            cleaning = false
        }
    }
}

@Composable
private fun RowScope.TempCleanupOption(
    label: String,
    value: Int,
    current: Int,
    modifier: Modifier = Modifier,
    onChange: (Int) -> Unit
) {
    val selected = current == value
    val bg by animateColorAsState(
        if (selected) AccentColor() else CardStrongColor(),
        furSpec(Motion.QUICK_MS), label = "tempCleanupBg"
    )
    Box(
        modifier.clip(RoundedCornerShape(Radius.SM))
            .background(bg)
            .clickable { onChange(value) }
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label, fontSize = 12.sp,
            color = if (selected) OnAccent() else TextPrimary(),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

// 修改历史 + 一键回档（已移到聊天页 ChatPage 底栏）
