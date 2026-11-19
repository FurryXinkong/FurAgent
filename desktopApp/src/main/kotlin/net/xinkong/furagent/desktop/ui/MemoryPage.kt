package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.core.UiRefreshBus
import net.xinkong.furagent.desktop.data.Memory
import net.xinkong.furagent.desktop.data.MemoryStore
import net.xinkong.furagent.desktop.ui.theme.Radius
import net.xinkong.furagent.desktop.ui.theme.Spacing
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.DateFormats

/**
 * 长期记忆 —— 整屏页面。
 *
 * 每条记忆加 Switch：关闭后不注入 system prompt，但仍留在列表。
 * 新加的记忆默认开启。
 */
@Composable
fun MemoryPage(onOpenSession: (String) -> Unit = {}) {
    var refreshKey by remember { mutableIntStateOf(0) }
    // 进入记忆页时强制重读：会话被删除后，它的旧摘要不该继续挂在列表里。
    LaunchedEffect(Unit) { refreshKey++ }
    // MCP 改记忆后即时刷新
    LaunchedEffect(Unit) {
        UiRefreshBus.events.collect { if (it is UiRefreshBus.RefreshEvent.Memory) refreshKey++ }
    }
    var searchText by remember { mutableStateOf("") }
    var editingMemory by remember { mutableStateOf<Memory?>(null) }
    var pendingDelete by remember { mutableStateOf<Memory?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    // 查看摘要详情
    var detailMemory by remember { mutableStateOf<Memory?>(null) }
    // 页签：all / summary / normal
    var tab by remember { mutableStateOf("all") }
    // 最新在前：Store 保持升序是为 prompt 注入 takeLast 取最新，这里只翻转展示
    val allMemories = remember(refreshKey) { MemoryStore.list().asReversed() }
    val summaryCount = allMemories.count { it.sessionId.isNotBlank() }
    val normalCount = allMemories.size - summaryCount
    val tabFiltered = remember(allMemories, tab) {
        when (tab) {
            "summary" -> allMemories.filter { it.sessionId.isNotBlank() }
            "normal" -> allMemories.filter { it.sessionId.isBlank() }
            else -> allMemories
        }
    }
    val filtered = remember(tabFiltered, searchText) {
        if (searchText.isBlank()) tabFiltered
        else tabFiltered.filter { it.content.contains(searchText, ignoreCase = true) }
    }

    val enabledCount = allMemories.count { it.enabled }

    Column(Modifier.fillMaxSize()) {
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.long_term_memory"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_entries_p_enabled_auto_injected_each_conversation_p2", allMemories.size, enabledCount),
            actions = {
                PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_memory"), icon = Icons.Default.Add) { showAdd = true }
                if (allMemories.isNotEmpty()) {
                    DangerButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_all")) { showClearConfirm = true }
                }
            }
        )

        Column(
            Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = Spacing.PAGE_H,
                    vertical = Spacing.PAGE_V,
                ),
            verticalArrangement = Arrangement.spacedBy(Spacing.ROW_GAP)
        ) {
            // 页签：全部 / 会话摘要 / 普通记忆
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MemoryTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.all"), allMemories.size, tab == "all") { tab = "all" }
                MemoryTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_summary"), summaryCount, tab == "summary") { tab = "summary" }
                MemoryTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.regular_memory"), normalCount, tab == "normal") { tab = "normal" }
            }

            Box(Modifier.width(320.dp)) {
                GlassTextField(
                    searchText,
                    { searchText = it },
                    singleLine = true,
                    placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.search_memory_content"),
                    leadingIcon = Icons.Default.Search
                )
            }

            HintText(
                if (tab == "summary") net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_summaries_are_generated_by_the_summary_model_an")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_saves_automatically_when_you_reveal_your_name_occupation") +
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.turning_off_an_entry_stops_injecting_it_into_context_it_stay")
            )
        }

        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            if (filtered.isEmpty()) {
                EmptyMemoryState(isEmpty = allMemories.isEmpty())
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = Spacing.PAGE_H,
                        vertical = Spacing.PAGE_V,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Spacing.CARD_GAP)
                ) {
                    items(filtered, key = { it.id }) { m ->
                        Box(
                            Modifier.animateItem(
                                fadeInSpec = tween(220),
                                placementSpec = tween(260),
                                fadeOutSpec = tween(160)
                            )
                        ) {
                            MemoryRow(
                                memory = m,
                                onToggleEnabled = { enabled ->
                                    MemoryStore.setEnabled(m.id, enabled)
                                    refreshKey++
                                },
                                onToggleMode = {
                                    val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
                                    val next = if (policy.shouldInject(m.injectMode))
                                        policy.MODE_QUERY else policy.MODE_ALWAYS
                                    MemoryStore.setMode(m.id, next)
                                    refreshKey++
                                },
                                onOpenSession = { onOpenSession(m.sessionId) },
                                onViewDetail = { detailMemory = m },
                                onCopy = {
                                    SafeClipboard.setText(m.content)
                                    ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
                                },
                                onEdit = { editingMemory = m },
                                onDelete = { pendingDelete = m }
                            )
                        }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    editingMemory?.let { m ->
        var draft by remember(m.id) { mutableStateOf(m.content) }
        GlassDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_memory"),
            onDismiss = { editingMemory = null },
            width = 560.dp,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = false,
                        minLines = 4,
                        maxLines = 12
                    )
                    HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.takes_effect_on_the_next_conversation"))
                }
            },
            actions = {
                TextButton(onClick = { editingMemory = null }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancel"), color = TextSecondary())
                }
                TextButton(onClick = {
                    if (draft.isNotBlank()) {
                        MemoryStore.update(m.id, draft.trim())
                        refreshKey++
                    }
                    editingMemory = null
                }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.save"), color = AccentColor(), fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }

    if (showAdd) {
        var draft by remember { mutableStateOf("") }
        GlassDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_memory"),
            onDismiss = { showAdd = false },
            width = 560.dp,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = false,
                        minLines = 4,
                        maxLines = 12,
                        placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_the_user_is_an_android_developer")
                    )
                }
            },
            actions = {
                TextButton(onClick = { showAdd = false }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancel"), color = TextSecondary())
                }
                TextButton(onClick = {
                    if (draft.isNotBlank()) {
                        MemoryStore.add(draft.trim())
                        refreshKey++
                        ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.added"))
                    }
                    showAdd = false
                }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add"), color = AccentColor(), fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }

    pendingDelete?.let { m ->
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_memory"),
            message = "确定删除这条记忆？\n\n${m.content.take(120)}${if (m.content.length > 120) "…" else ""}",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
            danger = true,
            onConfirm = {
                MemoryStore.remove(m.id)
                refreshKey++
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null }
        )
    }

    if (showClearConfirm) {
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_all_memories"),
            message = "将删除 ${allMemories.size} 条记忆，此操作不可恢复。是否继续？",
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.clear"),
            danger = true,
            onConfirm = {
                MemoryStore.clear()
                refreshKey++
                showClearConfirm = false
                ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.cleared"))
            },
            onDismiss = { showClearConfirm = false }
        )
    }

    detailMemory?.let { m ->
        SummaryDetailDialog(memory = m, onDismiss = { detailMemory = null })
    }
}

