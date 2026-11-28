package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.ui.furAnimateItem
import net.xinkong.furagent.shared.ui.furDurationSpec
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem
import net.xinkong.furagent.shared.ui.contextMenuAnchor

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.draganddrop.awtTransferable
import net.xinkong.furagent.desktop.wake.WakeEngine
import net.xinkong.furagent.shared.data.SessionMeta
import net.xinkong.furagent.shared.data.ConversationGroup
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.InlineEditorCard
import net.xinkong.furagent.shared.ui.InlineEditorColors
import net.xinkong.furagent.shared.ui.KnowledgeNavGroupTitle
import net.xinkong.furagent.shared.ui.Radius

// 页面枚举

// 顺序决定侧边栏导航显示顺序（MEMORY 到 LOGS 是主功能区，SETTINGS 固定底部）。
// CHAT 是主界面，不在侧边栏展示，但保留枚举值作为路由标识。

enum class AppPage {
    CHAT, MEMORY, DIARY, KNOWLEDGE, FEATURES, HISTORY, SCHEDULES, STATUS, LOGS, SETTINGS;

    /** 侧边栏显示名，走 i18n 随语言切换。 */
    val label: String
        get() = net.xinkong.furagent.shared.i18n.Localization.t(
            when (this) {
                CHAT -> "ui.chat"
                MEMORY -> "ui.long_term_memory"
                DIARY -> "ui.work_diary"
                KNOWLEDGE -> "ui.knowledge_base"
                FEATURES -> "ui.features"
                HISTORY -> "ui.edit_history"
                SCHEDULES -> "ui.scheduled_tasks"
                STATUS -> "ui.status_panel"
                LOGS -> "ui.logs"
                SETTINGS -> "common.settings"
            }
        )
}

/** 侧边栏所有动画统一时长，避免各部件不同步 */
private val SIDEBAR_ANIM_SPEC = tween<androidx.compose.ui.unit.Dp>(Motion.SLOW_MS)

/** 侧边栏项统一圆角 */
private val ITEM_SHAPE = RoundedCornerShape(Radius.SM)

// 侧边栏

// 色板约定
//   SidebarBg()          —— 侧边栏整体底色（半透明，透出背景渐变）
//   SidebarItemActive()  —— 选中项底色
//   SidebarItemHover()   —— hover 项底色
//   AccentColor()        —— 选中项图标 / 文字
//   TextPrimary()        —— 未选中项文字
//   TextSecondary()      —— 未选中项图标
//   CardColor()          —— 下拉菜单容器色

