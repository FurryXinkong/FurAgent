package net.xinkong.furagent.ui.pages
import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.data.CrashStore
import net.xinkong.furagent.data.LogEntry
import net.xinkong.furagent.data.TokenStats
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Shadow
import net.xinkong.furagent.shared.ui.Semantic
import net.xinkong.furagent.shared.ui.SemanticLevel
import net.xinkong.furagent.shared.ui.FurLevel
import net.xinkong.furagent.shared.ui.FurFilterBadge
import net.xinkong.furagent.shared.ui.FurFilterChip
import net.xinkong.furagent.shared.ui.FurHintLink
import net.xinkong.furagent.shared.ui.FurInlineNotice
import net.xinkong.furagent.shared.ui.FurLevelBadge
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ui.Type
import net.xinkong.furagent.shared.i18n.Localization
import java.io.File
import java.util.*

/**
 * 日志控制台 —— 整屏页面。
 *
 *  - 新增：级别多选过滤（调试 / 信息 / 警告 / 错误）
 *    点任意 chip 就是 toggle 该级别，默认全部启用。
 *  - 新增：「复制可见」按钮（把当前过滤后可见的日志拼成文本复制到剪贴板）。
 *  - 保留：日期 chip、导出（FileProvider 分享）、刷新、清空、崩溃提示、Token 详情。
 */
