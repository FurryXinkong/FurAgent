package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.desktop.bridge.BridgeServer
import net.xinkong.furagent.desktop.bridge.HttpFileServer
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.desktop.data.DirectDeviceStore
import net.xinkong.furagent.desktop.system.NativeFilePicker
import net.xinkong.furagent.desktop.tools.PhoneTools
import net.xinkong.furagent.desktop.ui.theme.Radius
import net.xinkong.furagent.desktop.ui.theme.Spacing
import net.xinkong.furagent.shared.EndpointId
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.*
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.*

// 直连设备 section

@Composable
internal fun DirectDevicesSection(onInfo: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf(DirectDeviceStore.list()) }
    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var pingStatus by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    // 刷新 token 确认弹窗
    var showRefreshTokenConfirm by remember { mutableStateOf(false) }

    val localIp = remember {
        try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
        } catch (_: Exception) { null }
    }
    val localPort = HttpFileServer.getPort()
    val localToken = HttpFileServer.getToken()
    val localShortCode = HttpFileServer.getShortCode()
    val localConnStr = if (localIp != null && localPort > 0 && localToken.isNotBlank()) {
        DirectDeviceStore.buildConnectionString(localIp, localPort, localToken)
    } else ""

    Column(Modifier.fillMaxWidth()) {
        Text(
            "直连设备（${devices.size}）",
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = TextSecondary()
        )
        Spacer(Modifier.height(8.dp))

        // 本机信息卡：连接串 + 短码
        GlassCard(padding = PaddingValues(14.dp)) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.this_device_s_connection_info"),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary()
            )
            Spacer(Modifier.height(6.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.give_the_other_side_the_short_code_copying_adds_this_device") +
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.the_other_side_can_enter_either_one_in_add_direct_device_to"),
                fontSize = 11.sp,
                color = TextSecondary()
            )
            Spacer(Modifier.height(12.dp))

            if (localIp == null || localPort <= 0 || localToken.isBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = ErrorColor()
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.the_local_http_service_is_not_ready_so_connection_info_canno"),
                        fontSize = 11.sp,
                        color = ErrorColor()
                    )
                }
            } else {
                // 短码区（醒目）
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.short_code"), fontSize = 11.sp, color = TextMuted())
                        Spacer(Modifier.height(2.dp))
                        Text(
                            localShortCode,
                            fontSize = 22.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = AccentColor(),
                            letterSpacing = 3.sp
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "复制后为 ${localIp}:${localShortCode}，对方粘贴即可",
                            fontSize = 10.sp,
                            color = TextMuted()
                        )
                    }
                    SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_short_code")) {
                        val copyText = DirectDeviceCodec.buildShortCodeString(localIp, localShortCode)
                        val ok = SafeClipboard.setText(copyText)
                        onInfo(if (ok) "已复制：$copyText" else net.xinkong.furagent.shared.i18n.Localization.t("common.copy_failed"))
                    }
                }

                Spacer(Modifier.height(12.dp))
                GlassDivider(color = BorderSubtle())
                Spacer(Modifier.height(12.dp))

                // 完整连接串区
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.full_connection_string"), fontSize = 11.sp, color = TextMuted())
                Spacer(Modifier.height(4.dp))
                Surface(
                    color = CardStrongColor(),
                    shape = RoundedCornerShape(Radius.SM),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        localConnStr,
                        modifier = Modifier.padding(10.dp),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextPrimary()
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_connection_string")) {
                        val ok = SafeClipboard.setText(localConnStr)
                        onInfo(if (ok) net.xinkong.furagent.shared.i18n.Localization.t("common.copied") else net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_failed_system_clipboard_busy"))
                    }
                    DangerButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_token")) {
                        showRefreshTokenConfirm = true
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.known_devices"),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = TextSecondary(),
                modifier = Modifier.weight(1f)
            )
            SecondaryButton(net.xinkong.furagent.shared.i18n.Localization.t("common.add")) { showAddDialog = true }
        }

        Spacer(Modifier.height(8.dp))
        if (devices.isEmpty()) {
            GlassCard(padding = PaddingValues(20.dp)) {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        Icons.Default.DevicesOther,
                        contentDescription = null,
                        tint = TextMuted(),
                        modifier = Modifier.size(40.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_direct_devices"), fontSize = 13.sp, color = TextSecondary())
                    Spacer(Modifier.height(6.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.open_furagent_on_the_other_device_and_copy_its_short_code_e") +
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.or_copy_its_connection_string_then_tap_add_here"),
                        fontSize = 11.sp,
                        color = TextMuted(),
                        modifier = Modifier.padding(horizontal = 20.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                devices.forEach { device ->
                    key(device.id) {
                        DirectDeviceCardDesktop(
                            device = device,
                            pingOk = pingStatus[device.id],
                            onPing = {
                                scope.launch {
                                    val ok = DirectTransfer.ping(device)
                                    pingStatus = pingStatus + (device.id to ok)
                                    if (ok) {
                                        DirectDeviceStore.touch(device.id)
                                        onInfo("${device.name} 在线")
                                    } else {
                                        onInfo("${device.name} 无法连通")
                                    }
                                }
                            },
                            onUpload = {
                                // 改用原生文件对话框
                                val files = NativeFilePicker.pickFiles(title = net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_files_to_send"))
                                if (files.isEmpty()) return@DirectDeviceCardDesktop
                                scope.launch {
                                    var okCount = 0
                                    var failMsg = ""
                                    files.forEach { f ->
                                        if (!f.exists() || !f.isFile) return@forEach
                                        val (ok, msg) = DirectTransfer.upload(device, f)
                                        if (ok) okCount++ else failMsg = msg
                                    }
                                    if (okCount > 0) {
                                        DirectDeviceStore.touch(device.id)
                                        onInfo("已发送 $okCount 个文件到 ${device.name}")
                                    } else {
                                        onInfo(failMsg.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.upload_failed") })
                                    }
                                }
                            },
                            onDelete = { pendingDeleteId = device.id }
                        )
                    }
                }
            }
        }
    }

    // 添加设备对话框（支持短码）
    if (showAddDialog) {
        var input by remember { mutableStateOf("") }
        var nameInput by remember { mutableStateOf("") }
        var errMsg by remember { mutableStateOf<String?>(null) }
        var pairing by remember { mutableStateOf(false) }
        val scopeAdd = rememberCoroutineScope()

        GlassDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_direct_device"),
            onDismiss = { if (!pairing) showAddDialog = false },
            width = 560.dp,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HintText(
                        "支持两种输入：\n" +
                                "· 短码：IP:短码（例如 192.168.1.100:A3F7C1），会自动向对方换取凭证\n" +
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.full_connection_string_ip_port_token_ready_to_use")
                    )
                    GlassTextField(
                        input,
                        { input = it; errMsg = null },
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.short_code_or_connection_string"),
                        placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.192_168_1_100_a3f7c1_or_192_168_1_100_8426_abc123def"),
                        singleLine = false, minLines = 2, maxLines = 3, monospace = true
                    )
                    GlassTextField(
                        nameInput,
                        { nameInput = it },
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.display_name_optional_2"),
                        placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.living_room_phone")
                    )
                    if (pairing) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = AccentColor()
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.exchanging_credentials_with_peer"), fontSize = 11.sp, color = TextSecondary())
                        }
                    }
                    errMsg?.let { Text(it, color = ErrorColor(), fontSize = 12.sp) }
                }
            },
            actions = {
                TextButton(onClick = { showAddDialog = false }, enabled = !pairing) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancel"), color = TextSecondary())
                }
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
                            // 短码流程：先解析 host/port/code，再调 /pair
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
                                DirectDeviceStore.add(device)
                                devices = DirectDeviceStore.list()
                                showAddDialog = false
                                onInfo("已添加：${device.name}（通过短码配对）")
                            }
                        } else {
                            // 完整连接串流程
                            val d = DirectDeviceStore.parseConnectionString(raw, nameInput)
                            if (d == null) {
                                errMsg = net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_connection_string_format")
                                return@TextButton
                            }
                            DirectDeviceStore.add(d)
                            devices = DirectDeviceStore.list()
                            showAddDialog = false
                            onInfo("已添加：${d.name}")
                        }
                    }
                ) {
                    Text(
                        if (pairing) net.xinkong.furagent.shared.i18n.Localization.t("ui.pairing") else net.xinkong.furagent.shared.i18n.Localization.t("ui.add"),
                        color = AccentColor(),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        )
    }

    // 删除确认
    pendingDeleteId?.let { id ->
        val d = devices.firstOrNull { it.id == id }
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_direct_device"),
            message = "确定从本机移除「${d?.name ?: id}」？只影响本机记录。",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), danger = true,
            onConfirm = {
                DirectDeviceStore.remove(id)
                devices = DirectDeviceStore.list()
                pendingDeleteId = null
            },
            onDismiss = { pendingDeleteId = null }
        )
    }

    // 刷新 token 确认
    if (showRefreshTokenConfirm) {
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_token_2"),
            message = "刷新后：\n" +
                    "· 本机短码会变化\n" +
                    "· 已配对的设备全部失效，需要重新配对\n" +
                    "· 正在传输的文件会中断\n\n" +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.continue"),
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.refresh"), danger = true,
            onConfirm = {
                showRefreshTokenConfirm = false
                val newShort = HttpFileServer.refreshToken()
                onInfo("token 已刷新，新短码：$newShort")
            },
            onDismiss = { showRefreshTokenConfirm = false }
        )
    }
}



