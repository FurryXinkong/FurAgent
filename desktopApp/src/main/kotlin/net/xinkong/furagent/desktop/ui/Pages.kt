package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.furAnimateItem
import net.xinkong.furagent.desktop.system.DesktopFileLauncher

import net.xinkong.furagent.desktop.system.DesktopPlatform

import androidx.compose.animation.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.bridge.BridgeServer
import net.xinkong.furagent.desktop.bridge.DesktopNotificationManager
import net.xinkong.furagent.desktop.data.getAllKnownFolders
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.desktop.tools.PhoneTools
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ui.KnowledgeNavItem
import net.xinkong.furagent.shared.ui.KnowledgeNavGroupTitle
import net.xinkong.furagent.shared.EndpointId
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.formatFileSize
import java.io.File

// 定时任务页面 → 已拆到 SchedulesPage.kt

// 状态面板（路径工具正则）

private val RE_MULTI_SLASH = Regex("/+")
private val RE_EMULATED_PATH = Regex("""^/storage/emulated/\d+$""")

// 状态面板

private data class LocalFileEntry(
    val name: String, val path: String,
    val isDirectory: Boolean, val size: Long, val lastModified: Long
)

internal data class RemoteEntry(
    val name: String, val path: String,
    val isDirectory: Boolean, val sizeText: String
)

/** Resolve at call time; a top-level val would freeze the startup language. */
private fun internalStorageLabel(): String =
    net.xinkong.furagent.shared.i18n.Localization.t("ui.internal_storage")

private val INTERNAL_STORAGE_PREFIXES = listOf(
    "/storage/emulated/0",
    "/sdcard"
)

fun displayRemotePath(raw: String, isPhone: Boolean = true): String {
    if (raw.isBlank()) return raw
    var p = raw.replace(RE_MULTI_SLASH, "/")
    if (p.length > 1 && p.endsWith("/")) p = p.dropLast(1)

    if (isPhone && p == "/") return internalStorageLabel()

    for (prefix in INTERNAL_STORAGE_PREFIXES) {
        if (p == prefix) return internalStorageLabel()
        if (p.startsWith("$prefix/")) {
            return internalStorageLabel() + p.substring(prefix.length)
        }
    }

    val m = Regex("""/storage/emulated/\d+""").find(p)
    if (m != null) {
        val head = m.value
        if (p == head) return internalStorageLabel()
        if (p.startsWith("$head/")) {
            return internalStorageLabel() + p.substring(head.length)
        }
    }

    return p
}

fun toRealRemotePath(displayed: String): String {
    val t = displayed.trim()
    if (t.isEmpty()) return t
    val label = internalStorageLabel()
    if (t == label) return "/sdcard"
    if (t.startsWith("$label/")) return "/sdcard" + t.substring(label.length)
    return t
}
fun isInternalStorageRoot(p: String): Boolean {
    val n = p.replace(RE_MULTI_SLASH, "/").trimEnd('/').ifEmpty { "/" }
    if (n == "/") return true
    if (n == "/sdcard") return true
    if (n == "/storage/emulated/0") return true
    if (RE_EMULATED_PATH.matches(n)) return true
    return false
}

fun normalizeRemotePathForBackend(p: String, isPhone: Boolean): String {
    if (!isPhone) return p
    val n = p.replace(RE_MULTI_SLASH, "/")
    if (n == "/") return "/sdcard"
    return n
}

