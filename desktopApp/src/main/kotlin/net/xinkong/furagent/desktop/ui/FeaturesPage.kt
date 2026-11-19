package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.core.mcp.McpClient
import net.xinkong.furagent.desktop.core.mcp.McpManager
import net.xinkong.furagent.desktop.mcp.FurAgentMcpServer
import net.xinkong.furagent.desktop.bridge.HttpFileServer
import net.xinkong.furagent.desktop.data.McpConfigStore
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.desktop.ui.theme.Spacing
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.tools.ToolCategory

/**
 * 功能页 —— 统一管理 AI 可用工具与 MCP 服务器（两者已合并到本页，顶部 Tab 切换）。
 *
 * 「工具」tab：内置工具按 ToolCategory 分类折叠（每类一张卡、可整组开关），
 *              另设「自定义脚本」入口卡跳到 SkillPage。
 * 「MCP 服务器」tab：内嵌 McpServerManagement，按服务器管理连接与工具开关。
 * 开关写回 settings.disabledTools；逻辑层 buildToolsArray 据此过滤，本页只动展示。
 *
 * initialTab：旧的 MCP 独立路由也指向本页，传 1 直接落到 MCP tab（页面合并后向后兼容）。
 */
@Composable
fun FeaturesPage(
    disabledTools: Set<String>,
    onDisabledToolsChange: (Set<String>) -> Unit,
    initialTab: Int = 0
) {
    var selectedTab by remember { mutableIntStateOf(initialTab) } // 0=工具 1=MCP 2=脚本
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

    Column(Modifier.fillMaxSize()) {
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.features"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.unified_management_of_ai_tools_mcp_servers_and_custom_script")
        )
        // 顶部 Tab：工具 / MCP 服务器 / 自定义脚本（三页已合并；统一样式，只靠颜色区分选中）
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.PAGE_H),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FeatureTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools"), selectedTab == 0) { selectedTab = 0 }
            FeatureTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.mcp_server"), selectedTab == 1) { selectedTab = 1 }
            FeatureTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts"), selectedTab == 2) { selectedTab = 2 }
        }
        when (selectedTab) {
            1 -> McpServerManagement(disabledTools, onDisabledToolsChange)
            2 -> SkillPage(disabledTools, onDisabledToolsChange, embedded = true)
            else -> {
        LazyColumn(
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
                        Column(Modifier.fillMaxWidth().animateContentSize(tween(220, easing = FastOutSlowInEasing))) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { expandedCats[cat] = !expanded },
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


/** 统一的功能页 Tab：选中/未选中同一形状，只靠颜色区分（避免混合样式）。 */
@Composable
private fun FeatureTab(label: String, selected: Boolean, onClick: () -> Unit) {
    val borderCol = if (selected) AccentColor() else BorderSubtle()
    val txtCol = if (selected) AccentColor() else TextSecondary()
    Box(
        Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) AccentColor().copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent)
            .border(1.dp, borderCol, RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, fontSize = 12.sp, color = txtCol, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
    }
}

private val CATEGORY_ORDER = listOf(
    "file", "code", "system", "network", "screen", "media",
    "memory", "remote", "skill", "mcp", "other"
)

// Store keys, not resolved strings: top-level Localization.t() locks the startup language.
private val CATEGORY_LABELS = mapOf(
    "file" to "ui.file", "code" to "ui.code", "system" to "drawer.system",
    "network" to "ui.network", "screen" to "ui.screen", "media" to "ui.media",
    "memory" to "ui.memory_knowledge", "remote" to "ui.remote_bridge",
    "skill" to "ui.script_skills", "mcp" to "ui.mcp_tools", "other" to "ui.other"
)