// 圆角约定
//   所有侧边栏项统一 10dp，靠两侧 padding 14~12dp 留白，视觉对齐。

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Sidebar(
    expanded: Boolean,
    currentPage: AppPage,
    sessions: List<SessionMeta>,
    currentSessionId: String?,
    runningSessions: Set<String> = emptySet(),
    onToggleExpand: () -> Unit,
    onNavigate: (AppPage) -> Unit,
    onNewChat: () -> Unit,
    onSelectSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onRenameSession: (String, String) -> Unit,
    onExportSession: (String, Boolean) -> Unit,
    onDuplicateSession: (String) -> Unit,
    onImportSession: () -> Unit,
    onClearAllSessions: () -> Unit,
    sortMode: Int = 0,
    onSortModeChange: (Int) -> Unit = {},
    // 全量会话（含子会话）：仅用于父会话展开显示子代理，历史主列表仍只传根会话。
    allSessions: List<SessionMeta> = emptyList(),
    onTogglePin: (String, Boolean) -> Unit = { _, _ -> },
    // ---- 分组作用域 ----
    groups: List<net.xinkong.furagent.shared.data.ConversationGroup> = emptyList(),
    onNewGroup: (String) -> Unit = {},
    onRenameGroup: (ConversationGroup, String) -> Unit = { _, _ -> },
    onDeleteGroup: (ConversationGroup) -> Unit = {},
    onNewChatInGroup: (String) -> Unit = {},
    onMoveSession: (String, String) -> Unit = { _, _ -> },
    onConfigureGroupKnowledge: (ConversationGroup) -> Unit = {},
    onConfigureGroupMemory: (ConversationGroup) -> Unit = {},
    onBatchMoveSessions: (List<String>, String) -> Unit = { _, _ -> },
    onBatchDeleteSessions: (List<String>) -> Unit = {},
    onBatchExportSessions: (List<String>) -> Unit = {}
) {
    // 子会话按母会话分组：子会话不单列在历史里，只在展开母会话时显示。
    val childrenByParent = remember(allSessions) { allSessions.filter { it.parentId != null }.groupBy { it.parentId!! } }
    val expandedParents = remember { mutableStateMapOf<String, Boolean>() }

    // 重命名和批量操作都收敛在侧边栏内部完成，不再弹模态对话框。
    var inlineSessionRenameId by remember { mutableStateOf<String?>(null) }
    var inlineGroupRenameId by remember { mutableStateOf<String?>(null) }
    var creatingGroup by remember { mutableStateOf(false) }
    var batchMode by remember { mutableStateOf(false) }
    val selectedSessionIds = remember { mutableStateSetOf<String>() }

    // 主对话（作息唤醒唯一写回的那个会话）：菜单里一键设置，当前绑定的那条打勾。
    // 不再用 remember 快照：设置页、AI 工具、MCP 改绑后侧栏也必须跟着变。
    var primaryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            primaryTick++
        }
    }
    val primarySessionId = remember(primaryTick) { WakeEngine.schedule().primarySessionId }
    fun togglePrimary(id: String) {
        if (primarySessionId == id) {
            WakeEngine.unbindSession()
            primaryTick++
            ToastBus.info("已取消主对话")
        } else {
            WakeEngine.bindSession(id)
            primaryTick++
            ToastBus.info("已设为主对话：作息唤醒会写回这个会话")
        }
    }

    val width by animateDpAsState(
        targetValue = if (expanded) 240.dp else 60.dp,
        animationSpec = SIDEBAR_ANIM_SPEC,
        label = "sidebarWidth"
    )
    val horizontalPadding by animateDpAsState(
        targetValue = if (expanded) 10.dp else 6.dp,
        animationSpec = SIDEBAR_ANIM_SPEC,
        label = "sidebarPadding"
    )

    Column(
        Modifier
            .fillMaxHeight()
            .width(width)
            .background(SidebarBg())
            .padding(horizontal = horizontalPadding, vertical = 10.dp)
    ) {
        // ============ 顶部：折叠按钮 + 品牌名 ============
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SidebarToggleButton(expanded = expanded, onClick = onToggleExpand)
            // 品牌名不做水平压缩动画：宽度收起时文字被逐字裁剪，看起来像残留的乱码。
            // 侧栏宽度本身仍有动画，文字直接出现/消失反而更干净。
            if (expanded) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "FurAgent",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Clip
                )
            }
        }

        Spacer(Modifier.height(6.dp))
        NewChatButton(expanded = expanded, onClick = onNewChat)
        Spacer(Modifier.height(4.dp))

        // ============ 主导航 ============
        // B1 三合一：MEMORY / DIARY 收进 KNOWLEDGE 页内一级分段，侧边栏只留单一入口。
        NavItem(Icons.Default.Search, AppPage.KNOWLEDGE, currentPage, expanded, onNavigate)
        Spacer(Modifier.height(1.dp))
        NavItem(Icons.Default.Extension, AppPage.FEATURES, currentPage, expanded, onNavigate)
        Spacer(Modifier.height(1.dp))
        NavItem(Icons.Default.Dashboard, AppPage.STATUS, currentPage, expanded, onNavigate)
        Spacer(Modifier.height(1.dp))
        NavItem(Icons.AutoMirrored.Filled.List, AppPage.LOGS, currentPage, expanded, onNavigate)

        // ============ 中间剩余空间：历史区 ============
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(tween(Motion.SLOW_MS)),
                exit = fadeOut(tween(Motion.SLOW_MS)),
                modifier = Modifier.fillMaxSize()
            ) {
                Column(Modifier.fillMaxSize()) {
                    Spacer(Modifier.height(6.dp))
                    HistorySectionHeader(
                        onNewChat = onNewChat,
                        onImportSession = onImportSession,
                        onClearAllSessions = onClearAllSessions,
                        sortMode = sortMode,
                        onSortModeChange = onSortModeChange,
                        onNewGroup = { creatingGroup = true },
                        onStartBatch = {
                            batchMode = true
                            selectedSessionIds.clear()
                        }
                    )
                    Spacer(Modifier.height(4.dp))

                    if (sessions.isEmpty() && groups.isEmpty()) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.no_conversations_yet"),
                            fontSize = 12.sp,
                            color = TextMuted(),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    } else {
                        // 未分组会话与分组是两个彼此独立的区域：各自滚动，互不带动。
                        val ungrouped = remember(sessions) { sessions.filter { it.groupId.isBlank() } }
                        val grouped = remember(sessions, groups) {
                            val byGroup = sessions.groupBy { it.groupId }
                            groups.map { g -> g.id to byGroup[g.id].orEmpty() }
                        }
                        val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }
                        ScrollableLazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp),
                            fillHeight = false,
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                        if (batchMode) {
                            item(key = "batch_action_bar") {
                                BatchActionBar(
                                    selectedCount = selectedSessionIds.size,
                                    total = sessions.size,
                                    groups = groups,
                                    onSelectAll = { sessions.forEach { selectedSessionIds.add(it.id) } },
                                    onClear = { selectedSessionIds.clear() },
                                    onMove = { gid -> onBatchMoveSessions(selectedSessionIds.toList(), gid) },
                                    onExport = { onBatchExportSessions(selectedSessionIds.toList()) },
                                    onDelete = { onBatchDeleteSessions(selectedSessionIds.toList()) },
                                    onDone = {
                                        batchMode = false
                                        selectedSessionIds.clear()
                                    }
                                )
                            }
                        }
                        items(ungrouped, key = { "all_${it.id}" }) { s ->
                            SessionItem(
                                session = s,
                                selected = s.id == currentSessionId && currentPage == AppPage.CHAT,
                                running = s.id in runningSessions,
                                childCount = childrenByParent[s.id].orEmpty().size,
                                childrenExpanded = expandedParents[s.id] == true,
                                onToggleChildren = { expandedParents[s.id] = expandedParents[s.id] != true },
                                onClick = {
                                    if (batchMode) {
                                        if (s.id in selectedSessionIds) selectedSessionIds.remove(s.id) else selectedSessionIds.add(s.id)
                                    } else {
                                        if (currentPage != AppPage.CHAT) onNavigate(AppPage.CHAT)
                                        onSelectSession(s.id)
                                    }
                                },
                                onRename = { inlineSessionRenameId = s.id },
                                onDelete = { onDeleteSession(s.id) },
                                onExport = { includeTools -> onExportSession(s.id, includeTools) },
                                onDuplicate = { onDuplicateSession(s.id) },
                                isPrimary = s.id == primarySessionId,
                                onSetPrimary = { togglePrimary(s.id) },
                                isPinned = s.pinned,
                                onTogglePin = { onTogglePin(s.id, s.pinned) },
                                groups = groups,
                                onMoveToGroup = { gid -> onMoveSession(s.id, gid) },
                                inlineRenaming = inlineSessionRenameId == s.id,
                                onRenameCommitted = { title ->
                                    val trimmed = title.trim()
                                    if (trimmed.isNotBlank() && trimmed != s.title) onRenameSession(s.id, trimmed)
                                    inlineSessionRenameId = null
                                },
                                onRenameCancelled = { inlineSessionRenameId = null },
                                batchSelected = s.id in selectedSessionIds,
                                onStartBatch = {
                                    batchMode = true
                                    selectedSessionIds.add(s.id)
                                }
                            )
                        }
                        }
                    if (groups.isNotEmpty() || creatingGroup) {
                        SidebarSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.title")) {
                            HoverTip(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.new")) {
                                SidebarIconAction(
                                    icon = Icons.Default.Add,
                                    description = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.new"),
                                    onClick = { creatingGroup = true }
                                )
                            }
                        }
                        ScrollableLazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                        if (creatingGroup) {
                            item(key = "new_group_inline") {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .then(furAnimateItem())
                                        .clip(ITEM_SHAPE)
                                        .background(SidebarItemHover())
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    DesktopInlineEditor(
                                        value = "",
                                        onSave = { name ->
                                            if (name.isNotBlank()) onNewGroup(name)
                                            creatingGroup = false
                                        },
                                        onCancel = { creatingGroup = false },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                        grouped.forEach { (gid, list) ->
                            val grp = groups.firstOrNull { it.id == gid }
                            item(key = "group_$gid") {
                                GroupHeaderRow(
                                    group = grp,
                                    onNewChat = { onNewChatInGroup(gid) },
                                    onRename = { grp?.let { inlineGroupRenameId = it.id } },
                                    onDelete = { grp?.let(onDeleteGroup) },
                                    onConfigureKnowledge = { grp?.let(onConfigureGroupKnowledge) },
                                    onConfigureMemory = { grp?.let(onConfigureGroupMemory) },
                                    onDropSession = { sid -> onMoveSession(sid, gid) },
                                    inlineRenaming = inlineGroupRenameId == gid,
                                    onRenameCommitted = { title ->
                                        val trimmed = title.trim()
                                        if (trimmed.isNotBlank() && grp != null && trimmed != grp.name) onRenameGroup(grp, trimmed)
                                        inlineGroupRenameId = null
                                    },
                                    onRenameCancelled = { inlineGroupRenameId = null },
                                    expanded = expandedGroups[gid] == true,
                                    count = list.size,
                                    onToggleExpanded = { expandedGroups[gid] = expandedGroups[gid] != true }
                                )
                            }
                            if (expandedGroups[gid] == true) {
                                items(list, key = { "s_${it.id}" }) { s ->
                                    val children = childrenByParent[s.id].orEmpty()
                                    val kidsOpen = expandedParents[s.id] == true
                                    Column(Modifier.fillMaxWidth()) {
                                        Box(Modifier.then(furAnimateItem())) {
                                            SessionItem(
                                                session = s,
                                                selected = s.id == currentSessionId && currentPage == AppPage.CHAT,
                                                running = s.id in runningSessions,
                                                childCount = children.size,
                                                childrenExpanded = kidsOpen,
                                                onToggleChildren = { expandedParents[s.id] = !kidsOpen },
                                                onClick = {
                                                    if (batchMode) {
                                                        if (s.id in selectedSessionIds) selectedSessionIds.remove(s.id) else selectedSessionIds.add(s.id)
                                                    } else {
                                                        if (currentPage != AppPage.CHAT) onNavigate(AppPage.CHAT)
                                                        onSelectSession(s.id)
                                                    }
                                                },
                                                onRename = { inlineSessionRenameId = s.id },
                                                onDelete = { onDeleteSession(s.id) },
                                                onExport = { includeTools -> onExportSession(s.id, includeTools) },
                                                onDuplicate = { onDuplicateSession(s.id) },
                                                isPrimary = s.id == primarySessionId,
                                                onSetPrimary = { togglePrimary(s.id) },
                                                isPinned = s.pinned,
                                                onTogglePin = { onTogglePin(s.id, s.pinned) },
                                                groups = groups,
                                                onMoveToGroup = { gid -> onMoveSession(s.id, gid) },
                                                inlineRenaming = inlineSessionRenameId == s.id,
                                                onRenameCommitted = { title ->
                                                    val trimmed = title.trim()
                                                    if (trimmed.isNotBlank() && trimmed != s.title) onRenameSession(s.id, trimmed)
                                                    inlineSessionRenameId = null
                                                },
                                                onRenameCancelled = { inlineSessionRenameId = null },
                                                batchSelected = s.id in selectedSessionIds,
                                                onStartBatch = {
                                                    batchMode = true
                                                    selectedSessionIds.add(s.id)
                                                }
                                            )
                                        }
                                        if (kidsOpen && children.isNotEmpty()) {
                                            children.forEach { child ->
                                                Row(
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .padding(start = 30.dp, end = 4.dp, top = 3.dp, bottom = 3.dp)
                                                        .clip(ITEM_SHAPE)
                                                        .background(
                                                            if (child.id == currentSessionId && currentPage == AppPage.CHAT)
                                                                SidebarItemActive() else Color.Transparent
                                                        )
                                                        .clickable {
                                                            if (currentPage != AppPage.CHAT) onNavigate(AppPage.CHAT)
                                                            onSelectSession(child.id)
                                                        }
                                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        child.title.removePrefix("↳ ").trim(),
                                                        fontSize = 11.sp,
                                                        color = if (child.id == currentSessionId) AccentColor() else TextSecondary(),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f)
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
        }

        // ============ 底部：设置按钮（永远固定在这里） ============
        Spacer(Modifier.height(8.dp))
        NavItem(Icons.Default.Settings, AppPage.SETTINGS, currentPage, expanded, onNavigate)
    }
}

// 分组标题行：折叠箭头 + 文件夹图标 + 名称 + 数量 + ⋯
// 点整行折叠/展开；三点打开操作菜单；会话可拖到本行归入该组。

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun GroupHeaderRow(
    group: ConversationGroup?,
    onNewChat: () -> Unit,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onConfigureKnowledge: (() -> Unit)? = null,
    onConfigureMemory: (() -> Unit)? = null,
    onDropSession: (String) -> Unit = {},
    inlineRenaming: Boolean = false,
    onRenameCommitted: (String) -> Unit = {},
    onRenameCancelled: () -> Unit = {},
    expanded: Boolean = false,
    count: Int = 0,
    onToggleExpanded: () -> Unit = {}
) {
    var dropHover by remember { mutableStateOf(false) }
    val menu = rememberContextMenuState()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    if (group == null) return
    val label = group.name
    val sessionIdHandler = remember(onDropSession) {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val tid = event.awaitSessionId() ?: return false
                dropHover = false
                onDropSession(tid)
                return true
            }
            override fun onStarted(event: DragAndDropEvent) { dropHover = true }
            override fun onEntered(event: DragAndDropEvent) { dropHover = true }
            override fun onExited(event: DragAndDropEvent) { dropHover = false }
            override fun onEnded(event: DragAndDropEvent) { dropHover = false }
        }
    }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(ITEM_SHAPE)
                .dragAndDropTarget(
                    shouldStartDragAndDrop = { it.awaitSessionId() != null },
                    target = sessionIdHandler
                )
                .then(menu.rightClick(group.id))
                .clickable(interactionSource = interaction, indication = null) {
                    if (!inlineRenaming) onToggleExpanded()
                }
                .background(
                    when {
                        dropHover -> AccentColor().copy(alpha = 0.18f)
                        hovered || menu.expanded -> SidebarItemHover()
                        else -> Color.Transparent
                    }
                )
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!inlineRenaming) {
                Icon(
                    if (expanded) Icons.Default.ExpandMore else Icons.Default.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = TextSecondary()
                )
                Spacer(Modifier.width(6.dp))
                Icon(
                    if (expanded) Icons.Default.FolderOpen else Icons.Default.Folder,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = TextPrimary()
                )
                Spacer(Modifier.width(6.dp))
            }
            if (inlineRenaming) {
                DesktopInlineEditor(
                    value = label,
                    onSave = onRenameCommitted,
                    onCancel = onRenameCancelled,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Text(
                    label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    count.toString(),
                    fontSize = 11.sp,
                    color = TextMuted(),
                    maxLines = 1
                )
                Spacer(Modifier.width(6.dp))
            }
            if (!inlineRenaming) Box(menu.anchor()) {
                androidx.compose.material3.IconButton(
                    onClick = { menu.openAtAnchor() },
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.more_actions"),
                        modifier = Modifier.size(16.dp),
                        tint = if (hovered || menu.expanded) TextPrimary() else TextSecondary()
                    )
                }
                CompactContextMenu(expanded = menu.expanded, onDismiss = { menu.dismiss() }, offset = menu.position.offset) {
            SideBySide(mainWidth = 206.dp, panel = null, main = {
                MenuPanelTitle(label)
                Item(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.new_chat_in"),
                    icon = Icons.Default.Add,
                    onClick = { menu.dismiss(); onNewChat() }
                )
                onConfigureKnowledge?.let {
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.knowledge_access"),
                        icon = Icons.Default.Search,
                        onClick = { menu.dismiss(); it() }
                    )
                }
                onConfigureMemory?.let {
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.configure_memory"),
                        icon = Icons.Default.Memory,
                        onClick = { menu.dismiss(); it() }
                    )
                }
                onRename?.let {
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.rename"),
                        icon = Icons.Default.Edit,
                        onClick = { menu.dismiss(); it() }
                    )
                }
                onDelete?.let {
                    Section()
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete"),
                        icon = Icons.Default.Delete,
                        danger = true,
                        onClick = { menu.dismiss(); it() }
                    )
                }
            })
            }
            }
        }
    }
}

