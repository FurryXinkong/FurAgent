package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.furAnimateItem
import net.xinkong.furagent.desktop.system.DesktopFileLauncher

import net.xinkong.furagent.desktop.system.DesktopPlatform
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.bridge.BridgeServer
import net.xinkong.furagent.desktop.bridge.HttpFileServer
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.desktop.data.DirectDeviceStore
import net.xinkong.furagent.desktop.data.ScrcpyDeviceCaps
import net.xinkong.furagent.desktop.data.ScrcpyDeviceCapsLoader
import net.xinkong.furagent.desktop.data.ScrcpyProfile
import net.xinkong.furagent.desktop.data.ScrcpySettingsStore
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.desktop.system.NativeFilePicker
import net.xinkong.furagent.desktop.tools.PhoneTools
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.EndpointId
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.*
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.*

// 设备卡片

@Composable
internal fun DeviceCard(
    client: BridgeServer.ClientInfo,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onInfo: (String) -> Unit,
    onMirror: ((ScrcpyProfile) -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    var mirrorSettingsOpen by remember { mutableStateOf(false) }
    var mirroringProfile by remember { mutableStateOf(ScrcpySettingsStore.load()) }
    var mirroringCaps by remember { mutableStateOf(ScrcpyDeviceCaps()) }
    var capsLoading by remember { mutableStateOf(false) }
    var capsError by remember { mutableStateOf<String?>(null) }
    val deviceMenu = rememberContextMenuState()

    fun refreshCaps(force: Boolean) {
        capsLoading = true
        capsError = null
        ScrcpyDeviceCapsLoader.refresh(client.id, force) { caps ->
            mirroringCaps = caps
            capsError = caps.error
            capsLoading = false
        }
    }
    val isPhone = client.endpoint == EndpointId.PHONE
    val initialPath = if (isPhone) "/sdcard" else "/"

    var currentPath by remember(client.id) { mutableStateOf(initialPath) }
    var entries by remember(client.id) { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var loading by remember(client.id) { mutableStateOf(false) }
    var error by remember(client.id) { mutableStateOf<String?>(null) }
    var searchText by remember(client.id) { mutableStateOf("") }
    var selectedPath by remember(client.id) { mutableStateOf<String?>(null) }
    var downloadingPath by remember(client.id) { mutableStateOf<String?>(null) }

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
                DesktopFileLauncher.reveal(target.absolutePath)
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
                onInfo(Localization.t("ui.zip_failed", zipResult.output.take(200)))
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
                DesktopFileLauncher.reveal(target.absolutePath)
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
                    failMsg = Localization.t("ui.not_a_file", f.name)
                    continue
                }
                val (ok, _) = PhoneTools.uploadFileToClient(client.id, f, currentPath)
                if (ok) successCount++ else failMsg = Localization.t("ui.upload_failed", f.name)
            }
            onInfo(
                if (successCount > 0) Localization.t("ui.uploaded_count", successCount)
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
                    .then(deviceMenu.rightClick("device-${client.id}"))
                    .then(deviceMenu.anchor())
                    .clickable { onToggleExpand() }
                    .padding(Spacing.CARD_PADDING)
            ) {
                CompactContextMenu(
                    expanded = deviceMenu.expanded,
                    onDismiss = { deviceMenu.dismiss() },
                    offset = deviceMenu.position.offset
                ) {
                    Item(
                        label = if (isExpanded) net.xinkong.furagent.shared.i18n.Localization.t("ui.click_to_collapse_the_file_list")
                                else net.xinkong.furagent.shared.i18n.Localization.t("ui.click_to_expand_the_file_list"),
                        icon = Icons.Default.ExpandMore
                    ) { deviceMenu.dismiss(); onToggleExpand() }
                    if (onMirror != null) {
                        Item(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.mirror_this_device"),
                            icon = Icons.Default.PlayArrow
                        ) { deviceMenu.dismiss(); onMirror(mirroringProfile) }
                    }
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_path"),
                        icon = Icons.Default.ContentCopy
                    ) {
                        deviceMenu.dismiss()
                        onInfo(client.remote.trimStart('/'))
                    }
                }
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
                        animationSpec = furSpec(Motion.NORMAL_MS),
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
                    animationSpec = furSpec(Motion.SLOW_MS),
                    expandFrom = Alignment.Top
                ) + fadeIn(furSpec(Motion.NORMAL_MS)),
                exit = shrinkVertically(
                    animationSpec = furSpec(Motion.NORMAL_MS),
                    shrinkTowards = Alignment.Top
                ) + fadeOut(furSpec(Motion.QUICK_MS))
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
                        if (isPhone && onMirror != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                SecondaryButton(
                                    text = Localization.t("ui.mirror_settings"),
                                    icon = Icons.Default.Settings,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    mirrorSettingsOpen = true
                                    refreshCaps(force = false)
                                }
                                PrimaryButton(
                                    text = Localization.t("ui.start_mirroring"),
                                    icon = Icons.Default.PlayArrow,
                                    modifier = Modifier.weight(1f)
                                ) { onMirror(mirroringProfile) }
                            }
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
                                else -> ScrollableLazyColumn(
                                    Modifier.fillMaxSize().padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    items(filtered, key = { it.path }) { entry ->
                                        val fileMenu = rememberContextMenuState()
                                        Box(
                                            furAnimateItem()
                                                .then(fileMenu.rightClick(entry.path))
                                                .then(fileMenu.anchor())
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
                                                }
                                            )
                                        }

                                        CompactContextMenu(
                                            expanded = fileMenu.expanded,
                                            onDismiss = { fileMenu.dismiss() },
                                            offset = fileMenu.position.offset
                                        ) {
                                            if (entry.isDirectory) {
                                                Item(
                                                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.open"),
                                                    icon = Icons.Default.Description
                                                ) { fileMenu.dismiss(); currentPath = entry.path }
                                                Item(
                                                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.download_this_folder"),
                                                    icon = Icons.Default.Download
                                                ) { fileMenu.dismiss(); downloadFolder(entry.path) }
                                            } else {
                                                Item(
                                                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.download"),
                                                    icon = Icons.Default.Download
                                                ) { fileMenu.dismiss(); downloadFile(entry.path) }
                                            }
                                            Item(
                                                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_path"),
                                                icon = Icons.Default.ContentCopy
                                            ) {
                                                fileMenu.dismiss()
                                                val text = displayRemotePath(entry.path, isPhone)
                                                SafeClipboard.setText(text)
                                                onInfo(Localization.t("ui.copied_to_clipboard", text))
                                            }
                                            Item(
                                                label = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                                                icon = Icons.Default.Delete,
                                                danger = true
                                            ) {
                                                fileMenu.dismiss()
                                                scope.launch {
                                                    val (ok, msg) = PhoneTools.deleteFileOnClient(client.id, entry.path)
                                                    onInfo(if (ok) Localization.t("ui.deleted", entry.name) else msg)
                                                    if (ok) load(currentPath)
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

    if (mirrorSettingsOpen) {
        GlassDialog(
            title = Localization.t("ui.mirror_settings"),
            onDismiss = { mirrorSettingsOpen = false },
            fullScreen = true,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        Localization.t("ui.mirror_settings_hint"),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    when {
                        capsLoading -> Text(
                            Localization.t("ui.loading_device_caps"),
                            fontSize = 11.sp, color = TextMuted()
                        )
                        capsError != null -> Text(
                            Localization.t("ui.device_caps_failed", capsError ?: ""),
                            fontSize = 11.sp, color = ErrorColor()
                        )
                    }
                    TextButton(onClick = { refreshCaps(force = true) }, enabled = !capsLoading) {
                        Text(Localization.t("ui.refresh_capabilities"), fontSize = 11.sp)
                    }

                    @Composable fun optionField(
                        label: String,
                        current: String,
                        options: List<String>,
                        onPick: (String) -> Unit
                    ) {
                        var expanded by remember { mutableStateOf(false) }
                        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Box {
                            SecondaryButton(
                                text = current.ifBlank { Localization.t("ui.use_default") },
                                icon = Icons.Default.ArrowDropDown
                            ) { expanded = true }
                            CompactContextMenu(
                                expanded = expanded,
                                onDismiss = { expanded = false }
                            ) {
                                options.forEach { option ->
                                    Item(label = option, selected = option == current) {
                                        expanded = false
                                        onPick(option)
                                    }
                                }
                            }
                        }
                    }

                    optionField(
                        Localization.t("ui.video_bitrate"),
                        mirroringProfile.videoBitRate,
                        mirroringCaps.bitrateOptions,
                        onPick = { mirroringProfile = mirroringProfile.copy(videoBitRate = it) }
                    )
                    optionField(
                        Localization.t("ui.max_frame_rate"),
                        if (mirroringProfile.maxFps > 0) mirroringProfile.maxFps.toString() else "",
                        mirroringCaps.fpsOptions,
                        onPick = { mirroringProfile = mirroringProfile.copy(maxFps = it.toIntOrNull() ?: 0) }
                    )
                    optionField(
                        Localization.t("ui.max_resolution"),
                        if (mirroringProfile.maxSize > 0) mirroringProfile.maxSize.toString() else "",
                        mirroringCaps.maxSizeOptions,
                        onPick = { mirroringProfile = mirroringProfile.copy(maxSize = it.toIntOrNull() ?: 0) }
                    )

                    OutlinedTextField(
                        value = if (mirroringProfile.fallbackPort > 0) mirroringProfile.fallbackPort.toString() else "",
                        onValueChange = {
                            mirroringProfile = mirroringProfile.copy(
                                fallbackPort = it.filter { c -> c.isDigit() }.take(5).toIntOrNull() ?: 0
                            )
                        },
                        label = { Text(Localization.t("ui.fallback_port")) },
                        placeholder = { Text("5555") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        Localization.t("ui.fallback_port_hint"),
                        fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = mirroringProfile.turnScreenOff,
                            onCheckedChange = { mirroringProfile = mirroringProfile.copy(turnScreenOff = it) }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(Localization.t("ui.turn_screen_off"), fontSize = 13.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = mirroringProfile.stayAwake,
                            onCheckedChange = { mirroringProfile = mirroringProfile.copy(stayAwake = it) }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(Localization.t("ui.stay_awake"), fontSize = 13.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = mirroringProfile.noAudio,
                            onCheckedChange = { mirroringProfile = mirroringProfile.copy(noAudio = it) }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(Localization.t("ui.mute_mirroring"), fontSize = 13.sp)
                    }
                }
            },
            actions = {
                TextButton(onClick = { EditorPageBus.close() }) {
                    Text(Localization.t("common.cancel"), color = TextSecondary())
                }
                TextButton(onClick = {
                    ScrcpySettingsStore.save(mirroringProfile)
                    EditorPageBus.close()
                }) {
                    Text(Localization.t("common.save"), color = MaterialTheme.colorScheme.primary)
                }
            }
        )
    }
}

@Composable
internal fun RemoteEntryRow(
    entry: RemoteEntry,
    selected: Boolean,
    downloading: Boolean,
    onSelect: () -> Unit,
    onDoubleClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            selected -> AccentSoft()
            hovered -> CardHoverColor()
            else -> Color.Transparent
        },
        animationSpec = furSpec(Motion.QUICK_MS),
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
                            // 右键交给外层 Box 的 fileMenu.rightClick 处理：这里若也响应，
                            // 会更新 lastClickTimes 并把锚点冲成行位置，菜单就错位。
                            val isRight = try { event.buttons.isSecondaryPressed } catch (_: Throwable) { false }
                            if (isRight) {
                                event.changes.forEach { it.consume() }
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

/**
 * 服务端 list_dir 输出形如 "[目录] MT2  [11-22 13:14]" / "[文件] a.txt (12KB)  [11-22 13:14]"：
 * 末尾的 [MM-dd HH:mm] 是展示用的修改时间，不属于文件名。若不剥离，点击/右键会把
 * "MT2  [11-22 13:14]" 当路径拼进去，得到不存在的目录——恶性 bug。
 */
internal fun stripRemoteTimeSuffix(raw: String): String =
    raw.replace(Regex("""\s*\[\d{2}-\d{2}\s+\d{2}:\d{2}\]\s*$"""), "").trim()

internal fun parseRemoteEntries(raw: String, basePath: String): List<RemoteEntry> {
    val out = mutableListOf<RemoteEntry>()
    var dir = basePath
    raw.lines().forEach { line ->
        val t = line.trim()
        when {
            t.startsWith("目录：") -> {
                dir = stripRemoteTimeSuffix(t.removePrefix("目录：").trim())
            }
            t.startsWith("[目录]") -> {
                val name = stripRemoteTimeSuffix(t.removePrefix("[目录]").trim())
                if (name.isNotBlank()) out.add(RemoteEntry(name, joinPath(dir, name), true, ""))
            }
            t.startsWith("[文件]") -> {
                val rest = stripRemoteTimeSuffix(t.removePrefix("[文件]").trim())
                // 先剥时间后缀，再解析 "(size)"；顺序不能反，否则 size 正则会吞掉时间戳
                val m = Regex("""^(.+?)\s*\(([^)]+)\)$""").find(rest)
                val name = m?.groupValues?.get(1)?.trim() ?: rest
                val size = m?.groupValues?.get(2)?.trim() ?: ""
                if (name.isNotBlank()) out.add(RemoteEntry(name, joinPath(dir, name), false, size))
            }
        }
    }
    // 目录优先、再按名称排序：截图里目录和文件混排，看起来乱。
    return out.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }
        .thenBy { it.name.lowercase() })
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
