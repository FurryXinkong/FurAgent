package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.core.UiRefreshBus
import net.xinkong.furagent.desktop.system.openExternalUrl
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.DiaryMarkdownView
import net.xinkong.furagent.shared.util.ComposeMarkdownRenderer
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.DiaryStore
import net.xinkong.furagent.shared.util.MarkdownColors

/** 日记正文的 Markdown 视图：与聊天共用同一个渲染器，避免两套 Markdown 行为漂移。 */
@Composable
private fun DiaryMarkdown(text: String, modifier: Modifier = Modifier) {
    DiaryMarkdownView(
        text = text,
        modifier = modifier,
        onLinkClick = { openExternalUrl(it) }
    )
}

/**
 * 工作日记：按天浏览 + Markdown 预览 + 直接编辑（即时保存）。
 *
 * 左侧日期列表支持关键词过滤（只留有命中的天），右侧默认渲染 Markdown；
 * 想改原文时点「编辑」切回原来的即时保存编辑框。搜索状态下强制预览，
 * 避免用户以为自己改的是过滤后的片段。
 */
@Composable
fun DiaryPage() {
    val root = remember { DesktopPaths.dataDir() }
    val today = remember { DateFormats.formatDate() }

    var refreshKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        UiRefreshBus.events.collect { if (it is UiRefreshBus.RefreshEvent.Diary) refreshKey++ }
    }
    // 首次/刷新加载挪到 IO 线程：listDays 最多读 365 个文件 + 两条正则，
    // 放在 remember（composition / UI 线程）会直接卡住开页。
    var days by remember { mutableStateOf(emptyList<DiaryStore.DiaryDay>()) }
    LaunchedEffect(refreshKey, root) {
        days = withContext(Dispatchers.IO) {
            DiaryStore.listDays(root, 365)
        }
    }
    var selected by remember { mutableStateOf(days.firstOrNull()?.date ?: today) }
    var text by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf(true) }

    // 搜索词防抖：逐字符对最多 365 篇日记做 stat + 全文匹配会卡住输入框
    var debouncedQuery by remember { mutableStateOf("") }
    LaunchedEffect(query) {
        if (query.isBlank()) debouncedQuery = ""
        else {
            kotlinx.coroutines.delay(250)
            debouncedQuery = query
        }
    }
    var visibleDays by remember { mutableStateOf(days) }
    LaunchedEffect(days, debouncedQuery) {
        visibleDays = withContext(Dispatchers.IO) {
            if (debouncedQuery.isBlank()) days
            else days.filter { DiaryStore.raw(root, it.date).contains(debouncedQuery, ignoreCase = true) }
        }
    }
    // 编辑即时反馈、落盘防抖：每个字符触发一次全文件 writeText + rename 会直接掉帧。
    var pendingSave by remember { mutableStateOf<String?>(null) }
    val renderPreview = preview || query.isNotBlank()
    var shown by remember { mutableStateOf("") }
    LaunchedEffect(text, debouncedQuery, selected, renderPreview) {
        shown = withContext(Dispatchers.IO) {
            if (debouncedQuery.isBlank() || !renderPreview) text
            else DiaryStore.read(root, selected, keyword = debouncedQuery, days = 1, maxChars = 200_000)
        }
    }

    LaunchedEffect(selected, refreshKey) {
        text = withContext(Dispatchers.IO) { DiaryStore.raw(root, selected) }
        pendingSave = null
        status = ""
    }
    LaunchedEffect(visibleDays, selected) {
        if (visibleDays.isNotEmpty() && visibleDays.none { it.date == selected }) {
            selected = visibleDays.first().date
        }
    }

    fun saveEdited(next: String) {
        text = next
        pendingSave = next
    }
    LaunchedEffect(pendingSave, selected) {
        val snapshot = pendingSave ?: return@LaunchedEffect
        val day = selected
        kotlinx.coroutines.delay(350)
        // 等待期间切换了日期：旧正文绝不能写到新日期的文件里
        if (pendingSave != snapshot || selected != day) return@LaunchedEffect
        status = withContext(Dispatchers.IO) {
            try {
                DiaryStore.overwrite(root, day, snapshot)
                Localization.t("ui.diary_saved", DateFormats.formatTime())
            } catch (e: Exception) {
                Localization.t("ui.diary_save_failed", e.message ?: Localization.t("common.unknown_error"))
            }
        }
        pendingSave = null
    }

    // 内容级入场动画：从其他页/抽屉切到日记时，页内 tab 的 AnimatedContent
    // 因 initialState == targetState 不会播放，这里给内容本身补一段淡入 + 轻微上浮，
    // 复用共享 Motion.contentReveal()（此前定义了却没人调用）。
    androidx.compose.animation.AnimatedVisibility(
        visible = true,
        enter = androidx.compose.animation.fadeIn(
            net.xinkong.furagent.shared.ui.Motion.contentReveal()
        ) + androidx.compose.animation.slideInVertically(
            net.xinkong.furagent.shared.ui.Motion.contentReveal()
        ) { it / 12 }
    ) {
    Column(Modifier.fillMaxSize()) {
        PageTitleBar(
            title = Localization.t("ui.work_diary"),
            subtitle = status.ifBlank { Localization.t("ui.archived_saved_days", days.size) },
            actions = {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.width(180.dp),
                    label = { Text(Localization.t("common.search"), fontSize = 11.sp) }
                )
                TextButton(onClick = {
                    if (renderPreview) {
                        query = ""
                        preview = false
                    } else {
                        preview = true
                    }
                }) {
                    Text(Localization.t(if (renderPreview) "common.edit" else "ui.preview"))
                }
                SecondaryButton(text = Localization.t("ui.today"), icon = Icons.Default.Add) {
                    selected = today
                    query = ""
                    if (DiaryStore.raw(root, today).isBlank()) {
                        DiaryStore.overwrite(root, today, "# $today ${Localization.t("ui.work_diary")}\n\n")
                    }
                    refreshKey++
                }
            }
        )

        Row(
            Modifier.fillMaxSize().padding(
                horizontal = net.xinkong.furagent.shared.ui.Spacing.PAGE_H,
                vertical = net.xinkong.furagent.shared.ui.Spacing.PAGE_V
            )
        ) {
            ScrollableLazyColumn(Modifier.widthIn(min = 120.dp, max = 180.dp).fillMaxHeight()) {
                items(visibleDays, key = { it.date }) { d ->
                    TextButton(
                        onClick = { selected = d.date },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "${d.date} (${d.entries})",
                            fontSize = 12.sp,
                            color = if (d.date == selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                if (visibleDays.isEmpty()) {
                    item {
                        Text(
                            if (query.isBlank()) "${Localization.t("ui.diary_empty")}\n${Localization.t("ui.ai_auto_writes_a_diary_entry_after_each_task_tap_today_at_to")}"
                            else Localization.t("ui.diary_no_match"),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.width(12.dp))

            if (renderPreview) {
                if (shown.isBlank()) {
                    Text(
                        if (query.isBlank()) Localization.t("ui.diary_empty") else Localization.t("ui.diary_no_match"),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).fillMaxHeight().padding(12.dp)
                    )
                } else {
                    ScrollableColumn(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(12.dp)
                    ) {
                        DiaryMarkdown(text = shown)
                    }
                }
            } else {
                OutlinedTextField(
                    value = text,
                    onValueChange = { saveEdited(it) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = { Text("$selected · ${DiaryStore.fileOf(root, selected).name}") },
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                )
            }
        }
    }
    }
}