// 拖拽负载：用纯文本传会话 id，前缀避免与文件拖入混淆。
private const val SESSION_DND_PREFIX = "furagent:session:"
@OptIn(ExperimentalComposeUiApi::class)
private fun DragAndDropEvent.awaitSessionId(): String? = runCatching {
    val text = awtTransferable.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
        ?: return null
    text.takeIf { it.startsWith(SESSION_DND_PREFIX) }?.removePrefix(SESSION_DND_PREFIX)
}.getOrNull()

// 侧栏分区标题右侧的图标操作：hover / press 全部走 Motion 档位并尊重减弱动效。
@Composable
private fun SidebarIconAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val bg by animateColorAsState(
        targetValue = when {
            pressed -> AccentSoft()
            hovered -> CardHoverColor()
            else -> Color.Transparent
        },
        animationSpec = furSpec<Color>(Motion.QUICK_MS),
        label = "sidebarIconActionBg"
    )
    Box(
        Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(Radius.TINY))
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = description, tint = TextSecondary(), modifier = Modifier.size(15.dp))
    }
}

// 分区标题：历史与分组两区共用同一套字号/字重/颜色/留白，并都带一个右侧操作位。
@Composable
private fun SidebarSectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = TextMuted(),
            letterSpacing = 0.5.sp,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke()
    }
}

