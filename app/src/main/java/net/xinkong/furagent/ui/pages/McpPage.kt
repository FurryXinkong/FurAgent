package net.xinkong.furagent.ui.pages

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.core.mcp.McpClient
import net.xinkong.furagent.core.mcp.McpManager
import net.xinkong.furagent.data.McpConfigStore
import net.xinkong.furagent.data.McpServerConfig
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.ui.theme.AppRadius

/**
 * MCP 服务器列表 —— 整屏页面。
 *
 * 每个 server 展开后，工具列表每项加 Switch。
 * 关闭单个工具会把工具全名（`mcp__<id8>__<toolName>`）加入 `disabledTools`，
 * AI 的 tools 数组会在 build 时被过滤掉该工具。
 *
 * 与「高级设置 → 工具」页写同一个 `disabledTools` 集合，两处状态同步。
 * 单工具禁用对未连接的 server 也有效（禁用状态在 disabledTools 里，
 * 只要 server id 不变，重启/重连后禁用依旧生效）。
 */
@Composable
fun McpPage(
    disabledTools: Set<String>,
    onDisabledToolsChange: (Set<String>) -> Unit,
    onBack: () -> Unit
) {
    ApplyBackgroundBlur(true)
    Scaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.mcp_server"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.manage_external_tool_integrations"),
                onBack = onBack
            )
        },
        containerColor = glassPageBg(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter),
                height = 100.dp,
                alpha = 0.06f
            )
            McpServerManagement(
                disabledTools = disabledTools,
                onDisabledToolsChange = onDisabledToolsChange,
                showReloadAdd = true
            )
        }
    }
}

/**
 * MCP 服务器管理区（无 Scaffold / 无标题栏），功能页合并后作为 MCP tab 内容复用。
 * 保留独立 McpPage 只是兼容旧路由，两处共用这一份实现。
 */