// 页签（全部 / 会话摘要 / 普通记忆）

@Composable
private fun MemoryTab(label: String, count: Int, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(
        if (selected) AccentColor() else CardStrongColor(),
        tween(140), label = "memoryTabBg"
    )
    Row(
        Modifier.clip(RoundedCornerShape(Radius.SM))
            .background(bg)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label, fontSize = 12.sp,
            color = if (selected) OnAccent() else TextPrimary(),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
        Spacer(Modifier.width(6.dp))
        Text(
            count.toString(), fontSize = 11.sp,
            color = if (selected) OnAccent() else TextMuted(),
            fontFamily = FontFamily.Monospace
        )
    }
}

// 空状态

@Composable
private fun EmptyMemoryState(isEmpty: Boolean) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Default.Psychology,
            contentDescription = null,
            tint = TextMuted(),
            modifier = Modifier.size(56.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(
            if (isEmpty) net.xinkong.furagent.shared.i18n.Localization.t("ui.no_memories_yet") else net.xinkong.furagent.shared.i18n.Localization.t("ui.no_matches_2"),
            fontSize = 15.sp,
            color = TextSecondary()
        )
        if (isEmpty) {
            Spacer(Modifier.height(8.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.tell_ai_in_chat_remember_i_don_t_like_cilantro_and_it_saves"),
                fontSize = 12.sp,
                color = TextMuted()
            )
        }
    }
}

// 记忆行