// 历史区标题 + 更多操作

@Composable
private fun HistorySectionHeader(
    onNewChat: () -> Unit,
    onImportSession: () -> Unit,
    onClearAllSessions: () -> Unit,
    sortMode: Int = 0,
    onSortModeChange: (Int) -> Unit = {},
    onNewGroup: () -> Unit = {},
    onStartBatch: () -> Unit = {}
) {
    val menu = rememberContextMenuState()

    SidebarSectionTitle(
        net.xinkong.furagent.shared.i18n.Localization.t("ui.all_sessions"),
        modifier = menu.rightClick("history_header")
    ) {
        Box(menu.anchor()) {
            HoverTip(net.xinkong.furagent.shared.i18n.Localization.t("ui.more_actions")) {
                SidebarIconAction(
                    icon = Icons.Default.MoreVert,
                    description = net.xinkong.furagent.shared.i18n.Localization.t("ui.more_actions"),
                    onClick = { menu.openAtAnchor() }
                )
            }
            CompactContextMenu(expanded = menu.expanded, onDismiss = { menu.dismiss() }, offset = menu.position.offset) {
                SideBySide(mainWidth = 200.dp, panel = null, main = {
                    MenuPanelTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_history"))
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.new_conversation"),
                        icon = Icons.Default.AddComment,
                        onClick = { menu.dismiss(); onNewChat() }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.new"),
                        icon = Icons.Default.Folder,
                        onClick = { menu.dismiss(); onNewGroup() }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.mode"),
                        icon = Icons.Default.Checklist,
                        onClick = { menu.dismiss(); onStartBatch() }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.import_conversation_json"),
                        icon = Icons.Default.Upload,
                        onClick = { menu.dismiss(); onImportSession() }
                    )
                    val sortLabels = listOf(net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_recent"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_oldest"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_name_az"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_most_messages"))
                    Item(
                        label = sortLabels[sortMode],
                        icon = Icons.Default.Sort,
                        onClick = { menu.dismiss(); onSortModeChange((sortMode + 1) % 4) }
                    )
                    Section()
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_all_conversations"),
                        icon = Icons.Default.DeleteSweep,
                        danger = true,
                        onClick = { menu.dismiss(); onClearAllSessions() }
                    )
                })
            }
        }
    }
}