@Composable
fun LogConsolePage(
    logs: List<LogEntry>,
    onClear: () -> Unit,
    onClearCrash: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    ApplyBackgroundBlur(true)

    DisposableEffect(Unit) {
        AgentLogger.panelOpen = true
        onDispose { AgentLogger.panelOpen = false }
    }

    val crashSnapshot = remember { CrashStore.load(context) }
    val crashTime = remember { CrashStore.loadTime(context) }
    var showTokenDetail by remember { mutableStateOf(false) }
    // 顶栏 Overflow 菜单展开状态（复制可见 / 导出 / 刷新）。
    var showOverflowMenu by remember { mutableStateOf(false) }

    var selectedDate by rememberSaveable { mutableStateOf<String?>(null) }
    var fileLogs by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    var availableDates by remember { mutableStateOf<List<String>>(emptyList()) }
    var refreshKey by remember { mutableIntStateOf(0) }
    // 体验优化 清空按钮加二次确认，区分实时视图 / 文件视图
    var showClearConfirm by remember { mutableStateOf(false) }
    // 归档文件读取失败时显示内联条（可重试），不弹模态。
    var loadError by remember { mutableStateOf<String?>(null) }

    // 级别多选：默认全部启用

    val allLevels = remember {
        listOf(
            "DEBUG" to net.xinkong.furagent.shared.i18n.Localization.t("ui.debug"),
            "INFO" to net.xinkong.furagent.shared.i18n.Localization.t("ui.info"),
            "WARN" to net.xinkong.furagent.shared.i18n.Localization.t("ui.warning"),
            "ERROR" to net.xinkong.furagent.shared.i18n.Localization.t("ui.error")
        )
    }
    // 默认隐藏 DEBUG：同步请求明细属于调试信息，默认视图聚焦状态变化。
    // 用 rememberSaveable 持久化：切换页面销毁 composition 后筛选条件不丢失。
    val levelsSaver = listSaver<Set<String>, String>(
        save = { it.toList() },
        restore = { it.toSet() }
    )
    var enabledLevels by rememberSaveable(stateSaver = levelsSaver) {
        mutableStateOf(setOf("INFO", "WARN", "ERROR"))
    }

    // 主题明暗只在这里判断一次，badge / chip / 文字链共用。
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val primaryInk = if (isDark) Semantic.DarkPrimaryInk else Semantic.LightPrimaryInk

    LaunchedEffect(refreshKey) {
        availableDates = withContext(Dispatchers.IO) { AgentLogger.listLogDates() }
    }

    LaunchedEffect(selectedDate, refreshKey) {
        if (selectedDate == null) {
            loadError = null
            fileLogs = emptyList()
        } else {
            try {
                fileLogs = withContext(Dispatchers.IO) { AgentLogger.loadFromFile(selectedDate!!) }
                loadError = null
            } catch (e: Exception) {
                fileLogs = emptyList()
                loadError = (e.message ?: Localization.t("ui.load_logs_failed")).take(120)
            }
        }
    }

    val sourceLogs = if (selectedDate == null) logs else fileLogs

    // 按级别过滤（type → 级别归类后再判断）；单次遍历并缓存，切 Chip 不重复扫描。
    val displayLogs = remember(sourceLogs, enabledLevels) {
        sourceLogs.filter { levelOf(it) in enabledLevels }
    }

    // 隐藏计数同样缓存：流式日志下不在 composition 中反复 count。
    val hiddenDebugCount by remember(sourceLogs) {
        derivedStateOf { sourceLogs.count { levelOf(it) == "DEBUG" } }
    }

    // 稳定 key 的倒序列表：新日志到达时已有 item 不重新组合。
    val reversedLogs = remember(displayLogs) { displayLogs.asReversed() }

    // 复制可见日志到剪贴板（拼接在 IO 线程，避免 826 条时卡 UI）
    fun copyVisibleLogs() {
        if (displayLogs.isEmpty()) {
            notifyToast(context, Localization.t("ui.no_visible_logs"))
            return
        }
        val count = displayLogs.size
        if (count > 200) {
            notifyToast(context, Localization.t("ui.copying"))
        }
        scope.launch(Dispatchers.IO) {
            try {
                val fmt = DateFormats.fullMsFormatter()
                // 与桌面端 formatLine 对齐的 canonical 格式：时间 [LEVEL/TYPE] 内容
                val text = displayLogs.joinToString("\n") { e ->
                    "${fmt.format(Date(e.timestamp))} [${levelOf(e)}/${e.type}] ${e.content}"
                }
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                withContext(Dispatchers.Main) {
                    cm.setPrimaryClip(ClipData.newPlainText("furagent_logs", text))
                    notifyToast(context, Localization.t("ui.copied_logs", count))
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    notifyToast(context, Localization.t("ui.copy_failed_detail", e.message ?: ""))
                }
            }
        }
    }

    // 体验优化 清空二次确认
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            properties = androidx.compose.ui.window.DialogProperties(
                dismissOnClickOutside = false, dismissOnBackPress = false
            ),
            shape = RoundedCornerShape(Radius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    if (selectedDate == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_live_logs")
                    else net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_log_file", selectedDate)
                )
            },
            text = {
                Text(
                    if (selectedDate == null) {
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.only_clears_live_logs_held_in_memory_does_not_affect_saved_f")
                    } else {
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_log_file_warning", selectedDate)
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (selectedDate == null) {
                        onClear()
                    } else {
                        AgentLogger.clearFiles()
                        refreshKey++
                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.log_file_cleared"))
                    }
                    showClearConfirm = false
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_clear"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    PocoPageScaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.logs"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_entries_showing_p_tokens_p_p3", sourceLogs.size, displayLogs.size, TokenStats.total),
                onBack = onBack,
                onSubtitleClick = { showTokenDetail = true },
                actions = {
                    CompactDropdownMenu(
                        expanded = showTokenDetail,
                        onDismissRequest = { showTokenDetail = false }
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text("${Localization.t("ui.token_prompt")}: ${TokenStats.prompt}", fontFamily = FontFamily.Monospace, fontSize = Type.BodyS)
                            Spacer(Modifier.height(Spacing.XS))
                            Text("${Localization.t("ui.token_completion")}: ${TokenStats.completion}", fontFamily = FontFamily.Monospace, fontSize = Type.BodyS)
                            Spacer(Modifier.height(Spacing.XS))
                            Text("${Localization.t("ui.token_total")}: ${TokenStats.total}", fontFamily = FontFamily.Monospace, fontSize = Type.BodyS)
                            Spacer(Modifier.height(Spacing.SM))
                            TextButton(onClick = {
                                TokenStats.reset()
                                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.token_reset"))
                                showTokenDetail = false
                            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.reset"), color = MaterialTheme.colorScheme.error) }
                        }
                    }
                    // 复制可见 / 导出 / 刷新收进 Overflow，仅换入口，行为语义不变。
                    IconButton(onClick = { showOverflowMenu = true }) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = Localization.t("ui.more_options"),
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                    CompactDropdownMenu(
                        expanded = showOverflowMenu,
                        onDismissRequest = { showOverflowMenu = false }
                    ) {
                        CompactDropdownMenuItem(
                            text = { Text(Localization.t("ui.copy_visible"), fontSize = Type.Button) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            enabled = displayLogs.isNotEmpty(),
                            onClick = {
                                showOverflowMenu = false
                                copyVisibleLogs()
                            }
                        )
                        CompactDropdownMenuItem(
                            text = { Text(Localization.t("ui.export"), fontSize = Type.Button) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Share,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                showOverflowMenu = false
                                scope.launch { exportLogs(context, selectedDate, displayLogs) }
                            }
                        )
                        CompactDropdownMenuItem(
                            text = { Text(Localization.t("common.refresh"), fontSize = Type.Button) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                showOverflowMenu = false
                                refreshKey++
                            }
                        )
                        CompactDropdownMenuItem(
                            text = {
                                Text(
                                    if (selectedDate == null) Localization.t("common.clear") else Localization.t("ui.clear_files"),
                                    fontSize = Type.Button,
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                showOverflowMenu = false
                                showClearConfirm = true
                            }
                        )
                    }
                }
            )
        },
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

                // ============ FilterBar 行 1：实时 + 历史日期（单选，实时恒为首项） ============
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.LIST_H, vertical = Spacing.XS)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.SM)
                ) {
                    FurFilterChip(
                        label = Localization.t("ui.live"),
                        selected = selectedDate == null,
                        tint = SemanticLevel.of(FurLevel.INFO, isDark).ink,
                        dot = true,
                        onClick = { selectedDate = null }
                    )
                    availableDates.forEach { date ->
                        FurFilterChip(
                            label = date,
                            selected = selectedDate == date,
                            tint = primaryInk,
                            onClick = { selectedDate = date }
                        )
                    }
                    if (availableDates.isEmpty()) {
                        Text(
                            Localization.t("ui.no_history_logs"),
                            fontSize = Type.Caption,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = Spacing.SM)
                        )
                    }
                }

                // ============ FilterBar 行 2：4 档级别多选 + 隐藏计数 + 批量 ============
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.LIST_H, vertical = Spacing.XS)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.SM)
                ) {
                    allLevels.forEach { (key, label) ->
                        val level = FurLevel.of(key)
                        val selected = key in enabledLevels
                        FurFilterChip(
                            label = label,
                            selected = selected,
                            tint = SemanticLevel.of(level, isDark).ink,
                            dot = true,
                            onClick = {
                                enabledLevels = if (selected) enabledLevels - key else enabledLevels + key
                            }
                        )
                    }
                    // 仅当 DEBUG 未选中且有隐藏明细时显示；点击等价于点「调试」Chip。
                    if ("DEBUG" !in enabledLevels && hiddenDebugCount > 0) {
                        FurHintLink(
                            text = Localization.t("ui.hidden_debug_details", hiddenDebugCount),
                            onClick = { enabledLevels = enabledLevels + "DEBUG" }
                        )
                    }
                }

                // ============ 崩溃提示（只在实时视图显示） ============
                if (crashSnapshot != null && selectedDate == null) {
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.padding(horizontal = Spacing.LIST_H)) {
                        val errorInk = if (isDark) SemanticLevel.of(FurLevel.ERROR, true).ink
                                       else SemanticLevel.of(FurLevel.ERROR, false).ink
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(Radius.MD))
                                .background(errorInk.copy(alpha = 0.06f))
                                .padding(Spacing.MD)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FurLevelBadge(level = FurLevel.CRASH, label = Localization.t("ui.crash"))
                                Spacer(Modifier.width(Spacing.SM))
                                Text(
                                    Localization.t("ui.last_crash"),
                                    fontSize = Type.TitleM,
                                    fontWeight = FontWeight.SemiBold,
                                    color = errorInk,
                                    modifier = Modifier.weight(1f)
                                )
                                if (crashTime > 0) {
                                    Text(
                                        DateFormats.formatShortDateTime(crashTime),
                                        fontSize = Type.Caption,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Spacer(Modifier.height(Spacing.SM))
                            SelectionContainer {
                                Text(
                                    crashSnapshot.take(400),
                                    fontSize = Type.Mono,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    lineHeight = Type.LineHeightLog
                                )
                            }
                            Spacer(Modifier.height(Spacing.SM))
                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.SM)) {
                                TextButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                                as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("crash", crashSnapshot))
                                        notifyToast(context, Localization.t("ui.copied"))
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text(Localization.t("common.copy"), fontSize = Type.Button) }
                                TextButton(
                                    onClick = { onClearCrash() },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text(Localization.t("ui.clear_2"), fontSize = Type.Button, color = errorInk)
                                }
                            }
                        }
                    }
                }

                if (loadError != null) {
                    Spacer(Modifier.height(Spacing.SM))
                    FurInlineNotice(
                        message = Localization.t("ui.load_logs_failed") + ": " + loadError.orEmpty(),
                        isError = true,
                        actionText = Localization.t("common.retry"),
                        onAction = { refreshKey++ },
                        modifier = Modifier.padding(horizontal = Spacing.LIST_H)
                    )
                }

                Spacer(Modifier.height(Spacing.SM))

                // ============ 日志列表 ============
                if (displayLogs.isEmpty()) {
                    EmptyLogsState(
                        isEmpty = sourceLogs.isEmpty(),
                        allHidden = sourceLogs.isNotEmpty() && enabledLevels.isEmpty(),
                        isArchive = selectedDate != null,
                        levelCount = enabledLevels.size,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        onShowAll = { enabledLevels = allLevels.map { it.first }.toSet() }
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(horizontal = Spacing.LIST_H),
                        verticalArrangement = Arrangement.spacedBy(Spacing.SM)
                    ) {
                        items(
                            count = reversedLogs.size,
                            key = { index ->
                                val e = reversedLogs[index]
                                "${e.timestamp}|${e.type}|$index"
                            }
                        ) { index ->
                            LogEntryCard(reversedLogs[index])
                        }
                        item { Spacer(Modifier.height(Spacing.XL)) }
                    }
                }
            }
        }
    }
}

