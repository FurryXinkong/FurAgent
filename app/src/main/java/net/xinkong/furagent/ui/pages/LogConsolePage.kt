package net.xinkong.furagent.ui.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import net.xinkong.furagent.ui.theme.AppRadius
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

    var selectedDate by remember { mutableStateOf<String?>(null) }
    var fileLogs by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    var availableDates by remember { mutableStateOf<List<String>>(emptyList()) }
    var refreshKey by remember { mutableIntStateOf(0) }
    // 体验优化 清空按钮加二次确认，区分实时视图 / 文件视图
    var showClearConfirm by remember { mutableStateOf(false) }

    // 级别多选：默认全部启用

    val allLevels = remember {
        listOf(
            "DEBUG" to net.xinkong.furagent.shared.i18n.Localization.t("ui.debug"),
            "INFO" to net.xinkong.furagent.shared.i18n.Localization.t("ui.info"),
            "WARN" to net.xinkong.furagent.shared.i18n.Localization.t("ui.warning"),
            "ERROR" to net.xinkong.furagent.shared.i18n.Localization.t("ui.error")
        )
    }
    var enabledLevels by remember { mutableStateOf(allLevels.map { it.first }.toSet()) }

    LaunchedEffect(refreshKey) {
        availableDates = AgentLogger.listLogDates()
    }

    LaunchedEffect(selectedDate, refreshKey) {
        fileLogs = if (selectedDate != null) AgentLogger.loadFromFile(selectedDate!!) else emptyList()
    }

    val sourceLogs = if (selectedDate == null) logs else fileLogs

    // 按级别过滤（type → 级别归类后再判断）
    val displayLogs = remember(sourceLogs, enabledLevels) {
        sourceLogs.filter { levelOf(it.type) in enabledLevels }
    }

    // 复制可见日志到剪贴板
    fun copyVisibleLogs() {
        try {
            if (displayLogs.isEmpty()) {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.no_visible_logs"))
                return
            }
            val fmt = DateFormats.fullMsFormatter()
            val text = displayLogs.joinToString("\n") { e ->
                "${fmt.format(Date(e.timestamp))} [${e.type}] ${e.content}"
            }
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("furagent_logs", text))
            notifyToast(context, "已复制 ${displayLogs.size} 条日志")
        } catch (e: Exception) {
            notifyToast(context, "复制失败：${e.message}")
        }
    }

    // 体验优化 清空二次确认
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            properties = androidx.compose.ui.window.DialogProperties(
                dismissOnClickOutside = false, dismissOnBackPress = false
            ),
            shape = RoundedCornerShape(AppRadius.DIALOG),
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

    Scaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.logs"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_entries_showing_p_tokens_p_p3", sourceLogs.size, displayLogs.size, TokenStats.total),
                onBack = onBack,
                subtitleColor = MaterialTheme.colorScheme.primary,
                onSubtitleClick = { showTokenDetail = true },
                actions = {
                    DropdownMenu(
                        expanded = showTokenDetail,
                        onDismissRequest = { showTokenDetail = false }
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text("Prompt：${TokenStats.prompt}", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            Spacer(Modifier.height(6.dp))
                            Text("Completion：${TokenStats.completion}", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            Spacer(Modifier.height(6.dp))
                            Text("Total ≈ ${TokenStats.total}", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = {
                                TokenStats.reset()
                                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.token_reset"))
                                showTokenDetail = false
                            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.reset"), color = MaterialTheme.colorScheme.error) }
                        }
                    }
                    TextButton(onClick = { showClearConfirm = true }) {
                        Text(
                            if (selectedDate == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.clear") else net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_files"),
                            color = MaterialTheme.colorScheme.error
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

                // ============ 日期 chip 行 ============
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ChipSurface(net.xinkong.furagent.shared.i18n.Localization.t("ui.live"), selectedDate == null) { selectedDate = null }
                    availableDates.forEach { date ->
                        Spacer(Modifier.width(6.dp))
                        ChipSurface(date, selectedDate == date) { selectedDate = date }
                    }
                    if (availableDates.isEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.no_history_logs"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // 级别多选行 ============
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    allLevels.forEach { (key, label) ->
                        ChipSurface(
                            label,
                            key in enabledLevels
                        ) {
                            enabledLevels = if (key in enabledLevels) {
                                enabledLevels - key
                            } else {
                                enabledLevels + key
                            }
                        }
                    }

                    Spacer(Modifier.width(4.dp))

                    InlineTextButton(
                        text = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_all"),
                        enabled = enabledLevels.size < allLevels.size
                    ) {
                        enabledLevels = allLevels.map { it.first }.toSet()
                    }
                    InlineTextButton(
                        text = net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_selection"),
                        enabled = enabledLevels.isNotEmpty()
                    ) {
                        enabledLevels = emptySet()
                    }
                }

                // ============ 操作行：复制可见 / 导出 / 刷新 ============
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 复制可见
                    OutlinedButton(
                        onClick = { copyVisibleLogs() },
                        shape = RoundedCornerShape(AppRadius.SM),
                        enabled = displayLogs.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_visible"), maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { scope.launch { exportLogs(context, selectedDate, displayLogs) } },
                        shape = RoundedCornerShape(AppRadius.SM),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Share, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export"), maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { refreshKey++ },
                        shape = RoundedCornerShape(AppRadius.SM),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh"), maxLines = 1)
                    }
                }

                // ============ 崩溃提示（只在实时视图显示） ============
                if (crashSnapshot != null && selectedDate == null) {
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.padding(horizontal = 16.dp)) {
                        PocoCard {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.last_crash"),
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (crashTime > 0) {
                                        Text(
                                            DateFormats.formatShortDateTime(crashTime),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                SelectionContainer {
                                    Text(
                                        crashSnapshot.take(400),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                                as ClipboardManager
                                        cm.setPrimaryClip(
                                            ClipData.newPlainText("crash", crashSnapshot)
                                        )
                                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
                                    }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.copy")) }
                                    TextButton(onClick = { onClearCrash() }) {
                                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_2"), color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                // ============ 日志列表 ============
                if (displayLogs.isEmpty()) {
                    EmptyLogsState(
                        isEmpty = sourceLogs.isEmpty(),
                        allHidden = sourceLogs.isNotEmpty() && enabledLevels.isEmpty(),
                        modifier = Modifier.fillMaxWidth().weight(1f)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(displayLogs.asReversed()) { entry ->
                            LogEntryCard(entry)
                        }
                        item { Spacer(Modifier.height(24.dp)) }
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
    allHidden: Boolean = false,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Default.Terminal,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(56.dp)
            )
            Spacer(Modifier.height(16.dp))
            Text(
                when {
                    allHidden -> net.xinkong.furagent.shared.i18n.Localization.t("ui.all_levels_hidden")
                    isEmpty -> net.xinkong.furagent.shared.i18n.Localization.t("ui.no_logs")
                    else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.no_logs_for_this_date")
                },
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    allHidden -> net.xinkong.furagent.shared.i18n.Localization.t("ui.tap_any_level_button_above_to_show_again")
                    isEmpty -> net.xinkong.furagent.shared.i18n.Localization.t("ui.logs_generated_at_ai_runtime_appear_here_in_real_time")
                    else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.try_another_date")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

// 日期 / 级别 chip —— 统一复用公共 ChipSurface（ChatUI.kt），不再本地手搓

@Composable
private fun InlineTextButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(AppRadius.TINY))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text,
            fontSize = 11.sp,
            color = if (enabled) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            fontWeight = FontWeight.Medium
        )
    }
}

// 导出（走系统分享）

private suspend fun exportLogs(context: Context, date: String?, logs: List<LogEntry>) {
    try {
        val text = withContext(Dispatchers.IO) {
            if (date != null) {
                AgentLogger.logFileFor(date)?.readText(Charsets.UTF_8) ?: ""
            } else {
                val fmt = DateFormats.fullMsFormatter()
                logs.joinToString("\n") { "${fmt.format(Date(it.timestamp))} [${it.type}] ${it.content}" }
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
    } catch (e: Exception) {
        if (e is CancellationException) {
            currentCoroutineContext().ensureActive()
        }
        notifyToast(context, "导出失败：${e.message}")
    }
}

// 日志级别归类

/**
 * 把 LogEntry.type（业务分类）归类到 4 个级别之一。
 *
 * 背景：type 是自由字符串，实际用到的有
 *   DEBUG / INFO / WARN / ERR / CRASH / USER / REQUEST / RESPONSE /
 *   TOOL / RESULT / SEARCH / SHELL / BRIDGE ...
 * 而级别过滤只关心「调试 / 信息 / 警告 / 错误」四档。
 *
 * 归类规则：
 *   - ERR / ERROR / CRASH  → ERROR
 *   - WARN / WARNING       → WARN
 *   - DEBUG                → DEBUG
 *   - 其余（INFO / USER / TOOL / RESULT / REQUEST / RESPONSE /
 *     SEARCH / SHELL / BRIDGE / 未知）→ INFO
 *
 * 未知 type 归到 INFO（而不是丢弃），保证「默认全选时一条不漏」。
 */
private fun levelOf(type: String): String = when (type) {
    "ERR", "ERROR", "CRASH" -> "ERROR"
    "WARN", "WARNING" -> "WARN"
    "DEBUG" -> "DEBUG"
    else -> "INFO"
}

// 单条日志卡片

@Composable
private fun LogEntryCard(entry: LogEntry) {
    val (badgeColor, badgeText) = when (entry.type) {
        "CRASH" -> MaterialTheme.colorScheme.error to net.xinkong.furagent.shared.i18n.Localization.t("ui.crash")
        "ERR" -> MaterialTheme.colorScheme.error to net.xinkong.furagent.shared.i18n.Localization.t("ui.error")
        "WARN" -> WarningColor() to net.xinkong.furagent.shared.i18n.Localization.t("ui.warning")
        "DEBUG" -> MaterialTheme.colorScheme.onSurfaceVariant to net.xinkong.furagent.shared.i18n.Localization.t("ui.debug")
        "INFO" -> SuccessColor() to net.xinkong.furagent.shared.i18n.Localization.t("ui.info")
        "USER" -> MaterialTheme.colorScheme.primary to net.xinkong.furagent.shared.i18n.Localization.t("ui.user")
        "REQUEST" -> MaterialTheme.colorScheme.tertiary to net.xinkong.furagent.shared.i18n.Localization.t("ui.request")
        "RESPONSE" -> MaterialTheme.colorScheme.secondary to net.xinkong.furagent.shared.i18n.Localization.t("ui.response")
        "TOOL" -> MaterialTheme.colorScheme.secondary to net.xinkong.furagent.shared.i18n.Localization.t("ui.tools")
        "RESULT" -> MaterialTheme.colorScheme.primary to net.xinkong.furagent.shared.i18n.Localization.t("ui.result_2")
        "SEARCH" -> MaterialTheme.colorScheme.tertiary to net.xinkong.furagent.shared.i18n.Localization.t("ui.search")
        "SHELL" -> MaterialTheme.colorScheme.tertiary to net.xinkong.furagent.shared.i18n.Localization.t("ui.command")
        "BRIDGE" -> MaterialTheme.colorScheme.secondary to net.xinkong.furagent.shared.i18n.Localization.t("ui.bridge")
        else -> MaterialTheme.colorScheme.outline to net.xinkong.furagent.shared.i18n.Localization.t("drawer.system")
    }
    val time = DateFormats.formatTime(entry.timestamp)

    PocoCard {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = badgeColor.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(AppRadius.XS)
                ) {
                    Text(
                        badgeText,
                        color = badgeColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    time,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
            // 体验优化 超长日志折叠：默认只显示前 2000 字符，避免 UI 卡顿
            var expanded by remember(entry.timestamp, entry.type) { mutableStateOf(false) }
            if (entry.content.length > 2000) {
                SelectionContainer {
                    Text(
                        if (expanded) entry.content else entry.content.take(2000),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        lineHeight = 19.sp
                    )
                }
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                ) {
                    Text(
                        if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else "展开全部（共 ${entry.content.length} 字符）",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            } else {
                SelectionContainer {
                    Text(
                        entry.content,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        lineHeight = 19.sp
                    )
                }
            }
        }
    }
}