// 新建对话按钮

@Composable
private fun NewChatButton(expanded: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReducedMotion.current
    val bg by animateColorAsState(
        targetValue = if (hovered) AccentHover() else AccentColor(),
        animationSpec = Motion.timed(Motion.QUICK_MS, reduced),
        label = "newChatBg"
    )

    // Arrangement 固定 Start，用 animateDpAsState 平滑动画图标位置。
    // 展开：12.dp，和 NavItem 对齐（原先 14dp 比导航项右移 2dp）。
    // 折叠：15.dp，让 18dp 图标在 48dp 内容宽里居中，与顶部折叠按钮共用中心。
    val startPadding by animateDpAsState(
        targetValue = if (expanded) 12.dp else 15.dp,
        animationSpec = Motion.timed(Motion.SLOW_MS, reduced),
        label = "newChatStart"
    )

    Row(
        Modifier
            .fillMaxWidth()
            .clip(ITEM_SHAPE)
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            )
            .padding(start = startPadding, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start
    ) {
        Icon(
            Icons.Default.AddComment,
            null,
            tint = OnAccent(),
            modifier = Modifier.size(18.dp)
        )
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(Motion.timed(Motion.SLOW_MS, reduced)) +
                    expandHorizontally(Motion.timed(Motion.SLOW_MS, reduced)),
            exit = fadeOut(Motion.timed(Motion.QUICK_MS, reduced)) +
                    shrinkHorizontally(Motion.timed(Motion.SLOW_MS, reduced))
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(10.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.new_conversation_2"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = OnAccent(),
                    maxLines = 1,
                    overflow = TextOverflow.Clip
                )
            }
        }
    }
}