// 空状态

@Composable
private fun EmptyLogsState(
    isEmpty: Boolean,
    allHidden: Boolean,
    isArchive: Boolean,
    levelCount: Int,
    modifier: Modifier = Modifier,
    onShowAll: () -> Unit
) {
    // 三类空状态：真的没有日志 / 全级别被隐藏 / 筛选后无匹配。
    val filtered = !isEmpty && !allHidden
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.Terminal,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(48.dp)
                )
            }
            // 仅「筛选后无匹配」显示徽标；全隐藏（N=0）由标题表达语义，不再重复显示。
            if (filtered) {
                Spacer(Modifier.height(Spacing.SM))
                FurFilterBadge(text = Localization.t("ui.filtering_levels", levelCount))
            }
            Spacer(Modifier.height(Spacing.SM))
            Text(
                when {
                    allHidden -> Localization.t("ui.all_levels_hidden")
                    isEmpty && isArchive -> Localization.t("ui.no_logs_for_this_date")
                    isEmpty -> Localization.t("ui.no_logs")
                    else -> Localization.t("ui.no_matching_logs_for_filters")
                },
                fontSize = Type.TitleM,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(Spacing.SM))
            Text(
                when {
                    allHidden -> Localization.t("ui.tap_any_level_button_above_to_show_again")
                    isEmpty && isArchive -> Localization.t("ui.try_another_date")
                    isEmpty -> Localization.t("ui.logs_generated_at_ai_runtime_appear_here_in_real_time")
                    else -> Localization.t("ui.no_matching_logs_for_filters_hint")
                },
                fontSize = Type.BodyS,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (allHidden || filtered) {
                Spacer(Modifier.height(Spacing.LG))
                TextButton(onClick = onShowAll, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(Localization.t("ui.levels_show_all"), fontSize = Type.Button)
                }
            }
        }
    }
}


