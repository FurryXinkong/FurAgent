package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.furAnimateItem
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import net.xinkong.furagent.shared.ui.contextMenuAnchor
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.core.mcp.McpClient
import net.xinkong.furagent.desktop.core.mcp.McpManager
import net.xinkong.furagent.desktop.data.McpConfigStore
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ui.FurEmptyState
import net.xinkong.furagent.shared.util.McpServerConfig

/**
 * MCP 服务器管理区，作为功能页的 MCP tab 内容复用。
 */
@Composable
internal fun McpServerManagement(
    disabledTools: Set<String>,
    onDisabledToolsChange: (Set<String>) -> Unit
) {
    var configs by remember { mutableStateOf(McpConfigStore.list()) }
    var editingServer by remember { mutableStateOf<McpServerConfig?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var expandedId by remember { mutableStateOf<String?>(null) }

    val clientList by McpManager.clientList.collectAsState()

    fun refreshConfigs() {
        configs = McpConfigStore.list()
    }

    // 排序规范：连接可用（Ready）> 连接中 > 已启用但未连 > 禁用；同级按名称 A-Z。
    val sortedConfigs = remember(configs, clientList) {
        fun priority(cfg: net.xinkong.furagent.shared.util.McpServerConfig): Int {
            if (!cfg.enabled) return 0
            return when (clientList.firstOrNull { it.id == cfg.id }?.state?.value) {
                is McpClient.State.Ready -> 3
                is McpClient.State.Connecting -> 2
                else -> 1
            }
        }
        configs.sortedWith(
            compareByDescending<net.xinkong.furagent.shared.util.McpServerConfig> { priority(it) }
                .thenBy { it.name.lowercase() }
        )
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        if (configs.isEmpty()) {
            EmptyMcpState(onAdd = { showAddDialog = true })
        } else {
            ScrollableLazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    horizontal = Spacing.PAGE_H,
                    vertical = Spacing.PAGE_V,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.reload_all"), onClick = { McpManager.reload() })
                        Spacer(Modifier.width(8.dp))
                        PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_server"), icon = Icons.Default.Add) { showAddDialog = true }
                    }
                }
                items(sortedConfigs, key = { it.id }) { cfg ->
                    Box(
                        furAnimateItem()
                    ) {
                        val client = clientList.firstOrNull { it.id == cfg.id }
                        McpServerCard(
                            config = cfg,
                            client = client,
                            disabledTools = disabledTools,
                            onToggleTool = { toolName, enabled ->
                                val fullName = McpManager.prefixedToolName(cfg.id, toolName)
                                val newSet = if (enabled) {
                                    disabledTools - fullName
                                } else {
                                    disabledTools + fullName
                                }
                                onDisabledToolsChange(newSet)
                            },
                            expanded = expandedId == cfg.id,
                            onToggleExpand = {
                                expandedId = if (expandedId == cfg.id) null else cfg.id
                            },
                            onToggleEnabled = { enabled ->
                                McpConfigStore.update(cfg.copy(enabled = enabled))
                                if (enabled) McpManager.startServer(cfg.copy(enabled = true))
                                else McpManager.stopServer(cfg.id)
                                refreshConfigs()
                            },
                            onEdit = { editingServer = cfg },
                            onDelete = { pendingDeleteId = cfg.id },
                            onReconnect = {
                                // 禁用态的重连无意义：只停不启，避免 UI 显示「已禁用」却实际在线。
                                McpManager.stopServer(cfg.id)
                                if (cfg.enabled) McpManager.startServer(cfg)
                                refreshConfigs()
                            }
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        McpEditDialog(
            initial = null,
            onDismiss = { showAddDialog = false },
            onSave = { newCfg ->
                McpConfigStore.add(newCfg)
                if (newCfg.enabled) McpManager.startServer(newCfg)
                refreshConfigs()
                showAddDialog = false
            }
        )
    }

    editingServer?.let { server ->
        McpEditDialog(
            initial = server,
            onDismiss = { editingServer = null },
            onSave = { updated ->
                McpConfigStore.update(updated)
                McpManager.stopServer(updated.id)
                if (updated.enabled) McpManager.startServer(updated)
                refreshConfigs()
                editingServer = null
            }
        )
    }

    pendingDeleteId?.let { id ->
        val cfg = configs.firstOrNull { it.id == id }
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_mcp_server"),
            message = "确定删除「${cfg?.name ?: id}」？",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), danger = true,
            onConfirm = {
                McpManager.stopServer(id)
                McpConfigStore.delete(id)
                refreshConfigs()
                pendingDeleteId = null
            },
            onDismiss = { pendingDeleteId = null }
        )
    }
}

// 空状态

@Composable
internal fun EmptyMcpState(onAdd: () -> Unit) {
    FurEmptyState(
        icon = Icons.Default.Extension,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_mcp_server_configured"),
        subtitle = "MCP 允许把外部工具（文件系统、数据库、浏览器等）接入 FurAgent。\n" +
                net.xinkong.furagent.shared.i18n.Localization.t("ui.supports_three_transports_stdio_local_subprocess_http_stream"),
        subtitleLineHeight = 20.sp,
        action = {
            PrimaryButton(
                text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_first_server"),
                icon = Icons.Default.Add
            ) { onAdd() }
        }
    )
}

// 服务器卡片

@Composable
internal fun McpServerCard(
    config: McpServerConfig,
    client: McpClient?,
    disabledTools: Set<String>,
    onToggleTool: (String, Boolean) -> Unit,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReconnect: () -> Unit
) {
    val state by (client?.state
        ?: remember { kotlinx.coroutines.flow.MutableStateFlow<McpClient.State>(McpClient.State.Disconnected) }).collectAsState()
    val tools by (client?.tools
        ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val menu = rememberContextMenuState()

    // 算出禁用的工具数
    val disabledCount = remember(tools, disabledTools, config.id) {
        tools.count { McpManager.prefixedToolName(config.id, it.name) in disabledTools }
    }

    val (stateText, stateColor) = when {
        !config.enabled -> net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled_2") to TextMuted()
        state is McpClient.State.Ready -> net.xinkong.furagent.shared.i18n.Localization.t("ui.online_n_tools", tools.size) to ResultColor()
        state is McpClient.State.Connecting -> net.xinkong.furagent.shared.i18n.Localization.t("ui.connecting") to WarningColor()
        state is McpClient.State.Error -> "错误：${(state as McpClient.State.Error).msg}" to ErrorColor()
        client == null -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_started") to TextMuted()
        else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_connected") to TextMuted()
    }

    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
        Column(
            Modifier
                .fillMaxWidth()
                .then(menu.rightClick(config.id))
                .animateContentSize(
                    animationSpec = furSpec(Motion.SLOW_MS)
                )
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(36.dp).clip(CircleShape).background(AccentSoft()),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Extension,
                        contentDescription = null,
                        tint = AccentColor(),
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            config.name,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = TextPrimary()
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(Radius.XS))
                                .background(CardStrongColor())
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                config.transport,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextSecondary()
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        config.summary(),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextSecondary(),
                        maxLines = 1
                    )
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stateText, fontSize = 11.sp, color = stateColor, maxLines = 1)
                        // 禁用数红字
                        if (disabledCount > 0 && state is McpClient.State.Ready) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.n_disabled", disabledCount),
                                fontSize = 11.sp,
                                color = ErrorColor(),
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
                Switch(
                    checked = config.enabled,
                    onCheckedChange = onToggleEnabled,
                    colors = glassSwitchColors()
                )
                // 三点菜单：禁用态下刷新/展开无功能，不显示。
                Box(menu.anchor()) {
                    CompactContextMenu(
                        expanded = menu.expanded,
                        onDismiss = { menu.dismiss() },
                        offset = menu.position.offset
                    ) {
                        if (config.enabled) {
                            Item(
                                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.reconnect"),
                                icon = Icons.Default.Refresh,
                                onClick = { menu.dismiss(); onReconnect() }
                            )
                        }
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.details"),
                            icon = Icons.Default.Edit,
                            onClick = { menu.dismiss(); onEdit() }
                        )
                        if (config.enabled && tools.isNotEmpty()) {
                            Item(
                                label = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                                icon = Icons.Default.ExpandMore,
                                onClick = { menu.dismiss(); onToggleExpand() }
                            )
                        }
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                            icon = Icons.Default.Delete,
                            danger = true,
                            onClick = { menu.dismiss(); onDelete() }
                        )
                    }
                    IconActionButton(
                        Icons.Default.MoreVert,
                        onClick = { menu.openAtAnchor() },
                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.more_options")
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded && tools.isNotEmpty(),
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
                Column {
                    Spacer(Modifier.height(12.dp))
                    GlassDivider(color = BorderSubtle())
                    Spacer(Modifier.height(10.dp))

                    // 单工具启用/禁用
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.tools_ai_cannot_call_them_when_disabled"),
                        fontSize = 11.sp,
                        color = TextMuted(),
                        modifier = Modifier.padding(bottom = 4.dp)
                    )

                    tools.forEach { t ->
                        val fullName = McpManager.prefixedToolName(config.id, t.name)
                        val enabled = fullName !in disabledTools

                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Build,
                                contentDescription = null,
                                tint = if (enabled) AccentColor()
                                else TextMuted().copy(alpha = 0.6f),
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    t.name,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (enabled) TextPrimary()
                                    else TextSecondary().copy(alpha = 0.75f)
                                )
                                if (t.description.isNotBlank()) {
                                    Text(
                                        t.description,
                                        fontSize = 11.sp,
                                        color = TextMuted(),
                                        maxLines = 2
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = enabled,
                                onCheckedChange = { onToggleTool(t.name, it) },
                                colors = glassSwitchColors()
                            )
                        }
                    }
                }
            }
        }
    }
}