// 主导航项

@Composable
private fun NavItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    page: AppPage, current: AppPage, expanded: Boolean,
    onNavigate: (AppPage) -> Unit
) {
    val selected = current == page
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReducedMotion.current

    val bg by animateColorAsState(
        targetValue = when {
            selected -> SidebarItemActive()
            hovered -> SidebarItemHover()
            else -> Color.Transparent
        },
        animationSpec = Motion.timed(Motion.QUICK_MS, reduced),
        label = "navBg"
    )
    val iconTint by animateColorAsState(
        targetValue = if (selected) AccentColor() else TextSecondary(),
        animationSpec = Motion.timed(Motion.QUICK_MS, reduced),
        label = "navIconTint"
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) AccentColor() else TextPrimary(),
        animationSpec = Motion.timed(Motion.QUICK_MS, reduced),
        label = "navTextColor"
    )

    // 同 NewChatButton：图标位置用动画，Arrangement 固定。
    // 展开：start = 12.dp
    // 折叠：start = 15.dp（48dp 可用宽度里让 18dp 图标居中）
    val startPadding by animateDpAsState(
        targetValue = if (expanded) 12.dp else 15.dp,
        animationSpec = Motion.timed(Motion.SLOW_MS, reduced),
        label = "navItemStart"
    )

    Row(
        Modifier
            .fillMaxWidth()
            .clip(ITEM_SHAPE)
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null
            ) { onNavigate(page) }
            .padding(start = startPadding, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start
    ) {
        if (!expanded) {
            HoverTip(page.label) {
                Icon(
                    icon,
                    contentDescription = page.label,
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
            }
        } else {
            Icon(
                icon,
                contentDescription = page.label,
                tint = iconTint,
                modifier = Modifier.size(18.dp)
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(Motion.timed(Motion.SLOW_MS, reduced)) +
                    expandHorizontally(Motion.timed(Motion.SLOW_MS, reduced)),
            exit = fadeOut(Motion.timed(Motion.QUICK_MS, reduced)) +
                    shrinkHorizontally(Motion.timed(Motion.SLOW_MS, reduced))
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(12.dp))
                Text(
                    page.label,
                    fontSize = 13.sp,
                    color = textColor,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Clip
                )
            }
        }
    }
}

