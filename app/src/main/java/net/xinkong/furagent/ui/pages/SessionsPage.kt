package net.xinkong.furagent.ui.pages

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.ui.SearchField
import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.data.SessionMeta
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.wake.AndroidWake
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.shared.ui.Radius
import kotlin.time.Duration.Companion.milliseconds

/**
 * 会话列表 —— 整屏页面。
 *
 * UI 统一约定
 *   - 卡片统一 PocoCard
 *   - 页背景 glassPageBg()
 *   - 空状态图标 56dp + onSurfaceVariant 文案
 *   - 主色 / 危险色走 MaterialTheme.colorScheme
 */
@Composable
fun SessionsPage(
    sessions: List<SessionMeta>,
    currentId: String?,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onExport: (String) -> Unit,
    onDuplicate: (String) -> Unit,
    onImport: () -> Unit,
    onCreate: () -> Unit,
    onBack: () -> Unit,
    /** 置顶写盘后刷新列表快照。 */
    onRefresh: () -> Unit = {},
    /** 批量删除：selectedIds 一次性交给上层。为 null 时回退到多次调 onDelete（不推荐）。 */
    onDeleteBatch: ((Set<String>) -> Unit)? = null,
    /** 在指定分组新建会话（groupId 空串=未分组）。 */
    onCreateInGroup: (String) -> Unit = {}
) {
    ApplyBackgroundBlur(true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 主对话（作息唤醒唯一写回的那个会话）：菜单里一键设置，当前绑定的那条打勾。
    var primaryId by remember { mutableStateOf(AndroidWake.schedule(context).primarySessionId) }
    fun togglePrimary(id: String) {
        if (primaryId == id) {
            AndroidWake.unbind(context)
            primaryId = ""
            notifyToast(context, "已取消主对话")
        } else {
            AndroidWake.bind(context, id)
            primaryId = id
            notifyToast(context, "已设为主对话：主动唤醒会写回这个会话")
        }
    }

    // 置顶：写会话索引，列表立即重排（置顶优先）
    fun togglePin(id: String, pinned: Boolean) {
        net.xinkong.furagent.data.SessionStore.setPinned(context, id, !pinned)
        onRefresh()
        notifyToast(context, if (pinned) "已取消置顶" else "已置顶")
    }

    var searchQuery by remember { mutableStateOf("") }
    var headerMenuOpen by remember { mutableStateOf(false) }
    // ---- 分组作用域：本地读取，选中组后只显示该组会话 ----
    var groupList by remember {
        mutableStateOf(net.xinkong.furagent.shared.data.GroupStore.readAll(context.filesDir))
    }
    var selectedGroupId by remember { mutableStateOf<String?>(null) } // null=全部分组
    var creatingGroup by remember { mutableStateOf(false) }
    var renamingGroup by remember { mutableStateOf<net.xinkong.furagent.shared.data.ConversationGroup?>(null) }
    var pendingDeleteGroup by remember { mutableStateOf<net.xinkong.furagent.shared.data.ConversationGroup?>(null) }
    var knowledgeGroup by remember { mutableStateOf<net.xinkong.furagent.shared.data.ConversationGroup?>(null) }
    var memoryGroup by remember { mutableStateOf<net.xinkong.furagent.shared.data.ConversationGroup?>(null) }
    fun refreshGroups() {
        groupList = net.xinkong.furagent.shared.data.GroupStore.readAll(context.filesDir)
    }
    // 排序模式：0=最新更新, 1=最旧, 2=名称A-Z, 3=消息最多
    var sortMode by remember { mutableIntStateOf(0) }
    // 批量选择模式
    var selectMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }

    val sorted = remember(sessions, sortMode) {
        val inner = when (sortMode) {
            1 -> sessions.sortedBy { it.updatedAt }
            2 -> sessions.sortedBy { it.title.lowercase() }
            3 -> sessions.sortedByDescending { it.messageCount }
            else -> sessions.sortedByDescending { it.updatedAt }
        }
        // 置顶优先，组内沿用当前排序
        inner.sortedWith(compareByDescending<net.xinkong.furagent.shared.data.SessionMeta> { it.pinned }
            .thenByDescending { it.updatedAt })
    }
    val filtered = remember(sorted, searchQuery, selectedGroupId) {
        val byGroup = if (selectedGroupId == null) sorted
        else sorted.filter { (it.groupId.ifEmpty { net.xinkong.furagent.shared.data.ConversationGroup.GLOBAL }) == selectedGroupId }
        if (searchQuery.isBlank()) byGroup
        else byGroup.filter { it.title.contains(searchQuery, ignoreCase = true) }
    }

    PocoPageScaffold(
        topBar = {
            PocoPageTopBar(
                title = if (selectMode) "已选 ${selectedIds.size} 项" else net.xinkong.furagent.shared.i18n.Localization.t("nav.sessions"),
                subtitle = if (selectMode) net.xinkong.furagent.shared.i18n.Localization.t("ui.long_press_to_select_sessions") else "${sessions.size} 个会话",
                onBack = {
                    if (selectMode) { selectMode = false; selectedIds = emptySet() }
                    else onBack()
                },
                actions = {
                    if (selectMode) {
                        // 批量删除按钮
                        IconButton(
                            onClick = {
                                if (selectedIds.isNotEmpty()) {
                                    if (onDeleteBatch != null) {
                                        // 一次性交给上层：旧实现 selectedIds.forEach { onDelete(it) }
                                        // 而 MainActivity 的 onDelete 是 pendingDeleteSessionId = id（单变量），
                                        // 循环 5 次只留最后一个，只弹一次确认、只删一个。
                                        onDeleteBatch(selectedIds)
                                    } else {
                                        selectedIds.forEach { onDelete(it) }
                                    }
                                    selectMode = false
                                    selectedIds = emptySet()
                                }
                            },
                            enabled = selectedIds.isNotEmpty()
                        ) {
                            Icon(Icons.Default.Delete, net.xinkong.furagent.shared.i18n.Localization.t("ui.bulk_delete"),
                                tint = if (selectedIds.isNotEmpty()) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        // 全选/取消全选
                        IconButton(onClick = {
                            if (selectedIds.size == filtered.size) selectedIds = emptySet()
                            else selectedIds = filtered.map { it.id }.toSet()
                        }) {
                            Icon(Icons.Default.SelectAll, net.xinkong.furagent.shared.i18n.Localization.t("ui.select_all"))
                        }
                    } else {
                        Box {
                            IconButton(onClick = { headerMenuOpen = true }) {
                                Icon(Icons.Default.MoreVert, net.xinkong.furagent.shared.i18n.Localization.t("ui.more_actions"),
                                    tint = MaterialTheme.colorScheme.primary)
                            }
                            CompactDropdownMenu(
                                expanded = headerMenuOpen,
                                onDismissRequest = { headerMenuOpen = false },
                                containerColor = MaterialTheme.colorScheme.surface
                            ) {
                                CompactDropdownMenuItem(
                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.new_conversation")) },
                                    leadingIcon = { Icon(Icons.Default.AddComment, null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                    onClick = {
                                        headerMenuOpen = false
                                        if (selectedGroupId != null) onCreateInGroup(selectedGroupId!!)
                                        else onCreate()
                                    }
                                )
                                CompactDropdownMenuItem(
                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.new")) },
                                    leadingIcon = { Icon(Icons.Default.Add, null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                    onClick = { headerMenuOpen = false; creatingGroup = true }
                                )
                                CompactDropdownMenuItem(
                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_conversation")) },
                                    leadingIcon = { Icon(Icons.Default.FileOpen, null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                    onClick = { headerMenuOpen = false; onImport() }
                                )
                                // 排序子菜单
                                val sortLabels = listOf(net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_recent"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_oldest"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_name_az"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_most_messages"))
                                CompactDropdownMenuItem(
                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.sort_p_p1", sortLabels[sortMode])) },
                                    leadingIcon = { Icon(Icons.Default.Sort, null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                    onClick = {
                                        sortMode = (sortMode + 1) % 4
                                        headerMenuOpen = false
                                    }
                                )
                                // 批量管理
                                CompactDropdownMenuItem(
                                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.batch_manage")) },
                                    leadingIcon = { Icon(Icons.Default.Checklist, null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                    onClick = { headerMenuOpen = false; selectMode = true }
                                )
                            }
                        }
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
                SearchField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.search_conversations"),
                    icon = Icons.Default.Search,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                )

                // 分组筛选：全部 / 每个分组。点选后列表只显示该组会话。
                if (groupList.isNotEmpty()) {
                    androidx.compose.foundation.lazy.LazyRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item {
                            FilterChip(
                                selected = selectedGroupId == null,
                                onClick = { selectedGroupId = null },
                                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.all")) }
                            )
                        }
                        items(groupList.size) { idx ->
                            val g = groupList[idx]
                            var gmenu by remember { mutableStateOf(false) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FilterChip(
                                    selected = selectedGroupId == g.id,
                                    onClick = { selectedGroupId = if (selectedGroupId == g.id) null else g.id },
                                    label = { Text(g.name) }
                                )
                                Box {
                                    IconButton(onClick = { gmenu = true }, modifier = Modifier.size(28.dp)) {
                                        Icon(Icons.Default.MoreVert, null, modifier = Modifier.size(14.dp))
                                    }
                                    CompactDropdownMenu(expanded = gmenu, onDismissRequest = { gmenu = false }) {
                                        CompactDropdownMenuItem(
                                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.configure_memory")) },
                                            onClick = { gmenu = false; memoryGroup = g }
                                        )
                                        CompactDropdownMenuItem(
                                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.knowledge_access")) },
                                            onClick = { gmenu = false; knowledgeGroup = g }
                                        )
                                        CompactDropdownMenuItem(
                                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.rename")) },
                                            onClick = { gmenu = false; renamingGroup = g }
                                        )
                                        CompactDropdownMenuItem(
                                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete")) },
                                            onClick = { gmenu = false; pendingDeleteGroup = g }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (creatingGroup) {
                    MobileInlineEditor(
                        value = "",
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.new"),
                        placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.name_hint"),
                        onSave = { name ->
                            val now = System.currentTimeMillis()
                            net.xinkong.furagent.shared.data.GroupStore.upsert(context.filesDir,
                                net.xinkong.furagent.shared.data.ConversationGroup(
                                    id = java.util.UUID.randomUUID().toString(), name = name,
                                    createdAt = now, updatedAt = now
                                ))
                            refreshGroups()
                            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.group.created"))
                            creatingGroup = false
                        },
                        onCancel = { creatingGroup = false },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }
                renamingGroup?.let { g ->
                    MobileInlineEditor(
                        value = g.name,
                        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.rename"),
                        onSave = { name ->
                            net.xinkong.furagent.shared.data.GroupStore.upsert(context.filesDir,
                                g.copy(name = name, updatedAt = System.currentTimeMillis()))
                            refreshGroups()
                            renamingGroup = null
                        },
                        onCancel = { renamingGroup = null },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }

                if (filtered.isEmpty()) {
                    val empty = searchQuery.isBlank()
                    PocoEmptyState(
                        icon = Icons.AutoMirrored.Filled.List,
                        title = if (empty) net.xinkong.furagent.shared.i18n.Localization.t("ui.no_conversations_yet") else net.xinkong.furagent.shared.i18n.Localization.t("ui.no_matches"),
                        subtitle = if (empty) net.xinkong.furagent.shared.i18n.Localization.t("ui.tap_at_top_right_to_create_a_conversation") else null,
                        modifier = Modifier.fillMaxWidth().weight(1f)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(filtered, key = { _, s -> s.id }) { index, s ->
                            var visible by remember { mutableStateOf(false) }
                            LaunchedEffect(Unit) {
                                delay((40L * index.coerceAtMost(10)).milliseconds)
                                visible = true
                            }
                            AnimatedVisibility(
                                visible = visible,
                                modifier = Modifier.animateItem(),
                                enter = fadeIn(furSpec(Motion.NORMAL_MS)) + slideInVertically(
                                    animationSpec = furSpec(Motion.EXPAND_MS),
                                    initialOffsetY = { it / 3 }
                                )
                            ) {
                                SessionRow(
                                    meta = s,
                                    isCurrent = s.id == currentId,
                                    selectMode = selectMode,
                                    isSelected = s.id in selectedIds,
                                    onToggleSelect = {
                                        selectedIds = if (s.id in selectedIds) selectedIds - s.id
                                        else selectedIds + s.id
                                    },
                                    onSelect = { onSelect(s.id) },
                                    onDelete = { onDelete(s.id) },
                                    onRenameCommit = { title -> onRename(s.id, title) },
                                    onExport = { onExport(s.id) },
                                    onDuplicate = { onDuplicate(s.id) },
                                    isPrimary = s.id == primaryId,
                                    onSetPrimary = { togglePrimary(s.id) },
                                    isPinned = s.pinned,
                                    onTogglePin = { togglePin(s.id, s.pinned) }
                                )
                            }
                        }
                        item { Spacer(Modifier.height(24.dp)) }
                    }
                }
            }
        }
    }

    pendingDeleteGroup?.let { g ->
        AlertDialog(
            onDismissRequest = { pendingDeleteGroup = null },
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete")) },
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete_confirm")) },
            confirmButton = {
                TextButton(onClick = {
                    net.xinkong.furagent.data.SessionStore.list(context)
                        .filter { it.groupId == g.id }
                        .forEach { net.xinkong.furagent.data.SessionStore.setGroup(context, it.id, "") }
                    net.xinkong.furagent.shared.data.GroupStore.dissolve(context.filesDir, g.id)
                    net.xinkong.furagent.shared.data.GroupStore.remove(context.filesDir, g.id)
                    if (selectedGroupId == g.id) selectedGroupId = null
                    refreshGroups()
                    onRefresh()
                    pendingDeleteGroup = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete")) }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteGroup = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) } }
        )
    }

    // 分组知识：列出 FurAgent 已有资料，勾选即归入本组。
    knowledgeGroup?.let { g ->
        val root = context.filesDir
        var docs by remember(g.id) {
            mutableStateOf(net.xinkong.furagent.shared.knowledge.KnowledgeIndex.readDocs(root))
        }
        AlertDialog(
            onDismissRequest = { knowledgeGroup = null },
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.knowledge_access")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.group.knowledge_desc"),
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    if (docs.isEmpty()) {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.no_knowledge"), fontSize = 12.sp)
                    } else {
                        docs.forEach { doc ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val target = if (doc.groupId == g.id) "" else g.id
                                        if (net.xinkong.furagent.shared.knowledge.KnowledgeIndex.setDocGroup(root, doc.id, target))
                                            docs = net.xinkong.furagent.shared.knowledge.KnowledgeIndex.readDocs(root)
                                    }
                                    .padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = doc.groupId == g.id,
                                    onCheckedChange = { checked ->
                                        val target = if (checked) g.id else ""
                                        if (net.xinkong.furagent.shared.knowledge.KnowledgeIndex.setDocGroup(root, doc.id, target))
                                            docs = net.xinkong.furagent.shared.knowledge.KnowledgeIndex.readDocs(root)
                                    }
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(doc.title, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val owner = if (doc.groupId.isEmpty())
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.group.owner_global")
                                    else groupList.firstOrNull { it.id == doc.groupId }?.name ?: doc.groupId
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.owner_prefix", owner), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { knowledgeGroup = null }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("common.close"))
                }
            }
        )
    }

    // 分组记忆：列出 FurAgent 已有记忆，勾选即归入本组。
    memoryGroup?.let { g ->
        var mems by remember(g.id) {
            mutableStateOf(net.xinkong.furagent.data.MemoryStore.list(context))
        }
        AlertDialog(
            onDismissRequest = { memoryGroup = null },
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.configure_memory")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.group.memory_desc"),
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    if (mems.isEmpty()) {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.no_memory"), fontSize = 12.sp)
                    } else {
                        mems.forEach { m ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val target = if (m.groupId == g.id) "" else g.id
                                        net.xinkong.furagent.data.MemoryStore.setGroup(context, m.id, target)
                                        mems = net.xinkong.furagent.data.MemoryStore.list(context)
                                    }
                                    .padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = m.groupId == g.id,
                                    onCheckedChange = { checked ->
                                        val target = if (checked) g.id else ""
                                        net.xinkong.furagent.data.MemoryStore.setGroup(context, m.id, target)
                                        mems = net.xinkong.furagent.data.MemoryStore.list(context)
                                    }
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(m.content, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val owner = if (m.groupId.isEmpty())
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.group.owner_global")
                                    else groupList.firstOrNull { it.id == m.groupId }?.name ?: m.groupId
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.owner_prefix", owner), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { memoryGroup = null }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("common.close"))
                }
            }
        )
    }
}

// 批次 20 UI 收口 EmptySessionsState 已合并到 PocoEmptyState（Glass.kt）。

// 会话行

// UI 统一 用 PocoCard 承载。选中态用 primary 描边包裹。

@Composable
private fun SessionRow(
    meta: SessionMeta,
    isCurrent: Boolean,
    selectMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelect: () -> Unit = {},
    onSelect: () -> Unit,
    onDelete: () -> Unit,
    onRenameCommit: (String) -> Unit,
    onExport: () -> Unit,
    onDuplicate: () -> Unit,
    isPrimary: Boolean = false,
    onSetPrimary: () -> Unit = {},
    isPinned: Boolean = false,
    onTogglePin: () -> Unit = {}
) {
    var showMenu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    val time = DateFormats.formatShortDateTime(meta.updatedAt)

    PocoCard(selectedBorder = isCurrent) {
        if (editing) {
            MobileInlineEditor(
                value = meta.title,
                onSave = { title -> onRenameCommit(title); editing = false },
                onCancel = { editing = false },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
        } else Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (selectMode) onToggleSelect()
                    else onSelect()
                }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onToggleSelect() },
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isPinned) {
                        Icon(Icons.Default.Favorite, net.xinkong.furagent.shared.i18n.Localization.t("ui.pinned"),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp).padding(end = 4.dp))
                    }
                    if (isPrimary) {
                        Icon(Icons.Default.NotificationsActive, net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.primary"),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp).padding(end = 4.dp))
                    }
                    Text(
                        meta.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    "$time · ${meta.messageCount} 条",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
            Box {
                IconButton(
                    onClick = { showMenu = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.more"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                CompactDropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.duplicate_conversation")) },
                        leadingIcon = {
                            Icon(
                                Icons.Default.ContentCopy,
                                null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        onClick = { showMenu = false; onDuplicate() }
                    )
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_markdown")) },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Share,
                                null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        onClick = { showMenu = false; onExport() }
                    )
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.rename")) },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Edit,
                                null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        onClick = { showMenu = false; editing = true }
                    )
                    CompactDropdownMenuItem(
                        text = { Text(if (isPinned) net.xinkong.furagent.shared.i18n.Localization.t("ui.unpin_conversation") else net.xinkong.furagent.shared.i18n.Localization.t("ui.pin_conversation")) },
                        leadingIcon = {
                            Icon(Icons.Default.Favorite, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        },
                        onClick = { showMenu = false; onTogglePin() }
                    )
                    CompactDropdownMenuItem(
                        text = {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t(
                                    if (isPrimary) "ui.wake.primary_unbind" else "ui.wake.primary_use_current"
                                ),
                                color = if (isPrimary) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface
                            )
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Default.NotificationsActive,
                                null,
                                tint = if (isPrimary) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        onClick = { showMenu = false; onSetPrimary() }
                    )
                    CompactDropdownMenuItem(
                        text = {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), color = MaterialTheme.colorScheme.error)
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Delete,
                                null,
                                tint = MaterialTheme.colorScheme.error
                            )
                        },
                        onClick = { showMenu = false; onDelete() }
                    )
                }
            }
        }
    }
}