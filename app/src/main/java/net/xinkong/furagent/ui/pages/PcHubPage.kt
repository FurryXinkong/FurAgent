package net.xinkong.furagent.ui.pages

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.data.*
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.*
import net.xinkong.furagent.system.LocalNetworkPermission
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.ui.theme.AppRadius
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * 电脑互联 —— 整屏页面。
 *
 * UI 统一约定
 *   - 卡片统一 PocoCard
 *   - 页背景 glassPageBg() + 顶部 GlassSheen
 *   - 空状态图标 56dp
 *   - 主色 / 危险色走 MaterialTheme.colorScheme
 */
@Composable
fun PcHubPage(
    settings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var currentTab by remember { mutableIntStateOf(0) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var showConfigDialog by remember { mutableStateOf(false) }

    val status by PcBridgeClient.status.collectAsState()
    val deviceName by PcBridgeClient.pcDeviceName.collectAsState()
    val pcMac by PcBridgeClient.pcMac.collectAsState()

    ApplyBackgroundBlur(true)

    Scaffold(
        topBar = {
            // 复用收口 标题骨架/返回键/actions 走公共 PocoPageTopBar，
            // 状态圆点副标题走 subtitleContent 插槽
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.pc_connection"),
                subtitle = "",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { showConfigDialog = true }) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_connection"),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                subtitleContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val dotColor = when (status) {
                            PcBridgeClient.Status.CONNECTED -> SuccessColor()
                            PcBridgeClient.Status.CONNECTING -> WarningColor()
                            PcBridgeClient.Status.DISCONNECTED -> MaterialTheme.colorScheme.error
                        }
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            buildString {
                                append(
                                    when (status) {
                                        PcBridgeClient.Status.CONNECTED ->
                                            "已连接：${deviceName.ifBlank { "电脑" }}"
                                        PcBridgeClient.Status.CONNECTING -> net.xinkong.furagent.shared.i18n.Localization.t("ui.connecting")
                                        PcBridgeClient.Status.DISCONNECTED -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_connected")
                                    }
                                )
                                if (pcMac.isNotBlank()) append(" · $pcMac")
                            },
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            )
        },
        containerColor = glassPageBg(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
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
            Column(Modifier.fillMaxSize()) {
                // ============ Tab 行 ============
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    HubTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.file_transfer"), 0, currentTab) { currentTab = 0 }
                    HubTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.browse_files"), 1, currentTab) { currentTab = 1 }
                    HubTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.known_devices"), 2, currentTab) { currentTab = 2 }
                    HubTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.direct_transfer"), 3, currentTab) { currentTab = 3 }
                }

                // ============ 内容区 ============
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (currentTab) {
                        0 -> PcFileTransferTab(
                            modifier = Modifier.fillMaxSize(),
                            connected = status == PcBridgeClient.Status.CONNECTED,
                            onConfigure = { showConfigDialog = true },
                            onInfo = { notifyToast(context, it) }
                        )
                        1 -> PcBrowserTab(
                            modifier = Modifier.fillMaxSize(),
                            onInfo = { notifyToast(context, it) }
                        )
                        2 -> PcDevicesTab(
                            modifier = Modifier.fillMaxSize(),
                            refreshKey = refreshKey,
                            onRefresh = { refreshKey++ },
                            onInfo = { notifyToast(context, it) }
                        )
                        3 -> DirectTransferTab(
                            modifier = Modifier.fillMaxSize(),
                            onInfo = { notifyToast(context, it) }
                        )
                    }
                }
            }
        }
    }

    if (showConfigDialog) {
        PcConnectionDialog(
            initial = settings,
            onDismiss = { showConfigDialog = false },
            onSave = { newSettings ->
                onSettingsChanged(newSettings)
                showConfigDialog = false
                if (newSettings.pcBridgeEnabled && newSettings.pcBridgeHost.isNotBlank()) {
                    try {
                        if (!LocalNetworkPermission.isGranted(context)) {
                            LocalNetworkPermission.ensureFromContext(context)
                            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.grant_local_network_permission_then_tap_connect_again"))
                            return@PcConnectionDialog
                        }
                        PcBridgeClient.connect(
                            context,
                            newSettings.pcBridgeHost,
                            newSettings.pcBridgePort,
                            newSettings
                        )
                        notifyToast(context, "正在连接 ${newSettings.pcBridgeHost}:${newSettings.pcBridgePort}")
                    } catch (e: Exception) {
                        notifyToast(context, "连接失败：${e.message}")
                    }
                } else {
                    try {
                        PcBridgeClient.disconnect()
                    } catch (_: Exception) { }
                }
            }
        )
    }
}