// 会话项

// 右键（PointerEventPass.Initial + consume）打开菜单，抢在 clickable 之前。

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SessionItem(
    session: SessionMeta,
    selected: Boolean,
    running: Boolean,
    childCount: Int = 0,
    childrenExpanded: Boolean = false,
    onToggleChildren: () -> Unit = {},
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onExport: (Boolean) -> Unit,
    onDuplicate: () -> Unit,
    isPrimary: Boolean = false,
    onSetPrimary: () -> Unit = {},
    isPinned: Boolean = false,
    onTogglePin: () -> Unit = {},
    groups: List<ConversationGroup> = emptyList(),
    onMoveToGroup: (String) -> Unit = {},
    inlineRenaming: Boolean = false,
    onRenameCommitted: (String) -> Unit = {},
    onRenameCancelled: () -> Unit = {},
    batchSelected: Boolean = false,
    onStartBatch: () -> Unit = {}
) {
    var groupsMenuOpen by remember { mutableStateOf(false) }
    val menu = rememberContextMenuState()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    // 动画清理 选中/悬停颜色直接切换，不再做渐变动画
    val bg = when {
        selected -> SidebarItemActive()
        hovered -> SidebarItemHover()
        else -> Color.Transparent
    }
    val fg = if (selected) AccentColor() else TextPrimary()

    Box(menu.anchor()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(ITEM_SHAPE)
                .background(bg)
                // 会话可拖到分组行归入该组。
                .dragAndDropSource { _ ->
                    DragAndDropTransferData(
                        transferable = DragAndDropTransferable(
                            java.awt.datatransfer.StringSelection(SESSION_DND_PREFIX + session.id)
                        ),
                        supportedActions = listOf(DragAndDropTransferAction.Move)
                    )
                }
                // 右键打开菜单：用 PointerEventPass.Initial 抢在 clickable 之前拦截，菜单出现在鼠标位置
                .then(menu.rightClick(session.id))
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick
                )
                .padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!inlineRenaming) {
            // 批量模式下用勾选态替代运行小圆点，避免同一位置语义打架。
            if (batchSelected) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = AccentColor(),
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(4.dp))
            }
            // 多会话并发 运行中的会话在标题前显示一个脉冲小圆点。
            if (running) {
                val pulse by rememberInfiniteTransition(label = "sessionRunning").animateFloat(
                    initialValue = 0.35f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = furDurationSpec<Float>(Motion.SLOW_MS),
                        repeatMode = RepeatMode.Reverse
                    ),
                    label = "sessionRunningAlpha"
                )
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(AccentColor().copy(alpha = pulse))
                )
                Spacer(Modifier.width(6.dp))
            }
            if (isPinned) {
                Icon(Icons.Default.Favorite, net.xinkong.furagent.shared.i18n.Localization.t("ui.pinned"),
                    tint = AccentColor(), modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(3.dp))
            }
            if (isPrimary) {
                Icon(Icons.Default.NotificationsActive, net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.primary"),
                    tint = AccentColor(), modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(3.dp))
            }
            }
            if (inlineRenaming) {
                DesktopInlineEditor(
                    value = session.title,
                    onSave = onRenameCommitted,
                    onCancel = onRenameCancelled,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Text(
                    session.title,
                    fontSize = 13.sp,
                    color = fg,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            if (!inlineRenaming) Text(
                DateFormats.formatShortDateTime(session.updatedAt),
                fontSize = 11.sp,
                color = TextSecondary().copy(alpha = 0.6f),
                maxLines = 1
            )
            // 会话操作统一走右键：右键打开的就是下方同一个 CompactContextMenu。
            // 移除三点后标题区更宽，也不再有悬停时的图标显隐抖动。
        }
        CompactContextMenu(expanded = menu.expanded, onDismiss = { menu.dismiss(); groupsMenuOpen = false }, offset = menu.position.offset) {
            SideBySide(
                mainWidth = 184.dp,
                panelWidth = 176.dp,
                main = {
                    MenuPanelTitle(session.title)
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t(if (isPinned) "ui.unpin_conversation" else "ui.pin_conversation"),
                        icon = Icons.Default.Favorite,
                        selected = isPinned,
                        onClick = { menu.dismiss(); onTogglePin() }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.rename"),
                        icon = Icons.Default.Edit,
                        onClick = { menu.dismiss(); onRename() }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.duplicate_conversation"),
                        icon = Icons.Default.ContentCopy,
                        onClick = { menu.dismiss(); onDuplicate() }
                    )
                    SubmenuItem(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.move_to") + "  ›",
                        icon = Icons.Default.Folder,
                        expanded = groupsMenuOpen,
                        onHoverChanged = { if (it) groupsMenuOpen = true },
                        onClick = { groupsMenuOpen = !groupsMenuOpen }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.start_here"),
                        icon = Icons.Default.Checklist,
                        onClick = { menu.dismiss(); onStartBatch() }
                    )
                    Section()
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.export_markdown"),
                        icon = Icons.Default.Download,
                        onClick = { menu.dismiss(); onExport(false) }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.export.with_tools"),
                        icon = Icons.Default.Description,
                        onClick = { menu.dismiss(); onExport(true) }
                    )
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t(if (isPrimary) "ui.wake.primary_unbind" else "ui.wake.primary_use_current"),
                        icon = Icons.Default.NotificationsActive,
                        selected = isPrimary,
                        onClick = { menu.dismiss(); onSetPrimary() }
                    )
                    Section()
                    Item(
                        label = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                        icon = Icons.Default.Delete,
                        danger = true,
                        onClick = { menu.dismiss(); onDelete() }
                    )
                },
                panel = if (groupsMenuOpen) {
                    {
                        MenuPanelTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.move_to"))
                        if (groups.isEmpty()) {
                            Item(
                                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.no_groups"),
                                onClick = {}
                            )
                        } else {
                            groups.forEach { g ->
                                val current = session.groupId == g.id
                                Item(
                                    label = if (current) "✓  ${g.name}" else "    ${g.name}",
                                    selected = current,
                                    onClick = { menu.dismiss(); onMoveToGroup(g.id) }
                                )
                            }
                        }
                        if (session.groupId.isNotBlank()) {
                            Section()
                            Item(
                                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.move_out"),
                                icon = Icons.Default.Close,
                                onClick = { menu.dismiss(); onMoveToGroup("") }
                            )
                        }
                    }
                } else null
            )
        }
    }
}