@Composable
internal fun McpServerManagement(
    disabledTools: Set<String>,
    onDisabledToolsChange: (Set<String>) -> Unit,
    showReloadAdd: Boolean = false
) {
    val context = LocalContext.current
    var refreshKey by remember { mutableIntStateOf(0) }
    var editingServer by remember { mutableStateOf<McpServerConfig?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var expandedId by remember { mutableStateOf<String?>(null) }

    val configs = remember(refreshKey) { McpConfigStore.list(context) }
    val clientList by McpManager.clientList.collectAsState()

    if (showAddDialog) {
        McpEditDialog(
            initial = null,
            onDismiss = { showAddDialog = false },
            onSave = { newCfg ->
                McpConfigStore.add(context, newCfg)
                if (newCfg.enabled) McpManager.startServer(newCfg)
                refreshKey++
                showAddDialog = false
            }
        )
    }

    editingServer?.let { server ->
        McpEditDialog(
            initial = server,
            onDismiss = { editingServer = null },
            onSave = { updated ->
                McpConfigStore.update(context, updated)
                McpManager.stopServer(updated.id)
                if (updated.enabled) McpManager.startServer(updated)
                refreshKey++
                editingServer = null
            }
        )
    }

    pendingDeleteId?.let { id ->
        val cfg = configs.firstOrNull { it.id == id }
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_mcp_server")) },
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_p_p1", cfg?.name ?: id)) },
            confirmButton = {
                TextButton(onClick = {
                    McpManager.stopServer(id)
                    McpConfigStore.delete(context, id)
                    refreshKey++
                    pendingDeleteId = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    if (configs.isEmpty()) {
        PocoEmptyState(
            icon = Icons.Default.Extension,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_mcp_server_configured"),
            subtitle = "MCP 允许把外部工具（文件系统、数据库等）接入 FurAgent。\nAndroid 端支持 http（Streamable HTTP）与 sse（旧版 HTTP+SSE）。",
            modifier = Modifier.fillMaxSize(),
            action = {
                Button(
                    onClick = { showAddDialog = true },
                    shape = RoundedCornerShape(AppRadius.MD_MINUS)
                ) {
                    Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_server"))
                }
            }
        )
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (showReloadAdd) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { McpManager.reload(); refreshKey++ }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.reload"), color = MaterialTheme.colorScheme.primary)
                        }
                        IconButton(onClick = { showAddDialog = true }) {
                            Icon(Icons.Default.Add, contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_server"),
                                tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            items(configs, key = { it.id }) { cfg ->
                Box(Modifier.animateItem()) {
                    val client = clientList.firstOrNull { it.id == cfg.id }
                    McpServerCard(
                        config = cfg,
                        client = client,
                        disabledTools = disabledTools,
                        onToggleTool = { toolName, enabled ->
                            val fullName = McpManager.prefixedToolName(cfg.id, toolName)
                            val newSet = if (enabled) disabledTools - fullName else disabledTools + fullName
                            onDisabledToolsChange(newSet)
                        },
                        expanded = expandedId == cfg.id,
                        onToggleExpand = { expandedId = if (expandedId == cfg.id) null else cfg.id },
                        onToggleEnabled = { enabled ->
                            McpConfigStore.update(context, cfg.copy(enabled = enabled))
                            if (enabled) McpManager.startServer(cfg.copy(enabled = true))
                            else McpManager.stopServer(cfg.id)
                            refreshKey++
                        },
                        onEdit = { editingServer = cfg },
                        onDelete = { pendingDeleteId = cfg.id },
                        onReconnect = {
                            McpManager.stopServer(cfg.id)
                            McpManager.startServer(cfg)
                            refreshKey++
                        }
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}


// 服务器卡片

@Composable
private fun McpServerCard(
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
    val state = client?.state?.collectAsState()?.value
    val tools = client?.tools?.collectAsState()?.value ?: emptyList()

    // 算出禁用的工具数
    val disabledCount = remember(tools, disabledTools, config.id) {
        tools.count { McpManager.prefixedToolName(config.id, it.name) in disabledTools }
    }

    val (stateText, stateColor) = when {
        !config.enabled -> net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled_2") to MaterialTheme.colorScheme.onSurfaceVariant
        state is McpClient.State.Ready -> net.xinkong.furagent.shared.i18n.Localization.t("ui.online_n_tools", tools.size) to SuccessColor()
        state is McpClient.State.Connecting -> net.xinkong.furagent.shared.i18n.Localization.t("ui.connecting") to WarningColor()
        state is McpClient.State.Error -> "错误：${state.msg}" to MaterialTheme.colorScheme.error
        client == null -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_started") to MaterialTheme.colorScheme.onSurfaceVariant
        else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_connected") to MaterialTheme.colorScheme.onSurfaceVariant
    }

    PocoCard {
        Column(
            modifier = Modifier
                .padding(14.dp)
                .animateContentSize()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(34.dp).clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Extension, null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            config.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.width(6.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(AppRadius.MICRO)
                        ) {
                            Text(
                                config.transport,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        config.summary(),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stateText,
                            fontSize = 11.sp,
                            color = stateColor,
                            maxLines = 1
                        )
                        // 禁用数红字
                        if (disabledCount > 0 && state is McpClient.State.Ready) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.n_disabled", disabledCount),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
                IconButton(onClick = onToggleExpand, modifier = Modifier.size(32.dp)) {
                    Icon(
                        if (expanded) Icons.Default.KeyboardArrowUp
                        else Icons.Default.KeyboardArrowDown,
                        null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (expanded) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Switch(
                        checked = config.enabled,
                        onCheckedChange = onToggleEnabled,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = MaterialTheme.colorScheme.primary
                        )
                    )
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(
                        onClick = onReconnect,
                        shape = RoundedCornerShape(AppRadius.SM_PLUS),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Refresh, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.reconnect"), fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onEdit,
                        shape = RoundedCornerShape(AppRadius.SM_PLUS),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Edit, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit"), fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onDelete,
                        shape = RoundedCornerShape(AppRadius.SM_PLUS),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Delete, null, modifier = Modifier.size(14.dp))
                    }
                }

                if (tools.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                    Spacer(Modifier.height(6.dp))

                    // 单工具启用/禁用开关
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.tools_ai_cannot_call_them_when_disabled"),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 2.dp, bottom = 4.dp)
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
                                Icons.Default.Extension, null,
                                tint = if (enabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                },
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    t.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (enabled) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                    },
                                    maxLines = 1
                                )
                                if (t.description.isNotBlank()) {
                                    Text(
                                        t.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = enabled,
                                onCheckedChange = { onToggleTool(t.name, it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant
                                )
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
private fun McpEditDialog(
    initial: McpServerConfig?,
    onDismiss: () -> Unit,
    onSave: (McpServerConfig) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var transport by remember {
        mutableStateOf(initial?.transport?.takeIf { it == "http" || it == "sse" } ?: "http")
    }
    var url by remember { mutableStateOf(initial?.url ?: "") }
    var headersText by remember {
        mutableStateOf(
            initial?.headers?.entries?.joinToString("\n") { "${it.key}: ${it.value}" } ?: ""
        )
    }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AppRadius.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(if (initial == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.add_mcp_server") else net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_mcp_server")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; errorMsg = null },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.name")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AppRadius.SM),
                    colors = pocoFieldColors()
                )

                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.transfer_type"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TransportTab("http", transport, Modifier.weight(1f)) { transport = it }
                    TransportTab("sse", transport, Modifier.weight(1f)) { transport = it }
                }

                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; errorMsg = null },
                    label = { Text("URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AppRadius.SM),
                    colors = pocoFieldColors()
                )
                OutlinedTextField(
                    value = headersText,
                    onValueChange = { headersText = it },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.headers_one_key_value_per_line")) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 88.dp),
                    minLines = 3,
                    shape = RoundedCornerShape(AppRadius.SM),
                    colors = pocoFieldColors()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.enable"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = MaterialTheme.colorScheme.primary
                        )
                    )
                }
                Text(
                    when (transport) {
                        "sse" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.sse_legacy_http_sse_get_first_to_open_a_long_connection_resp")
                        else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.http_streamable_http_post_requests_supports_json_and_sse_res")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                errorMsg?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isBlank()) { errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.name_cannot_be_empty"); return@TextButton }
                if (url.isBlank()) { errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.url_cannot_be_empty"); return@TextButton }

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
                    url = url.trim(),
                    headers = headersMap,
                    enabled = enabled
                )
                onSave(cfg)
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.save"), color = MaterialTheme.colorScheme.primary) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
        }
    )
}

@Composable
private fun TransportTab(
    value: String,
    current: String,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit
) {
    val selected = current == value
    Surface(
        onClick = { onSelect(value) },
        modifier = modifier,
        shape = RoundedCornerShape(AppRadius.SM_PLUS),
        color = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Box(
            Modifier.padding(vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                value,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = if (selected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}