// 连接配置对话框

@Composable
private fun PcConnectionDialog(
    initial: AppSettings,
    onDismiss: () -> Unit,
    onSave: (AppSettings) -> Unit
) {
    var enabled by remember { mutableStateOf(initial.pcBridgeEnabled) }
    var host by remember { mutableStateOf(initial.pcBridgeHost) }
    var portText by remember { mutableStateOf(initial.pcBridgePort.toString()) }
    var receiveDir by remember { mutableStateOf(initial.pcReceiveDir) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AppRadius.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_pc_connection")) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.once_furagent_desktop_is_open_it_shows_its_ip_and_port_defau"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth().clickable { enabled = !enabled },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = enabled, onCheckedChange = { enabled = it })
                    Spacer(Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.enable_pc_interconnect"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.when_off_it_will_not_connect_automatically"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it; errorMsg = null },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.pc_ip_or_hostname")) },
                    placeholder = { Text("192.168.1.100") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AppRadius.SM),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                    )
                )

                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.port")) },
                    placeholder = { Text("8425") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AppRadius.SM),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                    )
                )

                OutlinedTextField(
                    value = receiveDir,
                    onValueChange = { receiveDir = it },
                    label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.receive_directory")) },
                    placeholder = { Text("/sdcard/FurAgent/downloads") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AppRadius.SM),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                    )
                )

                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.receive_directory_files_pushed_from_the_pc_are_forced_into_t"),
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
                val port = portText.toIntOrNull()
                when {
                    enabled && host.isBlank() -> errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.ip_is_required_when_enabling")
                    enabled && (port == null || port !in 1..65535) ->
                        errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.port_must_be_between_1_and_65535")
                    else -> {
                        val newSettings = initial.copy(
                            pcBridgeEnabled = enabled,
                            pcBridgeHost = host.trim(),
                            pcBridgePort = port ?: 8425,
                            pcReceiveDir = receiveDir.trim().ifBlank { "/sdcard/FurAgent/downloads" }
                        )
                        onSave(newSettings)
                    }
                }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.save"), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            Row {
                if (initial.pcBridgeEnabled && initial.pcBridgeHost.isNotBlank()) {
                    TextButton(onClick = {
                        PcBridgeClient.disconnect()
                        onSave(initial.copy(pcBridgeEnabled = false))
                    }) {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.disconnect"), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        }
    )
}

// Tab 按钮

@Composable
private fun RowScope.HubTab(
    label: String,
    index: Int,
    current: Int,
    onClick: () -> Unit
) {
    val selected = index == current
    val bg by animateColorAsState(
        targetValue = if (selected)
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        else Color.Transparent,
        animationSpec = tween(140),
        label = "hubTabBg"
    )
    val fg by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(140),
        label = "hubTabFg"
    )
    Box(
        Modifier
            .widthIn(min = 84.dp)
            .clip(RoundedCornerShape(AppRadius.SM))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = 13.sp,
            color = fg,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}


// Tab 1：文件传输 → 已拆到 PcFileTransferTab.kt

// Tab 2：浏览文件