// 批量操作条：选择、分组、导出、删除都在侧栏内完成。
@Composable
private fun BatchActionBar(
    selectedCount: Int,
    total: Int,
    groups: List<ConversationGroup>,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onMove: (String) -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onDone: () -> Unit
) {
    var moveOpen by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.SM))
            .background(CardColor())
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.selected", selectedCount, total),
                fontSize = 11.sp,
                color = AccentColor(),
                modifier = Modifier.weight(1f)
            )
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.select_all"),
                fontSize = 10.sp,
                color = TextSecondary(),
                modifier = Modifier.clickable { onSelectAll() }
            )
            Spacer(Modifier.width(8.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.clear"),
                fontSize = 10.sp,
                color = TextSecondary(),
                modifier = Modifier.clickable { onClear() }
            )
            Spacer(Modifier.width(8.dp))
            Icon(
                Icons.Default.Close,
                contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.done"),
                tint = TextSecondary(),
                modifier = Modifier.size(14.dp).clickable { onDone() }
            )
        }
        Spacer(Modifier.height(5.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.group.move_to") + "  ›",
                    fontSize = 10.sp,
                    color = if (moveOpen) AccentColor() else TextSecondary(),
                    modifier = Modifier.clickable { moveOpen = true }
                )
                CompactDropdownMenu(
                    expanded = moveOpen,
                    onDismissRequest = { moveOpen = false },
                    containerColor = CardColor()
                ) {
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.move_out"), fontSize = 12.sp) },
                        onClick = { moveOpen = false; onMove("") }
                    )
                    groups.forEach { g ->
                        CompactDropdownMenuItem(
                            text = { Text(g.name, fontSize = 12.sp) },
                            onClick = { moveOpen = false; onMove(g.id) }
                        )
                    }
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.export"),
                fontSize = 10.sp,
                color = TextSecondary(),
                modifier = Modifier.clickable { onExport() }
            )
            Spacer(Modifier.width(10.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                fontSize = 10.sp,
                color = ErrorColor(),
                modifier = Modifier.clickable { onDelete() }
            )
        }
    }
}