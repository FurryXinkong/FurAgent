package net.xinkong.furagent.ui.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.util.formatFileSize
import net.xinkong.furagent.ui.Button
import net.xinkong.furagent.ui.OutlinedButton
import net.xinkong.furagent.ui.PocoCard
import net.xinkong.furagent.ui.SuccessColor

/**
 * PcHub Tab 1：文件传输（从 PcHubPage.kt 拆分）。
 */
// Tab 1：文件传输

@Composable
fun PcFileTransferTab(
    modifier: Modifier = Modifier,
    connected: Boolean,
    onConfigure: () -> Unit,
    onInfo: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val httpPort by PcBridgeClient.httpPort.collectAsState()
    val httpToken by PcBridgeClient.httpToken.collectAsState()
    val httpReady = connected && httpPort > 0 && httpToken.isNotBlank()

    // ============ 发送到电脑 ============
    var sendUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var sendLocalName by remember { mutableStateOf("") }
    var sendSize by remember { mutableLongStateOf(0L) }
    var sendStatus by remember { mutableStateOf("") }
    var sendOk by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var sendProgress by remember { mutableFloatStateOf(0f) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val name = queryFileName(context, uri) ?: "picked_${System.currentTimeMillis()}"
                // 只记录 URI 与元数据，不做任何拷贝：几 GB 文件也能秒选，
                // 发送时由 StreamRequestBody 边读边传，不再需要本地暂存目录。
                sendUri = uri
                sendLocalName = name
                sendSize = queryFileSize(context, uri)
                sendStatus = ""
                sendOk = false
            } catch (e: Exception) {
                sendStatus = "读取失败：${e.message}"
                sendOk = false
            }
        }
    }

    fun doSend() {
        val uri = sendUri ?: return
        if (sending || !httpReady) return
        sending = true
        sendStatus = net.xinkong.furagent.shared.i18n.Localization.t("ui.uploading")
        sendOk = true
        sendProgress = 0f

        scope.launch {
            val result = PcBridgeClient.uploadStreamToPc(
                fileName = sendLocalName,
                contentLength = sendSize,
                openStream = { context.contentResolver.openInputStream(uri) },
                onProgress = { read, total ->
                    sendProgress = if (total > 0) read.toFloat() / total else 0f
                }
            )
            sending = false
            sendOk = result.first
            sendStatus = result.second
        }
    }

    // 转发给另一台设备（通过电脑中转 relay）
    var relayUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var relayFileName by remember { mutableStateOf("") }
    var relayFileSize by remember { mutableLongStateOf(0L) }
    var relayTargets by remember { mutableStateOf<List<PcBridgeClient.PeerInfo>?>(null) }
    var relayTargetLoading by remember { mutableStateOf(false) }
    var relayTargetError by remember { mutableStateOf<String?>(null) }
    var relaySelectedTarget by remember { mutableStateOf<PcBridgeClient.PeerInfo?>(null) }
    var relaySending by remember { mutableStateOf(false) }
    var showRelayDialog by remember { mutableStateOf(false) }
    var lastRelayId by remember { mutableStateOf<String?>(null) }
    var lastRelayStatus by remember { mutableStateOf<String?>(null) }

    val relayPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val name = queryFileName(context, uri) ?: "picked_${System.currentTimeMillis()}"
                relayUri = uri
                relayFileName = name
                relayFileSize = queryFileSize(context, uri)
                relaySelectedTarget = null
                relayTargets = null
                relayTargetError = null
                showRelayDialog = true

                // 自动拉取在线设备
                relayTargetLoading = true
                val localMac = PcBridgeClient.getLocalMac()
                val peers = withContext(Dispatchers.IO) { PcBridgeClient.listPeers() }
                // 用 MAC 过滤自己：设备名是"厂商 型号"，同型号两机重名会误删目标
                relayTargets = peers.filter { it.mac != localMac }
                relayTargetLoading = false
                if (relayTargets.isNullOrEmpty()) {
                    relayTargetError = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_other_online_devices_only_this_phone_and_the_pc")
                }
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                relayTargetLoading = false
                relayTargetError = "拉取设备列表失败：${e.message}"
                onInfo("读取失败：${e.message}")
            }
        }
    }

    fun doRelay() {
        val uri = relayUri ?: return
        val target = relaySelectedTarget ?: return
        if (relaySending) return
        relaySending = true
        scope.launch {
            try {
                val relayId = withContext(Dispatchers.IO) {
                    PcBridgeClient.sendRelayStream(
                        targetClientId = target.id,
                        fileName = relayFileName,
                        size = relayFileSize,
                        openStream = { context.contentResolver.openInputStream(uri) }
                    )
                }
                relaySending = false
                lastRelayId = relayId
                lastRelayStatus = net.xinkong.furagent.shared.i18n.Localization.t("ui.relay_started_waiting_for_the_other_side_s_receipt")
                onInfo("已发起中转，relayId=$relayId")
                showRelayDialog = false
                relayUri = null
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                relaySending = false
                onInfo("发起中转失败：${e.message}")
            }
        }
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!connected) {
            item {
                PocoCard {
                    Column(
                        modifier = Modifier.padding(20.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Default.Computer,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(56.dp)
                        )
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.not_connected_to_a_pc_yet"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "1. 在电脑上打开 FurAgent Desktop\n" +
                                    "2. 查看电脑端显示的 IP 和端口\n" +
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.3_tap_the_button_below_to_fill_it_into_your_phone"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            lineHeight = 18.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        Button(
                            onClick = onConfigure,
                            shape = RoundedCornerShape(Radius.SM),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Settings, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_pc_connection"))
                        }
                    }
                }
            }
        }

        // ============ 发送到电脑 ============
        item {
            PocoCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.send_to_pc"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        if (httpReady) net.xinkong.furagent.shared.i18n.Localization.t("ui.http_channel_ready") else net.xinkong.furagent.shared.i18n.Localization.t("ui.http_channel_not_ready_connect_first"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedButton(
                        onClick = { picker.launch("*/*") },
                        enabled = !sending,
                        shape = RoundedCornerShape(Radius.SM),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (sendLocalName.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_file")
                            else "已选：$sendLocalName",
                            maxLines = 1
                        )
                    }

                    if (sendUri != null) {
                        Text(
                            "大小：${if (sendSize > 0) formatFileSize(sendSize) else "未知"}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (sending) {
                        // 进度由 StreamRequestBody 每写 128KB 回调一次，现在是真的进度
                        LinearProgressIndicator(
                            progress = { sendProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            if (sendProgress > 0f) "${(sendProgress * 100).toInt()}%"
                            else net.xinkong.furagent.shared.i18n.Localization.t("ui.establishing_connection"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Button(
                        onClick = { doSend() },
                        enabled = !sending && httpReady && sendUri != null,
                        shape = RoundedCornerShape(Radius.SM),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (sending) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(if (sending) net.xinkong.furagent.shared.i18n.Localization.t("ui.uploading_2") else net.xinkong.furagent.shared.i18n.Localization.t("ui.send"))
                    }

                    if (sendStatus.isNotBlank()) {
                        Text(
                            sendStatus,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = if (sendOk) SuccessColor() else MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // 转发给另一台设备（relay）
        item {
            PocoCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.forward_to_another_device"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.pick_a_local_file_and_relay_it_through_the_pc_to_another_pho") +
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.for_when_two_devices_are_offline_from_each_other_but_both_ca") +
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.files_go_through_the_http_channel_large_files_are_supported"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 17.sp
                    )

                    Button(
                        onClick = {
                            if (!connected) {
                                onInfo(net.xinkong.furagent.shared.i18n.Localization.t("ui.please_connect_to_a_pc_first"))
                                return@Button
                            }
                            relayPicker.launch("*/*")
                        },
                        enabled = connected && !relaySending,
                        shape = RoundedCornerShape(Radius.SM),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_file_and_forward"))
                    }

                    // 上一次 relay 的结果
                    lastRelayId?.let { id ->
                        Spacer(Modifier.height(2.dp))
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                        Spacer(Modifier.height(2.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Info, null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "relayId：$id",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                                lastRelayStatus?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            TextButton(onClick = {
                                val status = PcBridgeClient.getRelayStatus(id)
                                lastRelayStatus = if (status == null) {
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_receipt_yet_the_other_side_may_still_be_receiving")
                                } else {
                                    if (status.first) "已完成：${status.second}"
                                    else "失败：${status.second}"
                                }
                            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.check_status"), fontSize = 12.sp) }
                        }
                    }
                }
            }
        }

        item {
            PocoCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.tip"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.download_from_pc_go_to_the_browse_files_tab_and_click_a_file"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.direct_transfer_with_another_phone_pc_no_pc_relay_go_to_the"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }

    // relay 目标选择对话框
    if (showRelayDialog) {
        val fileUri = relayUri
        AlertDialog(
            onDismissRequest = { if (!relaySending) showRelayDialog = false },
            shape = RoundedCornerShape(Radius.DIALOG),
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.forward_to_another_device")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (fileUri != null) {
                        Column {
                            Text(
                                "文件：$relayFileName",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2
                            )
                            Text(
                                "大小：${formatFileSize(relayFileSize)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )

                    when {
                        relayTargetLoading -> {
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.fetching_device_list"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        relayTargetError != null -> {
                            Text(
                                relayTargetError!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        relayTargets.isNullOrEmpty() -> {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_other_online_devices"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        else -> {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 320.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.select_target_device"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(2.dp))
                                relayTargets!!.forEach { peer ->
                                    val selected = relaySelectedTarget?.id == peer.id
                                    val bg by animateColorAsState(
                                        targetValue = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                        animationSpec = furSpec(Motion.QUICK_MS),
                                        label = "relayTargetBg"
                                    )
                                    val border = if (selected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    }

                                    Surface(
                                        color = bg,
                                        shape = RoundedCornerShape(Radius.SM),
                                        border = BorderStroke(1.dp, border),
                                        onClick = { relaySelectedTarget = peer },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                if (peer.endpoint == "phone") Icons.Default.Smartphone
                                                else Icons.Default.Computer,
                                                contentDescription = null,
                                                tint = if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Spacer(Modifier.width(10.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    peer.deviceName.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.unknown_device") },
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1
                                                )
                                                Text(
                                                    buildString {
                                                        if (peer.endpoint.isNotBlank()) {
                                                            append(if (peer.endpoint == "phone") net.xinkong.furagent.shared.i18n.Localization.t("ui.phone") else net.xinkong.furagent.shared.i18n.Localization.t("ui.pc"))
                                                        }
                                                        if (peer.mac.isNotBlank()) {
                                                            append(" · ")
                                                            append(peer.mac)
                                                        } else if (peer.remote.isNotBlank()) {
                                                            append(" · ")
                                                            append(peer.remote.trimStart('/'))
                                                        }
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1
                                                )
                                            }
                                            if (selected) {
                                                Icon(
                                                    Icons.Default.CheckCircle,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (relaySending) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.uploading_to_pc"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !relaySending && relaySelectedTarget != null,
                    onClick = { doRelay() }
                ) {
                    Text(
                        if (relaySending) net.xinkong.furagent.shared.i18n.Localization.t("ui.forwarding") else net.xinkong.furagent.shared.i18n.Localization.t("ui.forward"),
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        enabled = !relaySending,
                        onClick = {
                            relayUri = null
                            showRelayDialog = false
                        }
                    ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
                    if (relayTargets != null) {
                        TextButton(
                            enabled = !relayTargetLoading && !relaySending,
                            onClick = {
                                scope.launch {
                                    relayTargetLoading = true
                                    relayTargetError = null
                                    try {
                                        val localMac = PcBridgeClient.getLocalMac()
                                        val peers = withContext(Dispatchers.IO) {
                                            PcBridgeClient.listPeers()
                                        }
                                        relayTargets = peers.filter { it.mac != localMac }
                                        if (relayTargets.isNullOrEmpty()) {
                                            relayTargetError = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_other_online_devices_2")
                                        }
                                    } catch (e: Exception) {
                                        if (e is CancellationException) {
                                            ensureActive()
                                        }
                                        relayTargetError = "刷新失败：${e.message}"
                                    }
                                    relayTargetLoading = false
                                }
                            }
                        ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.refresh")) }
                    }
                }
            }
        )
    }
}