@Composable
private fun PcBrowserTab(
    modifier: Modifier = Modifier,
    onInfo: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by PcBridgeClient.status.collectAsState()
    val connected = status == PcBridgeClient.Status.CONNECTED

    var currentPath by remember { mutableStateOf("~") }
    var entries by remember { mutableStateOf<List<PcEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var downloadingPath by remember { mutableStateOf<String?>(null) }
    // HTTP 流式下载的进度状态（0~1），total 未知时为 0（不确定进度）
    var downloadProgress by remember { mutableFloatStateOf(0f) }
    var downloadSizeText by remember { mutableStateOf("") }

    fun load(path: String) {
        if (!connected) return
        loading = true
        error = null
        scope.launch {
            val args = JSONObject().apply { put("path", path) }
            val result = PcBridgeClient.callRemoteTool("list_files", args, 20)
            loading = false
            if (result.startsWith("失败")) {
                error = result.removePrefix("失败：").take(200)
                entries = emptyList()
            } else {
                entries = parsePcEntries(result)
                if (entries.isEmpty()) error = net.xinkong.furagent.shared.i18n.Localization.t("ui.empty_directory_or_no_matches")
            }
        }
    }

    fun downloadFile(remotePath: String) {
        val fileName = remotePath.substringAfterLast('/').substringAfterLast('\\')
        if (fileName.isBlank()) {
            onInfo(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_filename_at_the_end_of_the_path"))
            return
        }
        downloadingPath = remotePath
        downloadProgress = 0f
        downloadSizeText = ""
        // 改走 HTTP 流式下载（PcBridgeClient.downloadFileToLocal）。
        // 原实现 read_file(mode="base64") 会经过电脑端 CommonTools.maybeSpill 的 16KB 阈值，
        // MB 级文件返回的只是摘要文本（前 30 行 base64 + 中文头），
        // 手机端 Base64.decode 后只解出几 KB 碎片 → 写入失败或损坏。
        // 改走 HTTP /download 端点后无大小限制，也支持进度回调。
        scope.launch {
            val prefs = context.getSharedPreferences("FurAgentPrefs", Context.MODE_PRIVATE)
            val settings = SettingsStore.load(prefs)
            val target = FileNaming.resolveReceiveFile(settings.pcReceiveDir, fileName)
            val (ok, msg) = PcBridgeClient.downloadFileToLocal(
                remotePath = remotePath,
                localFile = target,
                onProgress = { downloaded, total ->
                    downloadProgress = if (total > 0) downloaded.toFloat() / total else 0f
                    downloadSizeText = if (total > 0) {
                        "${formatFileSize(downloaded)} / ${formatFileSize(total)}"
                    } else {
                        formatFileSize(downloaded)
                    }
                }
            )
            downloadingPath = null
            downloadProgress = 0f
            downloadSizeText = ""
            onInfo(msg)
        }
    }

    LaunchedEffect(currentPath, connected) {
        if (connected) load(currentPath)
    }

    Column(modifier) {
        OutlinedTextField(
            value = currentPath,
            onValueChange = { currentPath = it },
            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.path")) },
            singleLine = true,
            leadingIcon = {
                Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            trailingIcon = {
                TextButton(onClick = {
                    val parent = currentPath.substringBeforeLast('/').substringBeforeLast('\\')
                    if (parent.isNotBlank() && parent != currentPath) currentPath = parent
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.parent")) }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(AppRadius.SM),
            textStyle = androidx.compose.ui.text.TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
            )
        )

        Spacer(Modifier.height(8.dp))

        // 下载进度条（下载进行中时显示在文件列表上方）
        if (downloadingPath != null) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                shape = RoundedCornerShape(AppRadius.SM),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "正在下载：${downloadingPath!!.substringAfterLast('/').substringAfterLast('\\')}",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (downloadSizeText.isNotBlank()) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                downloadSizeText,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (downloadProgress > 0f) {
                        LinearProgressIndicator(
                            progress = { downloadProgress },
                            modifier = Modifier.fillMaxWidth().height(4.dp)
                        )
                    } else {
                        // 服务端没给 Content-Length 时走不确定进度
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(4.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            when {
                !connected -> EmptyPcBrowserState(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.pc_not_connected"),
                    subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_in_the_file_transfer_tab_first")
                )
                loading -> {
                    Column(
                        Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(10.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.loading"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                error != null -> {
                    Column(
                        Modifier.fillMaxSize().padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            Icons.Default.Warning, null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(56.dp)
                        )
                        Spacer(Modifier.height(16.dp))
                        Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = { load(currentPath) }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.retry")) }
                    }
                }
                else -> {
                    LazyColumn(
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp)
                    ) {
                        items(entries, key = { it.path }) { entry ->
                            val downloading = downloadingPath == entry.path
                            Surface(
                                color = Color.Transparent,
                                shape = RoundedCornerShape(AppRadius.SM_PLUS),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (entry.isDirectory) {
                                            currentPath = entry.path
                                        } else {
                                            downloadFile(entry.path)
                                        }
                                    }
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        if (entry.isDirectory) Icons.Default.Folder
                                        else Icons.AutoMirrored.Filled.InsertDriveFile,
                                        null,
                                        tint = if (entry.isDirectory) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Text(
                                        entry.name,
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (entry.sizeText.isNotBlank()) {
                                        Text(
                                            entry.sizeText,
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    if (downloading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    } else if (!entry.isDirectory) {
                                        Icon(
                                            Icons.Default.Download,
                                            null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            modifier = Modifier.size(16.dp)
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

// 空状态（本地私有）

@Composable
private fun EmptyPcBrowserState(title: String, subtitle: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Default.Computer,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(56.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

// 文件条目数据类（文件私有）

private data class PcEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeText: String
)

private fun parsePcEntries(raw: String): List<PcEntry> {
    val out = mutableListOf<PcEntry>()
    var dir = ""
    raw.lines().forEach { line ->
        val t = line.trim()
        when {
            t.startsWith("目录：") -> dir = t.removePrefix("目录：").trim()
            t.startsWith("[目录]") -> {
                val name = t.removePrefix("[目录]").trim()
                if (name.isNotBlank()) out.add(PcEntry(name, joinPcPath(dir, name), true, ""))
            }
            t.startsWith("[文件]") -> {
                val rest = t.removePrefix("[文件]").trim()
                val m = Regex("""^(.+?)\s*\(([^)]+)\)$""").find(rest)
                val name = m?.groupValues?.get(1)?.trim() ?: rest
                val size = m?.groupValues?.get(2)?.trim() ?: ""
                if (name.isNotBlank()) out.add(PcEntry(name, joinPcPath(dir, name), false, size))
            }
        }
    }
    return out
}

private fun joinPcPath(dir: String, name: String): String {
    if (dir.isBlank()) return name
    val sep = if (dir.contains('\\')) "\\" else "/"
    return if (dir.endsWith("/") || dir.endsWith("\\")) "$dir$name" else "$dir$sep$name"
}

// Tab 3：已知设备 + WOL

@Composable
private fun PcDevicesTab(
    modifier: Modifier = Modifier,
    refreshKey: Int,
    onRefresh: () -> Unit,
    onInfo: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val status by PcBridgeClient.status.collectAsState()
    val currentMac by PcBridgeClient.pcMac.collectAsState()
    val connected = status == PcBridgeClient.Status.CONNECTED

    val devices = remember(refreshKey) { KnownPcStore.list(context) }

    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<KnownPc?>(null) }
    var wakingMac by remember { mutableStateOf<String?>(null) }
    var wakeCountdown by remember { mutableIntStateOf(0) }

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "${devices.size} 台已知电脑",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { showAddDialog = true }) {
                Icon(Icons.Default.Add, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_manually"))
            }
        }

        if (devices.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    Icons.Default.DevicesOther, null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(56.dp)
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_known_pcs"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "连接一次电脑后会自动记录 MAC\n之后就可以 WOL 远程开机",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(devices, key = { it.mac }) { pc ->
                    val online = connected && KnownPcStore.normalizeMac(currentMac) == pc.mac
                    val waking = wakingMac == pc.mac
                    PcDeviceCard(
                        pc = pc,
                        online = online,
                        waking = waking,
                        countdown = if (waking) wakeCountdown else 0,
                        onWake = {
                            if (waking) return@PcDeviceCard
                            wakingMac = pc.mac
                            wakeCountdown = 60
                            scope.launch {
                                val ok = PcBridgeClient.wakeAndReconnect(
                                    context = context,
                                    mac = pc.mac,
                                    timeoutSec = 60
                                )
                                wakingMac = null
                                wakeCountdown = 0
                                if (ok) {
                                    onInfo("已唤醒 ${pc.deviceName.ifBlank { pc.displayMac }}")
                                    onRefresh()
                                } else {
                                    onInfo(net.xinkong.furagent.shared.i18n.Localization.t("ui.wol_sent_but_no_connection_within_60_seconds_check_the_pc_s"))
                                }
                            }
                        },
                        onDelete = { pendingDelete = pc }
                    )
                }
                item { NotificationSyncCard(context) }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }

        LaunchedEffect(wakingMac) {
            if (wakingMac == null) return@LaunchedEffect
            wakeCountdown = 60
            while (wakeCountdown > 0 && wakingMac != null) {
                kotlinx.coroutines.delay(1000.milliseconds)
                wakeCountdown--
            }
        }
    }

    if (showAddDialog) {
        var macInput by remember { mutableStateOf("") }
        var nameInput by remember { mutableStateOf("") }
        var hostInput by remember { mutableStateOf("") }
        var errorMsg by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_pc_manually")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = macInput,
                        onValueChange = { macInput = it; errorMsg = null },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.mac_address")) },
                        placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AppRadius.SM),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.name_optional")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AppRadius.SM),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                    OutlinedTextField(
                        value = hostInput,
                        onValueChange = { hostInput = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.ip_address_optional")) },
                        placeholder = { Text("192.168.1.100") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AppRadius.SM),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                    errorMsg?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val normalized = KnownPcStore.normalizeMac(macInput)
                    if (normalized.length != 12) {
                        errorMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_mac_format_12_hex_digits")
                        return@TextButton
                    }
                    KnownPcStore.upsert(
                        context,
                        KnownPc(
                            mac = normalized,
                            displayMac = KnownPcStore.formatMac(macInput),
                            deviceName = nameInput.trim(),
                            host = hostInput.trim(),
                            port = 8425,
                            lastSeenAt = 0L
                        )
                    )
                    showAddDialog = false
                    onRefresh()
                    onInfo("已添加：${KnownPcStore.formatMac(macInput)}")
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add"), color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    pendingDelete?.let { pc ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_device")) },
            text = {
                Text(
                    "确定从已知列表删除「${pc.deviceName.ifBlank { pc.displayMac }}」？\n" +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.this_only_affects_local_records")
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    KnownPcStore.remove(context, pc.mac)
                    pendingDelete = null
                    onRefresh()
                }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }
}

@Composable
private fun NotificationSyncCard(context: Context) {
    val enabled by NotificationSyncSettings.phoneToPc.collectAsState()
    val connected by PcBridgeClient.status.collectAsState()
    val isConnected = connected == PcBridgeClient.Status.CONNECTED

    PocoCard {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.send_phone_notification"),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    when {
                        !isConnected -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_connected_to_a_pc_connect_first_to_sync_after_enabling")
                        enabled -> net.xinkong.furagent.shared.i18n.Localization.t("ui.enabled_messages_received_on_the_phone_sync_to_the_pc")
                        else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.when_enabled_a_notification_pops_up_on_the_pc_when_the_phone")
                    },
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = enabled,
                onCheckedChange = { NotificationSyncSettings.setPhoneToPc(context, it) },
                colors = pocoSwitchColors()
            )
        }
    }
}

@Composable
private fun PcDeviceCard(
    pc: KnownPc,
    online: Boolean,
    waking: Boolean,
    countdown: Int,
    onWake: () -> Unit,
    onDelete: () -> Unit
) {
    PocoCard {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(38.dp).clip(CircleShape)
                    .background(
                        if (online) Color(0x1834C759)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.Computer, null,
                    tint = if (online) SuccessColor()
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        pc.deviceName.ifBlank { pc.displayMac },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (online) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier.clip(RoundedCornerShape(AppRadius.MICRO))
                                .background(SuccessColor().copy(alpha = 0x20 / 255f))
                                .padding(horizontal = 5.dp, vertical = 1.dp)
                        ) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.online"),
                                fontSize = 9.sp,
                                color = SuccessColor(),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    pc.displayMac,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!online && pc.host.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${pc.host}:${pc.port}",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))

            if (waking) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(2.dp))
                    Text("$countdown", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                }
            } else if (!online) {
                FilledTonalButton(
                    onClick = onWake,
                    shape = RoundedCornerShape(AppRadius.SM_PLUS),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Default.PowerSettingsNew, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake"), fontSize = 12.sp)
                }
            }

            IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Default.Delete, net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

// Tab 4：直连传输

@Composable
private fun DirectTransferTab(
    modifier: Modifier = Modifier,
    onInfo: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("FurAgentPrefs", Context.MODE_PRIVATE) }

    var devices by remember { mutableStateOf(DirectDeviceStore.list(context)) }
    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var pendingUploadDevice by remember { mutableStateOf<DirectDevice?>(null) }
    var pendingDownloadDevice by remember { mutableStateOf<DirectDevice?>(null) }
    var pingStatus by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    // 刷新 token 确认弹窗
    var showRefreshTokenConfirm by remember { mutableStateOf(false) }

    val localIp = remember { getLocalIpForDirect() }
    val localPort = net.xinkong.furagent.bridge.AndroidHttpFileServer.getPort()
    val localToken = net.xinkong.furagent.bridge.AndroidHttpFileServer.getToken()
    val localShortCode = net.xinkong.furagent.bridge.AndroidHttpFileServer.getShortCode()
    val localConnStr = if (localIp != null && localPort > 0 && localToken.isNotBlank()) {
        DirectDeviceStore.buildConnectionString(localIp, localPort, localToken)
    } else ""

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val device = pendingUploadDevice
        pendingUploadDevice = null
        if (device == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val name = queryFileName(context, uri) ?: "picked_${System.currentTimeMillis()}"
                val size = queryFileSize(context, uri)
                // 不再先整份复制到暂存目录：直接从 content:// 流式上传，
                // 几 GB 文件不会因存储不足而失败，也省掉一倍耗时。
                val (ok, msg) = DirectTransfer.uploadStream(
                    device = device,
                    name = name,
                    contentLength = size,
                    openStream = { context.contentResolver.openInputStream(uri) }
                )
                onInfo(msg)
                if (ok) {
                    DirectDeviceStore.touch(context, device.id)
                    devices = DirectDeviceStore.list(context)
                }
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                onInfo("上传失败：${e.message}")
            }
        }
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 本机信息卡：连接串 + 短码
        item {
            PocoCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.this_device_s_connection_info"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.give_the_other_side_the_short_code_copying_adds_this_device") +
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.the_other_side_can_enter_either_one_to_pair"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (localIp == null || localPort <= 0 || localToken.isBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.error
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.the_local_http_service_is_not_ready_so_connection_info_canno"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    } else {
                        Spacer(Modifier.height(4.dp))

                        // 短码区（醒目）
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.short_code"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    localShortCode,
                                    fontSize = 22.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    letterSpacing = 3.sp
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "复制后为 ${localIp}:${localShortCode}，对方粘贴即可",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    try {
                                        val copyText = DirectDeviceCodec.buildShortCodeString(
                                            localIp, localShortCode
                                        )
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                                as android.content.ClipboardManager
                                        cm.setPrimaryClip(
                                            android.content.ClipData.newPlainText("shortcode", copyText)
                                        )
                                        onInfo("已复制：$copyText")
                                    } catch (e: Exception) {
                                        onInfo("复制失败：${e.message}")
                                    }
                                },
                                shape = RoundedCornerShape(AppRadius.SM)
                            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_short_code")) }
                        }

                        Spacer(Modifier.height(4.dp))
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                        Spacer(Modifier.height(4.dp))

                        // 完整连接串区
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.full_connection_string"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(AppRadius.SM_PLUS),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                localConnStr,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    try {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                                as android.content.ClipboardManager
                                        cm.setPrimaryClip(
                                            android.content.ClipData.newPlainText("conn", localConnStr)
                                        )
                                        onInfo(net.xinkong.furagent.shared.i18n.Localization.t("common.copied"))
                                    } catch (e: Exception) {
                                        onInfo("复制失败：${e.message}")
                                    }
                                },
                                shape = RoundedCornerShape(AppRadius.SM)
                            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_connection_string")) }

                            OutlinedButton(
                                onClick = { showRefreshTokenConfirm = true },
                                shape = RoundedCornerShape(AppRadius.SM),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                                )
                            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_token")) }
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "已知直连设备（${devices.size}）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { showAddDialog = true }) {
                    Icon(Icons.Default.Add, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("common.add"))
                }
            }
        }

        if (devices.isEmpty()) {
            item {
                PocoCard {
                    Column(
                        modifier = Modifier.padding(24.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.no_direct_devices"),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.open_furagent_on_the_other_device_and_copy_its_short_code_e") +
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.or_copy_its_connection_string_then_tap_add_here"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        } else {
            items(devices, key = { it.id }) { device ->
                DirectDeviceCard(
                    device = device,
                    pingOk = pingStatus[device.id],
                    onPing = {
                        scope.launch {
                            val ok = DirectTransfer.ping(device)
                            pingStatus = pingStatus + (device.id to ok)
                            if (ok) {
                                DirectDeviceStore.touch(context, device.id)
                                onInfo("${device.name} 在线")
                            } else {
                                onInfo("${device.name} 无法连通")
                            }
                        }
                    },
                    onUpload = {
                        pendingUploadDevice = device
                        picker.launch("*/*")
                    },
                    onDownload = { pendingDownloadDevice = device },
                    onDelete = { pendingDeleteId = device.id }
                )
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }

    // 添加设备对话框（支持短码）
    if (showAddDialog) {
        var input by remember { mutableStateOf("") }
        var nameInput by remember { mutableStateOf("") }
        var errMsg by remember { mutableStateOf<String?>(null) }
        var pairing by remember { mutableStateOf(false) }
        val scopeAdd = rememberCoroutineScope()

        AlertDialog(
            onDismissRequest = { if (!pairing) showAddDialog = false },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_direct_device")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "支持两种输入：\n" +
                                "· 短码：IP:短码（例如 192.168.1.100:A3F7C1），会自动向对方换取凭证\n" +
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.full_connection_string_ip_port_token_ready_to_use"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it; errMsg = null },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.short_code_or_connection_string")) },
                        placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.192_168_1_100_a3f7c1_or_192_168_1_100_8426_abc123def")) },
                        singleLine = false,
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AppRadius.SM),
                        isError = errMsg != null,
                        supportingText = errMsg?.let { { Text(it) } },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.display_name_optional_2")) },
                        placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.living_room_phone")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AppRadius.SM),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                    if (pairing) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.exchanging_credentials_with_peer"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !pairing,
                    onClick = {
                        val raw = input.trim()
                        if (raw.isBlank()) {
                            errMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_short_code_or_connection_string")
                            return@TextButton
                        }

                        if (DirectDeviceCodec.isBareShortCode(raw)) {
                            errMsg = "短码需配合对方 IP，请填 IP:短码（如 192.168.1.100:${raw.uppercase()}）"
                            return@TextButton
                        }

                        if (DirectDeviceCodec.isShortCode(raw)) {
                            val triple = DirectDeviceCodec.extractHostPortCode(raw)
                            if (triple == null) {
                                errMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_short_code_format_should_be_ip_code_or_ip_port_code")
                                return@TextButton
                            }
                            val (host, port, code) = triple
                            pairing = true
                            errMsg = null
                            scopeAdd.launch {
                                val (ok, result) = DirectTransfer.pair(host, port, code)
                                pairing = false
                                if (!ok) {
                                    errMsg = result
                                    return@launch
                                }
                                val device = DirectDevice(
                                    id = UUID.randomUUID().toString(),
                                    name = nameInput.trim().ifBlank { host },
                                    host = host,
                                    port = port,
                                    token = result
                                )
                                DirectDeviceStore.add(context, device)
                                devices = DirectDeviceStore.list(context)
                                showAddDialog = false
                                onInfo("已添加：${device.name}（通过短码配对）")
                            }
                        } else {
                            val device = DirectDeviceStore.parseConnectionString(raw, nameInput)
                            if (device == null) {
                                errMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_connection_string_format")
                                return@TextButton
                            }
                            DirectDeviceStore.add(context, device)
                            devices = DirectDeviceStore.list(context)
                            showAddDialog = false
                            onInfo("已添加：${device.name}")
                        }
                    }
                ) {
                    Text(
                        if (pairing) net.xinkong.furagent.shared.i18n.Localization.t("ui.pairing") else net.xinkong.furagent.shared.i18n.Localization.t("ui.add"),
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAddDialog = false },
                    enabled = !pairing
                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    // 下载对话框（不变）
    pendingDownloadDevice?.let { device ->
        var remoteName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pendingDownloadDevice = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.download_from_p_p1", device.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_filename_in_the_peer_receive_directory_or_an_absolut"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = remoteName,
                        onValueChange = { remoteName = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.remote_filename")) },
                        placeholder = { Text("report.pdf") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AppRadius.SM),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val name = remoteName.trim()
                    if (name.isBlank()) return@TextButton
                    pendingDownloadDevice = null
                    scope.launch {
                        try {
                            val settings = SettingsStore.load(prefs)
                            val target = FileNaming.resolveReceiveFile(
                                settings.pcReceiveDir,
                                FileNaming.extractFileName(name)
                            )
                            val (ok, msg) = DirectTransfer.download(device, name, target)
                            onInfo(msg)
                            if (ok) {
                                DirectDeviceStore.touch(context, device.id)
                                devices = DirectDeviceStore.list(context)
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) {
                                ensureActive()
                            }
                            onInfo("下载失败：${e.message}")
                        }
                    }
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.download"), color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDownloadDevice = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    // 删除确认（不变）
    pendingDeleteId?.let { id ->
        val device = devices.firstOrNull { it.id == id }
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_direct_device")) },
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.remove_p_from_this_device_only_affects_local_records_p1", device?.name ?: id)) },
            confirmButton = {
                TextButton(onClick = {
                    DirectDeviceStore.remove(context, id)
                    devices = DirectDeviceStore.list(context)
                    pendingDeleteId = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    // 刷新 token 确认
    if (showRefreshTokenConfirm) {
        AlertDialog(
            onDismissRequest = { showRefreshTokenConfirm = false },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_token_2")) },
            text = {
                Text(
                    "刷新后：\n" +
                            "· 本机短码会变化\n" +
                            "· 已配对的设备全部失效，需要重新配对\n" +
                            "· 正在传输的文件会中断\n\n" +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.continue")
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showRefreshTokenConfirm = false
                    val newShort = net.xinkong.furagent.bridge.AndroidHttpFileServer.refreshToken()
                    onInfo("token 已刷新，新短码：$newShort")
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showRefreshTokenConfirm = false }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }
}



@Composable
private fun DirectDeviceCard(
    device: DirectDevice,
    pingOk: Boolean?,
    onPing: () -> Unit,
    onUpload: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    PocoCard {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val statusColor = when (pingOk) {
                    true -> SuccessColor()
                    false -> MaterialTheme.colorScheme.error
                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Box(
                    Modifier.size(8.dp)
                        .clip(CircleShape)
                        .background(statusColor)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    device.name.ifBlank { device.host },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.Delete, net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Text(
                "${device.host}:${device.port}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onPing) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.detect")) }
                Button(
                    onClick = onUpload,
                    shape = RoundedCornerShape(AppRadius.SM_PLUS),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.Upload, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.upload"), fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = onDownload,
                    shape = RoundedCornerShape(AppRadius.SM_PLUS),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.Download, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.download"), fontSize = 12.sp)
                }
            }
        }
    }
}

// 底层辅助

private fun getLocalIpForDirect(): String? {
    return try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) { null }
}

internal suspend fun uploadFileViaHttp(
    file: File,
    onProgress: (Long, Long) -> Unit
): Pair<Boolean, String> {
    // 上传逻辑统一走 PcBridgeClient.uploadFileToPc。
    // onProgress 保留参数位（当前实现不回调进度，传 0/0 占位）。
    onProgress(0L, 0L)
    return PcBridgeClient.uploadFileToPc(file)
}

internal fun queryFileName(context: Context, uri: android.net.Uri): String? {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    } catch (_: Exception) { null }
}

/** 读取 SAF 文件的字节数；拿不到返回 -1（上传时自动退化为 chunked）。 */
internal fun queryFileSize(context: Context, uri: android.net.Uri): Long {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
            if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
        } ?: -1L
    } catch (_: Exception) { -1L }
}
