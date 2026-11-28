package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.bridge.HttpFileServer
import net.xinkong.furagent.desktop.mcp.FurAgentMcpServer
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.tools.ToolCategory
import net.xinkong.furagent.shared.ui.KnowledgeNavItem
import net.xinkong.furagent.shared.ui.KnowledgeNavGroupTitle
import net.xinkong.furagent.shared.ui.Spacing

/**
 * 功能页 —— 统一管理 AI 可用工具与 MCP 服务器（两者已合并到本页，顶部 Tab 切换）。
 *
 * 「工具」tab：内置工具按 ToolCategory 分类折叠（每类一张卡、可整组开关），
 *              另设「自定义脚本」入口卡跳到 SkillPage。
 * 「MCP 服务器」tab：内嵌 McpServerManagement，按服务器管理连接与工具开关。
 * 开关写回 settings.disabledTools；逻辑层 buildToolsArray 据此过滤，本页只动展示。
 *
 */
@Composable
fun FeaturesPage(
    disabledTools: Set<String>,
    onDisabledToolsChange: (Set<String>) -> Unit,
    /** 当前会话 id：主动唤醒面板里「把当前会话设为主对话」要用。 */
    currentSessionId: String = "",
    /** 可选的模型配置 (id to 名称)：主动唤醒面板里可以给醒来用便宜模型。 */
    profiles: List<Pair<String, String>> = emptyList()
) {
    var selectedTab by remember { mutableIntStateOf(0) } // 0=工具 1=MCP 2=脚本 3=环境 4=主动唤醒 5=定时任务 6=启动项
    // 内置工具：排除 MCP 动态工具与 pytool_<name> 动态脚本，它们各自的页面管。
    val builtin by remember {
        mutableStateOf(
            DesktopTools.getToolList()
                .filter { !it.name.startsWith("mcp__") && !it.name.startsWith("pytool_") }
                .groupBy { ToolCategory.categorize(it.name) }
                .toSortedMap(compareBy { CATEGORY_ORDER.indexOf(it).let { i -> if (i < 0) 999 else i } })
        )
    }
    // 每个分类的展开状态，默认全折叠，保持页面紧凑。
    val expandedCats = remember { mutableStateMapOf<String, Boolean>() }
    // FurAgent 官方 MCP Server 开关（仅本机 127.0.0.1，token 鉴权）
    var mcpServerOn by remember { mutableStateOf(FurAgentMcpServer.loadEnabled()) }
    var tokenVersion by remember { mutableIntStateOf(0) }

    Row(Modifier.fillMaxSize()) {
        // 左侧分组导航：与知识库/设置/日志/状态页同一套设计语言。
        Column(
            Modifier.width(180.dp).fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .padding(horizontal = 8.dp, vertical = 12.dp)
        ) {
            KnowledgeNavGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.features"))
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.tools"),
                icon = Icons.Default.Build, selected = selectedTab == 0, onClick = { selectedTab = 0 })
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts"),
                icon = Icons.Default.Description, selected = selectedTab == 2, onClick = { selectedTab = 2 })
            Spacer(Modifier.height(12.dp))
            net.xinkong.furagent.shared.ui.FurDivider()
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.mcp_server"),
                icon = Icons.Default.Extension, selected = selectedTab == 1, onClick = { selectedTab = 1 })
            KnowledgeNavItem(
                label = "环境", icon = Icons.Default.Dashboard,
                selected = selectedTab == 3, onClick = { selectedTab = 3 })
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.panel"),
                icon = Icons.Default.Notifications, selected = selectedTab == 4, onClick = { selectedTab = 4 })
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.scheduled_tasks"),
                icon = Icons.Default.Schedule, selected = selectedTab == 5, onClick = { selectedTab = 5 })
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.startup_items"),
                icon = Icons.Default.PlayArrow, selected = selectedTab == 6, onClick = { selectedTab = 6 })
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.features"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.unified_management_of_ai_tools_mcp_servers_and_custom_script")
        )
        val reduceMotion = net.xinkong.furagent.shared.ui.LocalReducedMotion.current
        val tabFadeMs = net.xinkong.furagent.shared.ui.Motion.duration(
            net.xinkong.furagent.shared.ui.Motion.NORMAL_MS, reduceMotion
        )
        androidx.compose.animation.AnimatedContent(
            targetState = selectedTab,
            transitionSpec = {
                fadeIn(androidx.compose.animation.core.tween(tabFadeMs)) togetherWith
                    fadeOut(androidx.compose.animation.core.tween(tabFadeMs))
            },
            label = "featuresSection"
        ) { activeTab ->
        when (activeTab) {
            1 -> McpServerManagement(disabledTools, onDisabledToolsChange)
            2 -> SkillPage(disabledTools, onDisabledToolsChange, embedded = true)
            3 -> EnvironmentTabContent()
            4 -> WakeSectionContent(currentSessionId, profiles)
            5 -> SchedulesPage(embedded = true)
            6 -> StartupItemsPage(embedded = true)
            else -> {
        ScrollableLazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                horizontal = Spacing.PAGE_H,
                vertical = Spacing.PAGE_V
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // ===== FurAgent 官方 API（MCP Server）=====
            item(key = "furagent_mcp_server") {
                GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.furagent_official_api_mcp_server"), fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium, color = TextPrimary())
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    if (mcpServerOn && FurAgentMcpServer.isRunning())
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.running_localhost", FurAgentMcpServer.getPort())
                                    else net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled_when_enabled_external_ai_can_call_messaging_setting"),
                                    fontSize = 11.sp, color = TextSecondary(),
                                    maxLines = 2, overflow = TextOverflow.Ellipsis
                                )
                            }
                            Switch(
                                checked = mcpServerOn,
                                onCheckedChange = { on ->
                                    mcpServerOn = FurAgentMcpServer.setEnabled(on)
                                },
                                colors = glassSwitchColors(),
                                modifier = Modifier.height(24.dp)
                            )
                        }
                        if (mcpServerOn && FurAgentMcpServer.isRunning()) {
                            Spacer(Modifier.height(12.dp))
                            // tokenVersion 仅为触发重组刷新 token 显示
                            tokenVersion
                            val token = HttpFileServer.getToken()
                            val lanAddr = FurAgentMcpServer.endpoint()
                            val localAddr = FurAgentMcpServer.endpointLocal()
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.local_p_p1", localAddr), fontSize = 11.sp, color = TextSecondary())
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.lan_p_p1", lanAddr), fontSize = 11.sp, color = TextSecondary())
                            Spacer(Modifier.height(4.dp))
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.token_full"), fontSize = 11.sp, color = TextSecondary())
                            Text(
                                token, fontSize = 11.sp, color = TextPrimary(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { SafeClipboard.setText(token) }) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_token"), fontSize = 11.sp)
                                }
                                TextButton(onClick = { SafeClipboard.setText(lanAddr) }) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_lan_address"), fontSize = 11.sp)
                                }
                                TextButton(onClick = {
                                    HttpFileServer.refreshToken()
                                    tokenVersion++
                                }) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_token_3"), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_in_your_mcp_client_use_the_address_above_as_url_an") +
                                    "已开放局域网（主网卡 ${FurAgentMcpServer.lanIp()}），同网段设备可连；" +
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.the_token_is_the_sole_credential_if_leaked_tap_refresh_token"),
                                fontSize = 10.sp, color = TextMuted()
                            )
                        }
                    }
                }
            }

            // ===== 内置工具按分类折叠 =====
            builtin.forEach { (cat, tools) ->
                item(key = "cat_$cat") {
                    val expanded = expandedCats[cat] == true
                    val enabledCount = tools.count { it.name !in disabledTools }
                    val labelKey = CATEGORY_LABELS[cat] ?: cat
                    val label = net.xinkong.furagent.shared.i18n.Localization.t(labelKey)
                    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
                        Column(Modifier.fillMaxWidth().animateContentSize(furSpec(Motion.NORMAL_MS))) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ItemRadius))
                                    .clickable(
                                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                        indication = null
                                    ) { expandedCats[cat] = !expanded }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = TextPrimary())
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.n_tools_n_enabled", tools.size, enabledCount),
                                        fontSize = 11.sp, color = TextSecondary()
                                    )
                                }
                                // 整组开关：全开则点一下全关，否则点一下全开
                                Switch(
                                    checked = enabledCount == tools.size,
                                    onCheckedChange = { on ->
                                        val newSet = if (on) disabledTools - tools.map { it.name }.toSet()
                                        else disabledTools + tools.map { it.name }.toSet()
                                        onDisabledToolsChange(newSet)
                                    },
                                    colors = glassSwitchColors(),
                                    modifier = Modifier.height(24.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null, tint = TextMuted(),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            if (expanded) {
                                Spacer(Modifier.height(8.dp))
                                GlassDivider(color = BorderSubtle())
                                tools.forEach { t ->
                                    val enabled = t.name !in disabledTools
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val newSet = if (enabled) disabledTools + t.name else disabledTools - t.name
                                                onDisabledToolsChange(newSet)
                                            }
                                            .padding(vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                t.displayName, fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = if (enabled) TextPrimary() else TextMuted(),
                                                maxLines = 1, overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                t.name, fontSize = 10.sp, color = TextMuted(),
                                                maxLines = 1, overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Switch(
                                            checked = enabled,
                                            onCheckedChange = {
                                                val newSet = if (enabled) disabledTools + t.name else disabledTools - t.name
                                                onDisabledToolsChange(newSet)
                                            },
                                            colors = glassSwitchColors(),
                                            modifier = Modifier.height(22.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
        }
    }
    }
    }
}


/** 统一的功能页 Tab：选中/未选中同一形状，只靠颜色区分（避免混合样式）。 */

private val CATEGORY_ORDER = listOf(
    "file", "code", "system", "network", "screen", "media",
    "memory", "remote", "skill", "mcp", "other"
)

// Store keys, not resolved strings: top-level Localization.t() locks the startup language.
private val CATEGORY_LABELS = mapOf(
    "file" to "ui.file", "code" to "ui.code", "system" to "drawer.system",
    "network" to "ui.network", "screen" to "ui.screen", "media" to "ui.media",
    "memory" to "ui.memory_knowledge", "remote" to "ui.remote_bridge",
    "skill" to "ui.custom_scripts", "mcp" to "ui.mcp_tools", "other" to "ui.other"
)
