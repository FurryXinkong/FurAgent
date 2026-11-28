package net.xinkong.furagent.ui.pages

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.openUrlSafely
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.FeatureTab
import net.xinkong.furagent.shared.ui.DiaryMarkdownView
import net.xinkong.furagent.shared.util.ComposeMarkdownRenderer
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.DiaryStore
import net.xinkong.furagent.shared.util.MarkdownColors
import net.xinkong.furagent.ui.PocoEmptyState
import net.xinkong.furagent.ui.PocoPageTopBar
import net.xinkong.furagent.ui.glassPageBg

/** 日记正文的 Markdown 视图：与聊天共用同一个渲染器。 */
@Composable
private fun DiaryMarkdown(text: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    DiaryMarkdownView(
        text = text,
        modifier = modifier,
        onLinkClick = { url -> openUrlSafely(context, url, "link") }
    )
}

/**
 * 工作日记：按天浏览 + Markdown 预览 + 直接编辑。
 *
 * 搜索按关键词过滤日期与 ## 段落；编辑仍是即时保存，没有保存按钮，
 * 避免用户改完忘记点保存导致 AI 写的内容或手工订正丢失。
 */
@Composable
fun DiaryPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val root = remember { context.filesDir }
    val today = remember { DateFormats.formatDate() }

    var refreshKey by remember { mutableIntStateOf(0) }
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

    // 内容级入场动画：从其他页切到日记时，页内 tab 的 AnimatedContent
    // 因 initialState == targetState 不会播放，这里给整页补一段淡入 + 轻微上浮，
    // 复用共享 Motion.contentReveal()。
    androidx.compose.animation.AnimatedVisibility(
        visible = true,
        enter = androidx.compose.animation.fadeIn(
            net.xinkong.furagent.shared.ui.Motion.contentReveal()
        ) + androidx.compose.animation.slideInVertically(
            net.xinkong.furagent.shared.ui.Motion.contentReveal()
        ) { it / 12 }
    ) {
    Scaffold(
        // 不透明页面背景：默认 background 深色近黑，会与外层 surface 形成黑边。
        containerColor = glassPageBg(),
        topBar = {
            PocoPageTopBar(
                title = Localization.t("ui.work_diary"),
                subtitle = status.ifBlank { Localization.t("ui.archived_by_day_edits_saved_instantly") },
                onBack = onBack,
                actions = {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        modifier = Modifier.width(110.dp),
                        label = { Text(Localization.t("common.search"), fontSize = 10.sp) }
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
                    TextButton(onClick = {
                        selected = today
                        query = ""
                        if (DiaryStore.raw(root, today).isBlank()) {
                            DiaryStore.overwrite(root, today, "# $today ${Localization.t("ui.work_diary")}\n\n")
                        }
                        refreshKey++
                    }) { Text(Localization.t("ui.today")) }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            if (days.isEmpty()) {
                PocoEmptyState(
                    icon = Icons.Default.Description,
                    title = Localization.t("ui.no_diary_entries_yet"),
                    subtitle = Localization.t("ui.ai_auto_writes_a_diary_entry_after_each_task_tap_today_at_to"),
                    modifier = Modifier.weight(1f)
                )
            } else {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(visibleDays, key = { it.date }) { d ->
                        FeatureTab(
                            label = d.date,
                            selected = d.date == selected,
                            accent = MaterialTheme.colorScheme.primary,
                            unselectedBorder = MaterialTheme.colorScheme.outline,
                            unselectedText = MaterialTheme.colorScheme.onSurfaceVariant
                        ) { selected = d.date }
                    }
                    if (visibleDays.isEmpty()) {
                        item {
                            Text(
                                Localization.t("ui.diary_no_match"),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 12.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (renderPreview) {
                    if (shown.isBlank()) {
                        Text(
                            if (query.isBlank()) Localization.t("ui.diary_empty") else Localization.t("ui.diary_no_match"),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp)
                        )
                    } else {
                        DiaryMarkdown(
                            text = shown,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { saveEdited(it) },
                        modifier = Modifier.fillMaxSize(),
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
}