@Composable
internal fun DirectDeviceCardDesktop(
    device: DirectDevice,
    pingOk: Boolean?,
    onPing: () -> Unit,
    onUpload: () -> Unit,
    onDelete: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var showDownloadDialog by remember { mutableStateOf(false) }
    var remoteName by remember { mutableStateOf("") }

    GlassCard(padding = PaddingValues(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val statusColor = when (pingOk) {
                true -> ResultColor()
                false -> ErrorColor()
                else -> TextMuted()
            }
            Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    device.name.ifBlank { device.host },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = TextPrimary()
                )
                Text(
                    "${device.host}:${device.port}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextMuted()
                )
            }
            SecondaryButton(net.xinkong.furagent.shared.i18n.Localization.t("ui.detect")) { onPing() }
            Spacer(Modifier.width(6.dp))
            PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.upload"), icon = Icons.Default.Upload) { onUpload() }
            Spacer(Modifier.width(6.dp))
            SecondaryButton(net.xinkong.furagent.shared.i18n.Localization.t("ui.download")) { showDownloadDialog = true }
            Spacer(Modifier.width(6.dp))
            DangerButton(net.xinkong.furagent.shared.i18n.Localization.t("common.delete")) { onDelete() }
        }
    }

    if (showDownloadDialog) {
        GlassDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.download_from_p_p1", device.name),
            onDismiss = { showDownloadDialog = false },
            width = 480.dp,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_a_filename_in_the_peer_receive_directory_or_an_absolut"))
                    GlassTextField(
                        remoteName,
                        { remoteName = it },
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.remote_filename"),
                        placeholder = "report.pdf",
                        monospace = true
                    )
                }
            },
            actions = {
                TextButton(onClick = { showDownloadDialog = false }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancel"), color = TextSecondary())
                }
                TextButton(onClick = {
                    val name = remoteName.trim()
                    if (name.isBlank()) return@TextButton
                    showDownloadDialog = false
                    scope.launch {
                        try {
                            val target = FileNaming.resolveReceiveFile(
                                DesktopSettingsHolder.current.receiveDir,
                                FileNaming.extractFileName(name)
                            )
                            val (ok, msg) = DirectTransfer.download(device, name, target)
                            ToastBus.info(msg)
                            if (ok) DirectDeviceStore.touch(device.id)
                        } catch (e: Exception) {
                            if (e is CancellationException) {
                                ensureActive()
                            }
                            ToastBus.error("下载失败：${e.message}")
                        }
                    }
                }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.download"), color = AccentColor(), fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

// 设备卡片

@Composable
internal fun DeviceCard(
    client: BridgeServer.ClientInfo,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onInfo: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val isPhone = client.endpoint == EndpointId.PHONE
    val initialPath = if (isPhone) "/sdcard" else "/"

    var currentPath by remember(client.id) { mutableStateOf(initialPath) }
    var entries by remember(client.id) { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var loading by remember(client.id) { mutableStateOf(false) }
    var error by remember(client.id) { mutableStateOf<String?>(null) }
    var searchText by remember(client.id) { mutableStateOf("") }
    var selectedPath by remember(client.id) { mutableStateOf<String?>(null) }
    var downloadingPath by remember(client.id) { mutableStateOf<String?>(null) }
    var contextMenuFor by remember(client.id) { mutableStateOf<String?>(null) }

    var pathDraft by remember(client.id) {
        mutableStateOf(displayRemotePath(currentPath, isPhone))
    }
    var pathEditing by remember(client.id) { mutableStateOf(false) }

    LaunchedEffect(currentPath) {
        if (!pathEditing) {
            pathDraft = displayRemotePath(currentPath, isPhone)
        }
    }

    fun load(path: String) {
        loading = true
        error = null
        selectedPath = null
        val backendPath = normalizeRemotePathForBackend(path, isPhone)
        scope.launch {
            val args = JSONObject().apply { put("path", backendPath) }
            val result: ToolResult = if (isPhone) {
                PhoneTools.callRemoteTool(client.id, "list_files", args, 20)
            } else {
                ToolResult.fail(net.xinkong.furagent.shared.i18n.Localization.t("ui.browsing_other_desktop_pcs_is_not_supported_yet"))
            }
            loading = false
            if (!result.success) {
                error = result.output.removePrefix("失败：")
                entries = emptyList()
            } else {
                entries = parseRemoteEntries(result.output, backendPath)
                if (entries.isEmpty()) error = net.xinkong.furagent.shared.i18n.Localization.t("ui.empty_directory")
            }
        }
    }

    fun downloadFile(remotePath: String) {
        downloadingPath = remotePath
        scope.launch {
            val fileName = remotePath.substringAfterLast('/')
            val target = FileNaming.resolveReceiveFile(
                DesktopSettingsHolder.current.receiveDir,
                fileName
            )
            val (ok, msg) = PhoneTools.downloadFileFromClient(client.id, remotePath, target)
            downloadingPath = null
            onInfo(msg)
            if (ok) {
                try {
                    val os = System.getProperty("os.name").lowercase()
                    val cmd = when {
                        os.contains("win") -> arrayOf("explorer", "/select,", target.absolutePath)
                        os.contains("mac") -> arrayOf("open", "-R", target.absolutePath)
                        else -> arrayOf("xdg-open", target.parentFile?.absolutePath ?: ".")
                    }
                    ProcessBuilder(*cmd).start()
                } catch (_: Exception) { }
            }
        }
    }

    fun downloadFolder(remotePath: String) {
        downloadingPath = remotePath
        scope.launch {
            val tmpName = "_furagent_tmp_${System.currentTimeMillis()}.zip"
            val zipPath = "/sdcard/FurAgent/temp/$tmpName"

            val zipArgs = JSONObject().apply {
                put("op", "zip")
                put("source_dir", remotePath)
                put("output_zip", zipPath)
            }
            val zipResult = PhoneTools.callRemoteTool(client.id, "zip", zipArgs, 180)
            if (!zipResult.success) {
                downloadingPath = null
                onInfo("打包失败：${zipResult.output.take(200)}")
                return@launch
            }

            val target = FileNaming.resolveReceiveFile(
                DesktopSettingsHolder.current.receiveDir,
                tmpName
            )
            val (dlOk, dlMsg) = PhoneTools.downloadFileFromClient(client.id, zipPath, target)

            if (dlOk) {
                try {
                    PhoneTools.deleteFileOnClient(client.id, zipPath)
                } catch (_: Exception) {
                    ensureActive()
                }
            }

            downloadingPath = null
            onInfo(dlMsg)

            if (dlOk) {
                try {
                    val os = System.getProperty("os.name").lowercase()
                    val cmd = when {
                        os.contains("win") -> arrayOf("explorer", "/select,", target.absolutePath)
                        os.contains("mac") -> arrayOf("open", "-R", target.absolutePath)
                        else -> arrayOf("xdg-open", target.parentFile?.absolutePath ?: ".")
                    }
                    ProcessBuilder(*cmd).start()
                } catch (_: Exception) { }
            }
        }
    }

    fun uploadFile() {
        // 改用原生文件对话框
        val chosen = NativeFilePicker.pickFiles(title = net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_files_to_upload"))
        if (chosen.isEmpty()) return

        scope.launch {
            var successCount = 0
            var failMsg = ""
            for (f in chosen) {
                if (!f.exists() || !f.isFile) {
                    failMsg = "${f.name} 不是文件"
                    continue
                }
                val (ok, _) = PhoneTools.uploadFileToClient(client.id, f, currentPath)
                if (ok) successCount++ else failMsg = "上传 ${f.name} 失败"
            }
            onInfo(
                if (successCount > 0) "已上传 $successCount 个文件"
                else failMsg.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.upload_failed") }
            )
            if (successCount > 0) load(currentPath)
        }
    }

    LaunchedEffect(isExpanded, client.id, currentPath) {
        if (isExpanded) {
            load(currentPath)
        }
    }

    Surface(
        color = CardColor(),
        shape = RoundedCornerShape(Radius.MD),
        border = BorderStroke(1.dp, BorderColor()),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = Radius.MD, topEnd = Radius.MD))
                    .clickable { onToggleExpand() }
                    .padding(Spacing.CARD_PADDING)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(38.dp).clip(CircleShape).background(AccentSoft()),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (isPhone) Icons.Default.Smartphone else Icons.Default.Computer,
                            contentDescription = null,
                            tint = AccentColor(),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                client.deviceName.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.unknown_device") },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = TextPrimary()
                            )
                            Spacer(Modifier.weight(1f))
                            Text(
                                client.remote.trimStart('/'),
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextSecondary()
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "ID：${client.id}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextMuted(),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Visible
                        )
                        if (client.mac.isNotBlank()) {
                            Spacer(Modifier.height(3.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.mac_colon", client.mac),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted()
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t(
                                "ui.connected_at", DateFormats.formatDateTime(client.connectedAt)
                            ),
                            fontSize = 11.sp,
                            color = TextMuted()
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (isExpanded) net.xinkong.furagent.shared.i18n.Localization.t("ui.click_to_collapse_the_file_list")
                            else net.xinkong.furagent.shared.i18n.Localization.t("ui.click_to_expand_the_file_list"),
                            fontSize = 11.sp,
                            color = TextSecondary()
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    val rotation by animateFloatAsState(
                        targetValue = if (isExpanded) 180f else 0f,
                        animationSpec = tween(200, easing = FastOutSlowInEasing),
                        label = "deviceCardArrow"
                    )
                    Icon(
                        Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = TextSecondary(),
                        modifier = Modifier
                            .size(20.dp)
                            .graphicsLayer { rotationZ = rotation }
                    )
                }
            }

            AnimatedVisibility(
                visible = isExpanded,
                enter = expandVertically(
                    animationSpec = tween(260, easing = FastOutSlowInEasing),
                    expandFrom = Alignment.Top
                ) + fadeIn(tween(200)),
                exit = shrinkVertically(
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                    shrinkTowards = Alignment.Top
                ) + fadeOut(tween(150))
            ) {
                Column(Modifier.fillMaxWidth()) {
                    GlassDivider(color = BorderSubtle())
                    Column(
                        Modifier.padding(Spacing.CARD_PADDING),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(Modifier.weight(1f)) {
                                GlassTextField(
                                    pathDraft,
                                    { input ->
                                        pathDraft = input
                                        pathEditing = true
                                    },
                                    singleLine = true,
                                    monospace = true,
                                    leadingIcon = Icons.Default.Folder
                                )
                            }
                            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.jump")) {
                                val real = toRealRemotePath(pathDraft)
                                pathEditing = false
                                if (real.isBlank()) {
                                    load(currentPath)
                                } else if (real == currentPath) {
                                    pathDraft = displayRemotePath(real, isPhone)
                                    load(currentPath)
                                } else {
                                    currentPath = real
                                }
                            }
                            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.parent")) {
                                val normalized = normalizeRemotePathForBackend(currentPath, isPhone)
                                if (isInternalStorageRoot(normalized)) {
                                    onInfo(net.xinkong.furagent.shared.i18n.Localization.t("ui.already_at_the_internal_storage_root"))
                                } else {
                                    val parent = normalized.trimEnd('/').substringBeforeLast('/', "")
                                    if (parent.isNotBlank()) currentPath = parent
                                }
                            }
                            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("common.refresh")) {
                                if (pathEditing) {
                                    val real = toRealRemotePath(pathDraft)
                                    pathEditing = false
                                    if (real.isNotBlank() && real != currentPath) {
                                        currentPath = real
                                        return@SecondaryButton
                                    }
                                }
                                load(currentPath)
                            }
                            PrimaryButton(
                                text = net.xinkong.furagent.shared.i18n.Localization.t("ui.upload"),
                                icon = Icons.Default.Upload,
                                enabled = downloadingPath == null
                            ) { uploadFile() }
                        }

                        Box(Modifier.width(220.dp)) {
                            GlassTextField(
                                searchText, { searchText = it },
                                singleLine = true, placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.search_filenames"),
                                leadingIcon = Icons.Default.Search
                            )
                        }

                        val filtered = remember(entries, searchText) {
                            if (searchText.isBlank()) entries
                            else entries.filter { it.name.contains(searchText, ignoreCase = true) }
                        }

                        Box(
                            Modifier.fillMaxWidth().height(320.dp)
                                .clip(RoundedCornerShape(Radius.SM))
                                .background(CardStrongColor())
                                .border(1.dp, BorderColor(), RoundedCornerShape(Radius.SM))
                        ) {
                            when {
                                loading -> Box(
                                    Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    LoadingBox(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.loading"))
                                }
                                error != null && filtered.isEmpty() -> Column(
                                    Modifier.fillMaxSize().padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        Icons.Default.Warning,
                                        contentDescription = null,
                                        tint = ErrorColor(),
                                        modifier = Modifier.size(40.dp)
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    Text(error!!, fontSize = 12.sp, color = ErrorColor())
                                }
                                filtered.isEmpty() -> Column(
                                    Modifier.fillMaxSize().padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        Icons.Default.FolderOpen,
                                        contentDescription = null,
                                        tint = TextMuted(),
                                        modifier = Modifier.size(40.dp)
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        if (searchText.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.empty_directory") else net.xinkong.furagent.shared.i18n.Localization.t("ui.no_matches_2"),
                                        fontSize = 12.sp,
                                        color = TextSecondary()
                                    )
                                }
                                else -> LazyColumn(
                                    Modifier.fillMaxSize().padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    items(filtered, key = { it.path }) { entry ->
                                        Box(
                                            Modifier.animateItem(
                                                fadeInSpec = tween(180),
                                                placementSpec = tween(220),
                                                fadeOutSpec = tween(140)
                                            )
                                        ) {
                                            val selected = selectedPath == entry.path
                                            val isDownloading = downloadingPath == entry.path

                                            RemoteEntryRow(
                                                entry = entry,
                                                selected = selected,
                                                downloading = isDownloading,
                                                onSelect = {
                                                    selectedPath = if (selected) null else entry.path
                                                },
                                                onDoubleClick = {
                                                    if (entry.isDirectory) {
                                                        currentPath = entry.path
                                                    } else {
                                                        downloadFile(entry.path)
                                                    }
                                                },
                                                onRightClick = {
                                                    selectedPath = entry.path
                                                    contextMenuFor = entry.path
                                                }
                                            )
                                        }

                                        if (contextMenuFor == entry.path) {
                                            var menuOpen by remember { mutableStateOf(true) }
                                            DropdownMenu(
                                                expanded = menuOpen,
                                                onDismissRequest = {
                                                    menuOpen = false
                                                    contextMenuFor = null
                                                },
                                                containerColor = CardColor()
                                            ) {
                                                if (entry.isDirectory) {
                                                    DropdownMenuItem(
                                                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.open"), fontSize = 13.sp, color = TextPrimary()) },
                                                        onClick = {
                                                            menuOpen = false
                                                            contextMenuFor = null
                                                            currentPath = entry.path
                                                        }
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.download_this_folder"), fontSize = 13.sp, color = AccentColor()) },
                                                        onClick = {
                                                            menuOpen = false
                                                            contextMenuFor = null
                                                            downloadFolder(entry.path)
                                                        }
                                                    )
                                                } else {
                                                    DropdownMenuItem(
                                                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.download"), fontSize = 13.sp, color = AccentColor()) },
                                                        onClick = {
                                                            menuOpen = false
                                                            contextMenuFor = null
                                                            downloadFile(entry.path)
                                                        }
                                                    )
                                                }
                                                DropdownMenuItem(
                                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_path"), fontSize = 13.sp, color = TextPrimary()) },
                                                    onClick = {
                                                        menuOpen = false
                                                        contextMenuFor = null
                                                        SafeClipboard.setText(displayRemotePath(entry.path, isPhone))
                                                        onInfo("已复制：${displayRemotePath(entry.path, isPhone)}")
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), fontSize = 13.sp, color = ErrorColor()) },
                                                    onClick = {
                                                        menuOpen = false
                                                        contextMenuFor = null
                                                        scope.launch {
                                                            val (ok, msg) = PhoneTools.deleteFileOnClient(
                                                                client.id, entry.path
                                                            )
                                                            onInfo(if (ok) "已删除：${entry.name}" else msg)
                                                            if (ok) load(currentPath)
                                                        }
                                                    }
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

@Composable
internal fun RemoteEntryRow(
    entry: RemoteEntry,
    selected: Boolean,
    downloading: Boolean,
    onSelect: () -> Unit,
    onDoubleClick: () -> Unit,
    onRightClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            selected -> AccentSoft()
            hovered -> CardHoverColor()
            else -> Color.Transparent
        },
        animationSpec = tween(120),
        label = "remoteEntryBg"
    )

    val lastClickTimes = remember { mutableStateMapOf<String, Long>() }

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Radius.XS))
            .background(bg)
            .pointerInput(entry.path) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Press) {
                            val isRight = try { event.buttons.isSecondaryPressed } catch (_: Throwable) { false }
                            if (isRight) {
                                onRightClick()
                                continue
                            }
                            val now = System.currentTimeMillis()
                            val last = lastClickTimes[entry.path] ?: 0L
                            if (now - last < 380) {
                                lastClickTimes.remove(entry.path)
                                onDoubleClick()
                            } else {
                                lastClickTimes[entry.path] = now
                                onSelect()
                            }
                        }
                    }
                }
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (entry.isDirectory) Icons.Default.Folder else fileIcon(entry.name),
            contentDescription = null,
            tint = if (entry.isDirectory) AccentColor() else TextSecondary(),
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            entry.name,
            fontSize = 13.sp,
            color = TextPrimary(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (entry.sizeText.isNotBlank()) {
            Text(
                entry.sizeText,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = TextMuted()
            )
            Spacer(Modifier.width(10.dp))
        }
        if (downloading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = AccentColor()
            )
        }
    }
}

internal fun parseRemoteEntries(raw: String, basePath: String): List<RemoteEntry> {
    val out = mutableListOf<RemoteEntry>()
    var dir = basePath
    raw.lines().forEach { line ->
        val t = line.trim()
        when {
            t.startsWith("目录：") -> {
                dir = t.removePrefix("目录：").trim()
            }
            t.startsWith("[目录]") -> {
                val name = t.removePrefix("[目录]").trim()
                if (name.isNotBlank()) out.add(RemoteEntry(name, joinPath(dir, name), true, ""))
            }
            t.startsWith("[文件]") -> {
                val rest = t.removePrefix("[文件]").trim()
                val m = Regex("""^(.+?)\s*\(([^)]+)\)$""").find(rest)
                val name = m?.groupValues?.get(1)?.trim() ?: rest
                val size = m?.groupValues?.get(2)?.trim() ?: ""
                if (name.isNotBlank()) out.add(RemoteEntry(name, joinPath(dir, name), false, size))
            }
        }
    }
    return out
}

internal fun joinPath(dir: String, name: String): String {
    if (dir.isBlank()) return name
    return if (dir.endsWith("/")) "$dir$name" else "$dir/$name"
}

internal fun getLocalIpAddress(): String? {
    return try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) { null }
}

internal fun fileIcon(name: String): ImageVector {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic" -> Icons.Default.Image
        "mp4", "mov", "avi", "mkv", "webm" -> Icons.Default.Movie
        "mp3", "wav", "flac", "ogg", "m4a" -> Icons.Default.MusicNote
        "zip", "rar", "7z", "tar", "gz" -> Icons.Default.FolderZip
        "txt", "md", "json", "xml", "kt", "java", "py", "js" -> Icons.Default.Description
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
}