@Composable
fun StatusPage() {
    val scope = rememberCoroutineScope()

    val bridgeStatus by BridgeServer.status.collectAsState()
    val port by BridgeServer.port.collectAsState()
    val clients by BridgeServer.clients.collectAsState()
    val lastError by BridgeServer.lastError.collectAsState()
    val toolCallCount by BridgeServer.toolCallCount.collectAsState()
    val localIp = remember { getLocalIpAddress() }

    val errorType by BridgeServer.errorType.collectAsState()
    val restartCountdown by BridgeServer.restartCountdown.collectAsState()

    val (statusText, statusColor, statusSubtitle) = when (bridgeStatus) {
        BridgeServer.Status.RUNNING -> Triple(net.xinkong.furagent.shared.i18n.Localization.t("ui.service_running"), ResultColor(), null)
        BridgeServer.Status.STARTING -> Triple(net.xinkong.furagent.shared.i18n.Localization.t("ui.starting"), WarningColor(), null)
        BridgeServer.Status.ERROR -> {
            val msg = when (errorType) {
                BridgeServer.ErrorType.PORT_IN_USE -> net.xinkong.furagent.shared.i18n.Localization.t("ui.start_failed_port_in_use")
                BridgeServer.ErrorType.PERMISSION_DENIED -> net.xinkong.furagent.shared.i18n.Localization.t("ui.start_failed_insufficient_permission")
                BridgeServer.ErrorType.ADDRESS_UNAVAILABLE -> net.xinkong.furagent.shared.i18n.Localization.t("ui.start_failed_address_unavailable")
                BridgeServer.ErrorType.UNKNOWN -> {
                    val detail = lastError.take(40)
                    detail.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.start_failed") }
                }
                else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.start_failed")
            }
            val sub = if (restartCountdown > 0)
                net.xinkong.furagent.shared.i18n.Localization.t("ui.restart_countdown", restartCountdown)
            else net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_restart_stopped")
            Triple(msg, ErrorColor(), sub)
        }
        BridgeServer.Status.STOPPED -> Triple(net.xinkong.furagent.shared.i18n.Localization.t("ui.stopped"), TextMuted(), null)
    }

    var localFilesExpanded by rememberSaveable { mutableStateOf(false) }
    var currentPath by rememberSaveable { mutableStateOf(System.getProperty("user.home") ?: ".") }
    var rawEntries by remember { mutableStateOf<List<LocalFileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var searchText by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf("name") }
    var sortAsc by remember { mutableStateOf(true) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var renamingEntry by remember { mutableStateOf<LocalFileEntry?>(null) }
    var deletingEntry by remember { mutableStateOf<LocalFileEntry?>(null) }
    // 内置带行号文本阅读器：文本文件不再一律丢给系统默认程序打开
    var textViewerPath by remember { mutableStateOf<String?>(null) }
    var expandedDeviceId by remember { mutableStateOf<String?>(null) }
    var pendingSendPath by remember { mutableStateOf<String?>(null) }

    val knownFolders = remember { getAllKnownFolders() }
    val roots = remember { File.listRoots().map { it.absolutePath } }
    val quickPaths = remember(knownFolders) {
        listOfNotNull(
            knownFolders["home"]?.let { net.xinkong.furagent.shared.i18n.Localization.t("ui.home") to it },
            knownFolders["desktop"]?.let { net.xinkong.furagent.shared.i18n.Localization.t("ui.desktop") to it },
            knownFolders["downloads"]?.let { net.xinkong.furagent.shared.i18n.Localization.t("ui.download") to it },
            knownFolders["documents"]?.let { net.xinkong.furagent.shared.i18n.Localization.t("ui.documents_2") to it },
            knownFolders["pictures"]?.let { net.xinkong.furagent.shared.i18n.Localization.t("ui.image") to it }
        ).filter { File(it.second).exists() }
    }

    LaunchedEffect(localFilesExpanded, currentPath) {
        if (!localFilesExpanded) return@LaunchedEffect
        loading = true
        error = null
        val result = withContext(Dispatchers.IO) {
            try {
                val dir = File(currentPath)
                if (!dir.exists()) return@withContext Result.failure(Exception(net.xinkong.furagent.shared.i18n.Localization.t("ui.path_does_not_exist")))
                if (!dir.isDirectory) return@withContext Result.failure(Exception(net.xinkong.furagent.shared.i18n.Localization.t("ui.not_a_directory")))
                val files = dir.listFiles() ?: return@withContext Result.success(emptyList())
                Result.success(files.map { f ->
                    LocalFileEntry(
                        name = f.name, path = f.absolutePath,
                        isDirectory = f.isDirectory,
                        size = if (f.isFile) f.length() else 0L,
                        lastModified = f.lastModified()
                    )
                })
            } catch (e: Exception) { Result.failure(e) }
        }
        result.onSuccess { rawEntries = it }.onFailure { error = it.message ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.read_failed") }
        loading = false
    }

    val entries = remember(rawEntries, searchText, sortMode, sortAsc) {
        val filtered = if (searchText.isBlank()) rawEntries
        else rawEntries.filter { it.name.contains(searchText, ignoreCase = true) }
        val comparator = when (sortMode) {
            "size" -> compareBy<LocalFileEntry> { it.size }
            "time" -> compareBy { it.lastModified }
            else -> compareBy { it.name.lowercase() }
        }
        val dirSorted = filtered.sortedWith(
            compareByDescending<LocalFileEntry> { it.isDirectory }.then(comparator)
        )
        if (sortAsc) dirSorted else dirSorted.reversed()
    }

    fun openFile(entry: LocalFileEntry) {
        // 文本类文件用项目内置阅读器（带行号、双端一致、可选中复制）。
        // 二进制 / 未知类型仍交系统默认程序，避免破坏原有行为。
        if (shouldOpenWithTextViewer(entry.path)) {
            textViewerPath = entry.path
            return
        }
        DesktopFileLauncher.open(entry.path).onFailure {
            ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_file_failed", it.message ?: ""))
        }
    }

    fun sendToDevice(clientId: String, path: String) {
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            ToastBus.warn(net.xinkong.furagent.shared.i18n.Localization.t("ui.only_files_can_be_sent_directories_not_supported"))
            return
        }
        scope.launch {
            ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.sending_file", file.name))
            val result = PhoneTools.uploadFileToClient(clientId, file, "")
            if (result.first) ToastBus.info(result.second)
            else ToastBus.error(result.second)
        }
    }

    Column(Modifier.fillMaxSize()) {
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.status_panel"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("status.subtitle")
        )

        Box(Modifier.fillMaxSize().weight(1f)) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    horizontal = Spacing.PAGE_H,
                    vertical = Spacing.PAGE_V,
                ),
                verticalArrangement = Arrangement.spacedBy(Spacing.CARD_GAP)
            ) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.CARD_GAP)) {
                        StatCard(
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.service_status"),
                            value = statusText,
                            valueColor = statusColor,
                            subtitle = statusSubtitle,
                            modifier = Modifier.weight(1f)
                        )
                        StatCard(net.xinkong.furagent.shared.i18n.Localization.t("ui.local_tools"), DesktopTools.TOOLS.size.toString(), AccentColor(),
                            modifier = Modifier.weight(1f))
                        StatCard(net.xinkong.furagent.shared.i18n.Localization.t("status.connected_devices"), clients.size.toString(), AccentColor(),
                            modifier = Modifier.weight(1f))
                        StatCard(net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_call"), toolCallCount.toString(), AccentColor(),
                            modifier = Modifier.weight(1f))
                    }
                }

                if (lastError.isNotBlank()) {
                    item {
                        GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.error"),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = ErrorColor()
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(lastError, fontSize = 12.sp, color = TextPrimary())
                        }
                    }
                }

                if (localIp != null) {
                    item {
                        GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.connection_tip"),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = TextPrimary()
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.make_sure_the_phone_and_pc_are_on_the_same_lan"),
                                fontSize = 12.sp,
                                color = TextSecondary()
                            )
                            Spacer(Modifier.height(10.dp))
                            GlassDivider(color = BorderSubtle())
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                                Column {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.ip_address"), fontSize = 11.sp, color = TextMuted())
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        localIp,
                                        fontSize = 16.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                        color = AccentColor()
                                    )
                                }
                                Column {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.port"), fontSize = 11.sp, color = TextMuted())
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        port.toString(),
                                        fontSize = 16.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                        color = AccentColor()
                                    )
                                }
                                Column {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.pair_code"), fontSize = 11.sp, color = TextMuted())
                                    Spacer(Modifier.height(4.dp))
                                    val code = net.xinkong.furagent.desktop.bridge.HttpFileServer.getPairCode()
                                    Text(
                                        if (code.length == 6) code else "------",
                                        fontSize = 16.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                        color = AccentColor()
                                    )
                                }
                            }
                        }
                    }
                }

                // 直连设备区已移除：手机端有独立的「直连传输」Tab，
                // 状态页再放一份「已知设备」与「已连接设备」重复且空占地方。

                item {
                    Text(
                        "${net.xinkong.furagent.shared.i18n.Localization.t("status.connected_devices")}（${clients.size}）",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextSecondary()
                    )
                }

                if (clients.isEmpty()) {
                    item {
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
                                Spacer(Modifier.height(12.dp))
                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_connected_devices"), fontSize = 13.sp, color = TextSecondary())
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_the_pc_ip_on_the_phone_and_connect"),
                                    fontSize = 11.sp,
                                    color = TextMuted()
                                )
                            }
                        }
                    }
                } else {
                    items(clients, key = { it.id }) { c ->
                        Box(
                            furAnimateItem()
                        ) {
                            DeviceCard(
                                client = c,
                                isExpanded = expandedDeviceId == c.id,
                                onToggleExpand = {
                                    expandedDeviceId = if (expandedDeviceId == c.id) null else c.id
                                },
                                onInfo = { msg -> ToastBus.info(msg) },
                                onMirror = if (c.endpoint == EndpointId.PHONE) { profile ->
                                    scope.launch {
                                        val r = net.xinkong.furagent.desktop.tools.ScrcpyTools.mirrorByClient(c.id, profile = profile)
                                        if (r.success) {
                                            ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.mirror_started", r.output.take(80)))
                                        } else {
                                            ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.mirror_failed", r.output.take(80)))
                                        }
                                    }
                                } else null
                            )
                        }
                    }
                }

                item {
                    NotificationSyncCard()
                }

                item {
                    LocalFilesHeader(
                        expanded = localFilesExpanded,
                        fileCount = if (localFilesExpanded) entries.size else null,
                        onToggle = { localFilesExpanded = !localFilesExpanded }
                    )
                }

                item {
                    Column {
                        AnimatedVisibility(
                            visible = localFilesExpanded,
                            enter = expandVertically(
                                animationSpec = furSpec(Motion.SLOW_MS),
                                expandFrom = Alignment.Top
                            ) + fadeIn(furSpec(Motion.NORMAL_MS)),
                            exit = shrinkVertically(
                                animationSpec = furSpec(Motion.NORMAL_MS),
                                shrinkTowards = Alignment.Top
                            ) + fadeOut(furSpec(Motion.QUICK_MS))
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    roots.take(6).forEach { r ->
                                        val label = r.trimEnd('\\', '/')
                                        GlassChip(label, currentPath == r) { currentPath = r }
                                    }
                                    if (roots.isNotEmpty() && quickPaths.isNotEmpty()) {
                                        Box(Modifier.width(1.dp).height(16.dp).background(BorderColor()))
                                    }
                                    quickPaths.forEach { (label, path) ->
                                        GlassChip(label, currentPath == path) { currentPath = path }
                                    }
                                }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(Modifier.weight(1f)) {
                                        GlassTextField(
                                            currentPath, { currentPath = it },
                                            singleLine = true, monospace = true,
                                            leadingIcon = Icons.Default.Folder
                                        )
                                    }
                                    Box(Modifier.width(200.dp)) {
                                        GlassTextField(
                                            searchText, { searchText = it },
                                            singleLine = true, placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.search_filenames"),
                                            leadingIcon = Icons.Default.Search
                                        )
                                    }
                                    Box {
                                        var sortOpen by remember { mutableStateOf(false) }
                                        SecondaryButton(text = when (sortMode) {
                                            "size" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.by_size"); "time" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.by_time"); else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.by_name")
                                        } + if (sortAsc) " ↑" else " ↓") { sortOpen = true }
                                        CompactContextMenu(
                                            expanded = sortOpen,
                                            onDismiss = { sortOpen = false }
                                        ) {
                                            listOf("name" to net.xinkong.furagent.shared.i18n.Localization.t("ui.by_name"), "size" to net.xinkong.furagent.shared.i18n.Localization.t("ui.by_size"), "time" to net.xinkong.furagent.shared.i18n.Localization.t("ui.by_time")).forEach { (k, l) ->
                                                Item(
                                                    label = l,
                                                    selected = sortMode == k
                                                ) {
                                                    if (sortMode == k) sortAsc = !sortAsc else { sortMode = k; sortAsc = true }
                                                    sortOpen = false
                                                }
                                            }
                                        }
                                    }
                                }
                                if (selectedPaths.isNotEmpty()) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            net.xinkong.furagent.shared.i18n.Localization.t("ui.selected_count", selectedPaths.size),
                                            fontSize = 12.sp,
                                            color = AccentColor(),
                                            modifier = Modifier.weight(1f)
                                        )
                                        SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_path")) {
                                            SafeClipboard.setText(selectedPaths.joinToString("\n"))
                                            ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.copied_paths", selectedPaths.size))
                                        }
                                        DangerButton(text = net.xinkong.furagent.shared.i18n.Localization.t("common.delete")) {
                                            val paths = selectedPaths.toList()
                                            if (paths.isNotEmpty()) {
                                                deletingEntry = LocalFileEntry(
                                                    name = "（${paths.size} 个）",
                                                    path = paths.joinToString("\n"),
                                                    isDirectory = false, size = 0, lastModified = 0
                                                )
                                            }
                                        }
                                        SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.deselect")) { selectedPaths = emptySet() }
                                    }
                                }
                                Box(
                                    Modifier.fillMaxWidth().height(420.dp)
                                        .clip(RoundedCornerShape(Radius.MD))
                                        .background(CardColor())
                                        .border(1.dp, BorderColor(), RoundedCornerShape(Radius.MD))
                                ) {
                                    when {
                                        loading -> Box(
                                            Modifier.fillMaxSize(),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            LoadingBox(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.loading"))
                                        }
                                        error != null -> Column(
                                            Modifier.fillMaxSize().padding(40.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Icon(
                                                Icons.Default.Warning,
                                                contentDescription = null,
                                                tint = ErrorColor(),
                                                modifier = Modifier.size(48.dp)
                                            )
                                            Spacer(Modifier.height(12.dp))
                                            Text(error!!, fontSize = 13.sp, color = ErrorColor())
                                        }
                                        entries.isEmpty() -> Column(
                                            Modifier.fillMaxSize().padding(40.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Icon(
                                                Icons.Default.FolderOpen,
                                                contentDescription = null,
                                                tint = TextMuted(),
                                                modifier = Modifier.size(48.dp)
                                            )
                                            Spacer(Modifier.height(12.dp))
                                            Text(
                                                if (searchText.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.empty_directory") else net.xinkong.furagent.shared.i18n.Localization.t("ui.no_matches_2"),
                                                fontSize = 13.sp,
                                                color = TextSecondary()
                                            )
                                        }
                                        else -> LazyColumn(
                                            Modifier.fillMaxSize(),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            items(entries, key = { it.path }) { entry ->
                                                val fileMenu = rememberContextMenuState()
                                                Box(
                                                    furAnimateItem()
                                                        .then(fileMenu.rightClick(entry.path))
                                                        .then(fileMenu.anchor())
                                                ) {
                                                    val selected = entry.path in selectedPaths
                                                    LocalFileRow(
                                                        entry = entry,
                                                        selected = selected,
                                                        onSelect = {
                                                            selectedPaths = if (selected) selectedPaths - entry.path
                                                            else selectedPaths + entry.path
                                                        },
                                                        onOpen = {
                                                            if (entry.isDirectory) currentPath = entry.path else openFile(entry)
                                                        }
                                                    )
                                                }

                                                CompactContextMenu(
                                                    expanded = fileMenu.expanded,
                                                    onDismiss = { fileMenu.dismiss() },
                                                    offset = fileMenu.position.offset
                                                ) {
                                                    Item(
                                                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.open"),
                                                        icon = Icons.Default.Description
                                                    ) {
                                                        fileMenu.dismiss()
                                                        if (entry.isDirectory) currentPath = entry.path else openFile(entry)
                                                    }
                                                    if (!entry.isDirectory) {
                                                        Item(
                                                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.send_to_device"),
                                                            icon = Icons.Default.Share,
                                                            selected = true
                                                        ) {
                                                            fileMenu.dismiss()
                                                            pendingSendPath = entry.path
                                                        }
                                                    }
                                                    Item(
                                                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_path"),
                                                        icon = Icons.Default.ContentCopy
                                                    ) {
                                                        fileMenu.dismiss()
                                                        SafeClipboard.setText(entry.path)
                                                        ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.copied_to_clipboard", entry.path))
                                                    }
                                                    if (entry.isDirectory) {
                                                        Item(
                                                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_terminal_here"),
                                                            icon = Icons.Default.Terminal
                                                        ) {
                                                            fileMenu.dismiss()
                                                            try {
                                                                val os = DesktopPlatform.nameLower
                                                                val cmd = when {
                                                                    os.contains("win") -> arrayOf("cmd.exe", "/c", "start", "cmd.exe", "/k", "cd", "/d", entry.path)
                                                                    os.contains("mac") -> arrayOf("open", "-a", "Terminal", entry.path)
                                                                    else -> arrayOf("x-terminal-emulator", "--working-directory", entry.path)
                                                                }
                                                                ProcessBuilder(*cmd).start()
                                                            } catch (e: Exception) {
                                                                ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_terminal_failed", e.message ?: ""))
                                                            }
                                                        }
                                                    }
                                                    Item(
                                                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.rename"),
                                                        icon = Icons.Default.Edit
                                                    ) {
                                                        fileMenu.dismiss(); renamingEntry = entry
                                                    }
                                                    Item(
                                                        label = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                                                        icon = Icons.Default.Delete,
                                                        danger = true
                                                    ) {
                                                        fileMenu.dismiss(); deletingEntry = entry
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

                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    renamingEntry?.let { entry ->
        InputDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.rename"), initial = entry.name,
            onDismiss = { renamingEntry = null },
            onConfirm = { newName ->
                try {
                    val oldFile = File(entry.path)
                    val newFile = File(oldFile.parentFile, newName)
                    if (newFile.exists()) {
                        ToastBus.warn(net.xinkong.furagent.shared.i18n.Localization.t("ui.target_exists", newName))
                    } else {
                        val ok = oldFile.renameTo(newFile)
                        if (ok) ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.renamed_to", newName))
                        else ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.rename_failed"))
                    }
                } catch (e: Exception) {
                    ToastBus.error("重命名失败：${e.message}")
                }
                renamingEntry = null
            }
        )
    }

    deletingEntry?.let { entry ->
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
            message = if (entry.path.contains("\n"))
                "确定删除选中的 ${entry.path.split("\n").size} 个文件/文件夹？此操作不可恢复。"
            else "确定删除「${entry.name}」？此操作不可恢复。",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), danger = true,
            onConfirm = {
                try {
                    entry.path.split("\n").forEach { p ->
                        val f = File(p)
                        if (f.exists()) { if (f.isDirectory) f.deleteRecursively() else f.delete() }
                    }
                } catch (_: Exception) { }
                deletingEntry = null
                selectedPaths = emptySet()
            },
            onDismiss = { deletingEntry = null }
        )
    }

    // 选设备是轻量单选，用锚定下拉而非全屏弹窗。
    pendingSendPath?.let { path ->
        val file = File(path)
        Box {
            net.xinkong.furagent.shared.ui.CompactDropdownMenu(
                expanded = true,
                onDismissRequest = { pendingSendPath = null }
            ) {
                Text(
                    "发送到：${file.name}",
                    fontSize = 11.sp, color = TextMuted(),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
                if (clients.isEmpty()) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("status.no_connected"), fontSize = 13.sp, color = TextSecondary(),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                } else {
                    clients.forEach { c ->
                        net.xinkong.furagent.shared.ui.CompactDropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        if (c.endpoint == EndpointId.PHONE) Icons.Default.Smartphone
                                        else Icons.Default.Computer,
                                        contentDescription = null,
                                        tint = AccentColor(),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column {
                                        Text(c.deviceName.ifBlank { c.remote }, fontSize = 13.sp, color = TextPrimary())
                                        Text(c.remote.trimStart('/'), fontSize = 11.sp, color = TextMuted(),
                                            fontFamily = FontFamily.Monospace)
                                    }
                                }
                            },
                            onClick = {
                                sendToDevice(c.id, path)
                                pendingSendPath = null
                            }
                        )
                    }
                }
            }
        }
    }

    textViewerPath?.let { p ->
        TextFileViewerDialog(path = p, onDismiss = { textViewerPath = null })
    }

}

// 通用输入对话框

@Composable
fun InputDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(Radius.SM),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                )
            )
        },
        confirmButton = {
            TextButton(onClick = { if (text.isNotBlank()) onConfirm(text.trim()) }) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.confirm"))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) } }
    )
}