// 编辑对话框（不变）

@Composable
internal fun McpEditDialog(
    initial: McpServerConfig?,
    onDismiss: () -> Unit,
    onSave: (McpServerConfig) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var transport by remember {
        mutableStateOf(
            initial?.transport?.takeIf { it in listOf("stdio", "http", "sse") } ?: "stdio"
        )
    }
    var command by remember { mutableStateOf(initial?.command ?: "") }
    var argsText by remember { mutableStateOf(initial?.args?.joinToString(" ") ?: "") }
    var envText by remember {
        mutableStateOf(initial?.env?.entries?.joinToString("\n") { "${it.key}=${it.value}" } ?: "")
    }
    var url by remember { mutableStateOf(initial?.url ?: "") }
    var headersText by remember {
        mutableStateOf(initial?.headers?.entries?.joinToString("\n") { "${it.key}: ${it.value}" } ?: "")
    }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    GlassDialog(
        title = if (initial == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.add_mcp_server") else net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_mcp_server"),
        onDismiss = onDismiss,
        fullScreen = true,
        width = 640.dp,
        content = {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GlassTextField(
                    name,
                    { name = it; errorMsg = null },
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.name"),
                    placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_filesystem")
                )

                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.transfer_type"), fontSize = 12.sp, color = TextSecondary())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TransportTab("stdio", transport) { transport = it }
                    TransportTab("http", transport) { transport = it }
                    TransportTab("sse", transport) { transport = it }
                }

                when (transport) {
                    "stdio" -> {
                        GlassTextField(
                            command,
                            { command = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.command"),
                            placeholder = "npx / python / node"
                        )
                        GlassTextField(
                            argsText,
                            { argsText = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.arguments_space_separated_quotes_supported"),
                            placeholder = "-y @modelcontextprotocol/server-filesystem /tmp",
                            singleLine = false, minLines = 2, maxLines = 3, monospace = true
                        )
                        GlassTextField(
                            envText,
                            { envText = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.environment_variables_one_key_value_per_line"),
                            placeholder = "API_KEY=xxx",
                            singleLine = false, minLines = 2, maxLines = 4, monospace = true
                        )
                        HintText("示例：\nnpx -y @modelcontextprotocol/server-filesystem /tmp\nuvx mcp-server-sqlite --db-path test.db")
                    }
                    else -> {
                        GlassTextField(
                            url,
                            { url = it },
                            label = "URL",
                            placeholder = "http://localhost:3000/mcp"
                        )
                        GlassTextField(
                            headersText,
                            { headersText = it },
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.headers_one_key_value_per_line"),
                            placeholder = "Authorization: Bearer xxx",
                            singleLine = false, minLines = 2, maxLines = 4, monospace = true
                        )
                        HintText(
                            if (transport == "sse")
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.sse_legacy_http_sse_get_first_to_open_an_sse_long_connection")
                            else
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.http_streamable_http_post_requests_supports_json_and_sse_res_2")
                        )
                    }
                }

                GlassSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.enable"), null, enabled) { enabled = it }

                errorMsg?.let { Text(it, color = ErrorColor(), fontSize = 12.sp) }
            }
        },
        actions = {
            TextButton(onClick = { EditorPageBus.close() }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), color = TextSecondary()) }
            TextButton(onClick = {
                if (name.isBlank()) { errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.name_cannot_be_empty"); return@TextButton }
                if (transport == "stdio" && command.isBlank()) { errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_command"); return@TextButton }
                if (transport != "stdio" && url.isBlank()) { errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_url"); return@TextButton }

                val argsList = parseArgsLine(argsText)
                val envMap = envText.lines()
                    .map { it.trim() }
                    .filter { it.contains("=") && !it.startsWith("#") }
                    .associate { line ->
                        val idx = line.indexOf('=')
                        line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                    }
                val headersMap = headersText.lines()
                    .map { it.trim() }
                    .filter { it.contains(":") && !it.startsWith("#") }
                    .associate { line ->
                        val idx = line.indexOf(':')
                        line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                    }

                val cfg = (initial ?: McpServerConfig(name = name)).copy(
                    name = name.trim(),
                    transport = transport,
                    command = command.trim(),
                    args = argsList,
                    env = envMap,
                    url = url.trim(),
                    headers = headersMap,
                    enabled = enabled
                )
                onSave(cfg)
                EditorPageBus.close()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save"), color = AccentColor(), fontWeight = FontWeight.SemiBold) }
        }
    )
}

private fun parseArgsLine(cmd: String): List<String> =
    net.xinkong.furagent.shared.util.CommandLine.parse(cmd)

@Composable
private fun RowScope.TransportTab(
    value: String, current: String, onSelect: (String) -> Unit
) {
    val selected = current == value
    val bg by animateColorAsState(
        if (selected) AccentColor() else CardColor(),
        furSpec(Motion.QUICK_MS), label = "transportTabBg"
    )
    val fg by animateColorAsState(
        if (selected) OnAccent() else TextPrimary(),
        furSpec(Motion.QUICK_MS), label = "transportTabFg"
    )
    Box(
        Modifier.weight(1f).clip(RoundedCornerShape(Radius.SM))
            .background(bg)
            .border(
                1.dp,
                if (selected) Color.Transparent else BorderColor(),
                RoundedCornerShape(Radius.SM)
            )
            .clickable { onSelect(value) }
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            value,
            fontSize = 12.sp,
            color = fg,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}