/** 供页面内小组件读取主题明暗，避免把 isDark 层层传参。 */
@Composable
private fun isDarkFromTheme(): Boolean =
    MaterialTheme.colorScheme.background.luminance() < 0.5f

// 导出（走系统分享）
// 导出（走系统分享）

private suspend fun exportLogs(context: Context, date: String?, logs: List<LogEntry>) {
    try {
        val text = withContext(Dispatchers.IO) {
            // 导出范围 = 传入的当前可见集合（已按级别过滤），与屏幕所见一致。
            val fmt = DateFormats.fullMsFormatter()
            logs.joinToString("\n") { e ->
                "${fmt.format(Date(e.timestamp))} [${levelOf(e)}/${e.type}] ${e.content}"
            }
        }
        if (text.isBlank()) {
            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.no_logs_to_export"))
            return
        }
        val name = if (date != null) "furagent_$date.log"
        else "furagent_live_${System.currentTimeMillis()}.log"
        val uri = withContext(Dispatchers.IO) {
            val tmp = File(context.cacheDir, name)
            tmp.writeText(text, Charsets.UTF_8)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", tmp)
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, net.xinkong.furagent.shared.i18n.Localization.t("ui.furagent_logs"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, net.xinkong.furagent.shared.i18n.Localization.t("ui.export_logs")))
        notifyToast(context, Localization.t("ui.exported_to", name))
    } catch (e: Exception) {
        if (e is CancellationException) {
            currentCoroutineContext().ensureActive()
        }
        notifyToast(context, Localization.t("ui.export_failed_detail", e.message ?: ""))
    }
}