// StatCard

/**
 * 通知同步开关卡片。
 *
 * 单向：手机通知 → 电脑。
 * 开关打开后，手机端每收到一条通知就转发过来，这里用系统托盘气泡弹出。
 */
@Composable
private fun NotificationSyncCard() {
    val enabled by DesktopNotificationManager.phoneToPc.collectAsState()

    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.receive_phone_notifications"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary()
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.pop_up_a_notification_on_the_pc_when_the_phone_receives_a_me"),
                    fontSize = 11.sp,
                    color = TextSecondary()
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = enabled,
                onCheckedChange = { DesktopNotificationManager.setPhoneToPc(it) }
            )
        }
    }
}

@Composable
private fun StatCard(
    label: String,
    value: String,
    valueColor: Color,
    subtitle: String? = null,
    modifier: Modifier = Modifier
) {
    GlassCard(modifier = modifier, padding = PaddingValues(Spacing.CARD_PADDING)) {
        Text(label, fontSize = 11.sp, color = TextMuted())
        Spacer(Modifier.height(8.dp))
        Text(
            value,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 19.sp
        )
        if (subtitle != null) {
            Spacer(Modifier.height(4.dp))
            Text(subtitle, fontSize = 11.sp, color = TextMuted(), maxLines = 1)
        }
    }
}