@Composable
private fun MemoryRow(
    memory: Memory,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleMode: () -> Unit,
    onOpenSession: () -> Unit,
    onViewDetail: () -> Unit,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val time = DateFormats.formatDateTimeNoSec(memory.createdAt)
    val isSummary = memory.sessionId.isNotBlank()

    // 批次 16 UI 统一 卡片渲染收口到 GlassCard，不再手写 Surface + border + shadow。
    // hover 效果通过 GlassCard 的 hoverable 参数保留（原来无条件 hover）。
    // isSummary 时可点击（跳转会话），其他情况传 null。
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        onClick = if (isSummary) onOpenSession else null,
        padding = PaddingValues(
            horizontal = Spacing.LIST_H,
            vertical = Spacing.LIST_V,
        ),
        hoverable = true,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                // 会话摘要徽章
                if (isSummary) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.clip(RoundedCornerShape(Radius.XS))
                                .background(AccentColor().copy(alpha = 0.15f))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_summary"),
                                fontSize = 10.sp,
                                color = AccentColor(),
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.tap_to_open_conversation"), fontSize = 10.sp, color = TextMuted())
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Text(
                    memory.content,
                    fontSize = 13.sp,
                    color = if (memory.enabled) TextPrimary() else TextSecondary(),
                    lineHeight = 19.sp
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "创建于 $time · ID ${memory.id.take(8)}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextMuted()
                    )
                    if (!memory.enabled) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.deactivated"),
                            fontSize = 11.sp,
                            color = TextMuted(),
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        net.xinkong.furagent.shared.memory.MemoryPolicy.label(memory.injectMode),
                        fontSize = 11.sp,
                        color = if (net.xinkong.furagent.shared.memory.MemoryPolicy
                                .shouldInject(memory.injectMode)) AccentColor() else TextMuted(),
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(Modifier.height(2.dp))
                TextButton(onClick = onToggleMode, contentPadding = PaddingValues(0.dp)) {
                    Text(
                        if (net.xinkong.furagent.shared.memory.MemoryPolicy
                                .shouldInject(memory.injectMode))
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.switch_to_query_only_saves_tokens") else net.xinkong.furagent.shared.i18n.Localization.t("ui.switch_to_full_injection"),
                        fontSize = 10.sp
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            Switch(
                checked = memory.enabled,
                onCheckedChange = onToggleEnabled,
                colors = glassSwitchColors()
            )

            Box {
                IconActionButton(
                    Icons.Default.MoreVert,
                    onClick = { menuOpen = true },
                    tint = TextSecondary(),
                    size = 28.dp
                )
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = CardColor()
                ) {
                    DropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy"), fontSize = 12.sp, color = TextPrimary()) },
                        onClick = { menuOpen = false; onCopy() }
                    )
                    if (isSummary) {
                        DropdownMenuItem(
                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.view_summary_details"), fontSize = 12.sp, color = TextPrimary()) },
                            onClick = { menuOpen = false; onViewDetail() }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit"), fontSize = 12.sp, color = TextPrimary()) },
                        onClick = { menuOpen = false; onEdit() }
                    )
                    DropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), fontSize = 12.sp, color = ErrorColor()) },
                        onClick = { menuOpen = false; onDelete() }
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryDetailDialog(memory: Memory, onDismiss: () -> Unit) {
    val detail = remember(memory.id) {
        try { org.json.JSONObject(memory.summaryDetail) } catch (_: Exception) { null }
    }

    GlassDialog(
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.summary_details"),
        onDismiss = onDismiss,
        width = 720.dp,
        content = {
            if (detail == null) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.this_summary_has_no_saved_details_possibly_from_an_older_ver"), fontSize = 13.sp, color = TextSecondary())
            } else {
                Column(
                    Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    DetailSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.summary_result"), listOf(memory.content))
                    DetailSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.frequent_tools"), jsonList(detail, "tools"))
                    DetailSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.files_involved"), jsonList(detail, "paths"))
                    DetailSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.commands_run"), jsonList(detail, "commands"))
                    DetailSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.frequent_words"), jsonList(detail, "words"))
                    DetailSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_fed_to_the_model"), listOf(detail.optString("prompt", "")))
                    DetailSection(net.xinkong.furagent.shared.i18n.Localization.t("ui.raw_model_output"), listOf(detail.optString("raw", "")))
                    Text(
                        "共 ${detail.optInt("messageCount", 0)} 条消息参与统计",
                        fontSize = 11.sp, color = TextMuted()
                    )
                }
            }
        },
        actions = {
            TextButton(onClick = onDismiss) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.close"), color = AccentColor(), fontWeight = FontWeight.SemiBold)
            }
        }
    )
}

private fun jsonList(o: org.json.JSONObject, key: String): List<String> {
    val arr = o.optJSONArray(key) ?: return emptyList()
    return (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { s -> s.isNotBlank() } }
}

@Composable
private fun DetailSection(title: String, items: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = AccentColor())
        if (items.isEmpty()) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.none"), fontSize = 12.sp, color = TextMuted())
        } else {
            items.forEach { item ->
                Box(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.XS))
                        .background(CardStrongColor())
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text(
                        item,
                        fontSize = 12.sp,
                        color = TextPrimary(),
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 18.sp
                    )
                }
            }
        }
    }
}