// 日志级别归类

/**
 * 取日志级别：优先使用写入时记录的显式 level，
 * 老日志（level 缺省）再按业务分类兜底，保证历史文件仍可正确过滤。
 */
private fun levelOf(entry: LogEntry): String = when {
    entry.level == "DEBUG" || entry.level == "INFO" ||
        entry.level == "WARN" || entry.level == "ERROR" -> entry.level
    entry.type == "ERR" || entry.type == "ERROR" || entry.type == "CRASH" -> "ERROR"
    entry.type == "WARN" || entry.type == "WARNING" -> "WARN"
    entry.type == "DEBUG" -> "DEBUG"
    else -> "INFO"
}

// 单条日志卡片

@Composable
private fun LogEntryCard(entry: LogEntry) {
    val isDark = isDarkFromTheme()
    // 级别来自显式 level，旧日志按 type 兜底；type 只作次要 tag，不再参与配色。
    val level = FurLevel.fromEntry(entry.level, entry.type)
    val time = remember(entry.timestamp) { DateFormats.formatTime(entry.timestamp) }
    var expanded by remember(entry.timestamp, entry.type, entry.content) { mutableStateOf(false) }
    val shouldCollapse = entry.content.length > 2000

    // 日志是高频列表项：用轻量行 + 分隔线，不再每条套 shadow + 卡片底。
    // ERROR/CRASH 保留一层极淡语义底，让严重问题仍然跳出来。
    val emphasize = level == FurLevel.ERROR || level == FurLevel.CRASH
    val rowBg = if (emphasize) MaterialTheme.colorScheme.error.copy(alpha = 0.05f)
    else androidx.compose.ui.graphics.Color.Transparent

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowBg, RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ItemRadius))
            .padding(horizontal = Spacing.SM, vertical = Spacing.MD)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FurLevelBadge(level = level, label = Localization.t(level.labelKey))
                Spacer(Modifier.width(Spacing.SM))
                Text(
                    time,
                    fontSize = Type.Caption,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                Text(
                    entry.type,
                    fontSize = Type.Caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(Spacing.SM))
            SelectionContainer {
                Text(
                    text = if (shouldCollapse && !expanded) entry.content.take(2000) else entry.content,
                    fontSize = Type.Mono,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = Type.LineHeightLog,
                    maxLines = if (shouldCollapse && !expanded) 3 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (shouldCollapse) {
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        if (expanded) Localization.t("common.collapse")
                        else Localization.t("ui.expand_all_chars", entry.content.length),
                        fontSize = Type.Caption,
                        color = if (isDark) Semantic.DarkPrimaryInk else Semantic.LightPrimaryInk
                    )
                }
            }
        }
    }
}