// 本机文件折叠头

@Composable
private fun LocalFilesHeader(expanded: Boolean, fileCount: Int?, onToggle: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        if (hovered) CardHoverColor() else CardColor(),
        furSpec(Motion.QUICK_MS), label = "localFilesHeaderBg"
    )

    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Radius.MD))
            .background(bg)
            .border(1.dp, BorderColor(), RoundedCornerShape(Radius.MD))
            .clickable(interactionSource = interaction, indication = null, onClick = onToggle)
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Default.FolderOpen,
                contentDescription = null,
                tint = AccentColor(),
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.local_files"),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = TextPrimary()
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (expanded && fileCount != null) "共 $fileCount 项 · 点击折叠"
                    else net.xinkong.furagent.shared.i18n.Localization.t("ui.click_to_expand_and_browse_files_on_the_pc"),
                    fontSize = 11.sp,
                    color = TextMuted()
                )
            }
            val rotation by animateFloatAsState(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = furSpec(Motion.NORMAL_MS),
                label = "localFilesArrow"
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
}

// 本机文件行

@Composable
private fun LocalFileRow(
    entry: LocalFileEntry,
    selected: Boolean,
    onSelect: () -> Unit,
    onOpen: () -> Unit,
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
        label = "localFileRowBg"
    )

    val lastClickTimes = remember { mutableStateMapOf<String, Long>() }

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.XS))
            .background(bg)
            .pointerInput(entry.path) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Press) {
                            val isRight = try { event.buttons.isSecondaryPressed } catch (_: Throwable) { false }
                            val now = System.currentTimeMillis()
                            val last = lastClickTimes[entry.path] ?: 0L
                            if (now - last < 380) {
                                lastClickTimes.remove(entry.path)
                                onOpen()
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
        if (!entry.isDirectory) {
            Text(
                formatFileSize(entry.size),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = TextMuted()
            )
        }
    }
}

