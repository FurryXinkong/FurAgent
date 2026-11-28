package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.KnowledgeNavItem
import net.xinkong.furagent.shared.ui.KnowledgeNavGroupTitle
import net.xinkong.furagent.shared.ui.FurDivider
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import net.xinkong.furagent.shared.ui.contextMenuAnchor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.openPathInSystem
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Shadow
import net.xinkong.furagent.shared.ui.Semantic
import net.xinkong.furagent.shared.ui.SemanticLevel
import net.xinkong.furagent.shared.ui.FurLevel
import net.xinkong.furagent.shared.ui.FurFilterBadge
import net.xinkong.furagent.shared.ui.FurFilterChip
import net.xinkong.furagent.shared.ui.FurInlineNotice
import net.xinkong.furagent.shared.ui.FurLevelBadge
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ui.Type
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.util.DateFormats
import java.awt.KeyboardFocusManager
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

/**
 * 日志页。
 *
 *  - 工具栏从 4 行压缩到 2 行：
 *      原 Row 3（复制可见 / 导出 / 刷新）拆解：
 *        · 导出 / 刷新 → 合并到 PageTitleBar.actions
 *        · 复制可见     → 合并到"选中状态条"（没选中时本来也用不上）
 *  - 水平 padding 从 28dp 统一到 Spacing.PAGE_H（32dp）
 *  - 日志行支持选中：单击 toggle；右键打开菜单；悬停高亮。
 *  - Ctrl+C：主窗口聚焦且当前有选中时，把选中日志（按显示顺序）复制到剪贴板。
 *
 * 其余不变：级别多选过滤、日期切换、自动滚动、清空、空状态。
 */
@Composable
fun LogsPage(
    settings: net.xinkong.furagent.desktop.data.DesktopSettings,
    onSettingsChange: (net.xinkong.furagent.desktop.data.DesktopSettings) -> Unit
) {
    val liveEntries by DesktopLogger.entries.collectAsState()
    val scope = rememberCoroutineScope()

    // 所有可选的日志级别（有序，决定 chip 显示顺序）
    val allLevels = remember {
        listOf(
            "DEBUG" to net.xinkong.furagent.shared.i18n.Localization.t("ui.debug"),
            "INFO" to net.xinkong.furagent.shared.i18n.Localization.t("ui.info"),
            "WARN" to net.xinkong.furagent.shared.i18n.Localization.t("ui.warning"),
            "ERROR" to net.xinkong.furagent.shared.i18n.Localization.t("ui.error")
        )
    }
    // 默认隐藏 DEBUG：自动同步的请求明细属于调试信息，默认视图聚焦状态变化。
    // 用 rememberSaveable 持久化：切换页面销毁 composition 后筛选条件不丢失。
    // 页面切换会销毁 composition，rememberSaveable 不保证保存；改由 DesktopSettings 落盘。
    var enabledLevels by remember { mutableStateOf(settings.logLevels) }
    var autoScroll by remember { mutableStateOf(settings.logAutoScroll) }
    var selectedDate by remember { mutableStateOf(settings.logDate) }
    var fileEntries by remember { mutableStateOf<List<DesktopLogger.Entry>>(emptyList()) }
    var availableDates by remember { mutableStateOf<List<String>>(emptyList()) }
    var refreshKey by remember { mutableIntStateOf(0) }

    // 选中的日志行 id
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 右键菜单归属的行 id
    // 清空二次确认（不可逆操作，与手机端对齐）
    var showClearConfirm by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    // 归档文件读取失败时显示内联条（可重试），不弹模态。
    var loadError by remember { mutableStateOf<String?>(null) }
    // 自动滚动的「行为暂停」：不改 Switch 状态，只暂停跟随。
    var autoScrollSuspended by remember { mutableStateOf(false) }

    LaunchedEffect(enabledLevels, selectedDate, autoScroll) {
        if (settings.logLevels != enabledLevels ||
            settings.logDate != selectedDate ||
            settings.logAutoScroll != autoScroll
        ) {
            onSettingsChange(settings.copy(
                logLevels = enabledLevels,
                logDate = selectedDate,
                logAutoScroll = autoScroll
            ))
        }
    }

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val primaryInk = if (isDark) Semantic.DarkPrimaryInk else Semantic.LightPrimaryInk

    LaunchedEffect(refreshKey) {
        availableDates = withContext(Dispatchers.IO) { DesktopLogger.listLogDates() }
    }

    LaunchedEffect(selectedDate, refreshKey) {
        if (selectedDate == null) {
            loadError = null
            fileEntries = emptyList()
        } else {
            try {
                fileEntries = withContext(Dispatchers.IO) { DesktopLogger.loadFromFile(selectedDate!!) }
                loadError = null
            } catch (e: Exception) {
                fileEntries = emptyList()
                loadError = (e.message ?: Localization.t("ui.load_logs_failed")).take(120)
            }
        }
    }

    val sourceEntries = if (selectedDate == null) liveEntries else fileEntries

    // 按 enabledLevels 过滤
    val filtered = remember(sourceEntries, enabledLevels) {
        sourceEntries.filter { it.level in enabledLevels }
    }

    // 隐藏调试明细计数：单次遍历并缓存，流式日志下不反复 count。
    val hiddenDebugCount by remember(sourceEntries) {
        derivedStateOf { sourceEntries.count { it.level == "DEBUG" } }
    }

    // 数据源 / 筛选变化时清空选中并解除自动滚动暂停，避免索引错位。
    LaunchedEffect(selectedDate, enabledLevels, refreshKey) {
        selectedIds = emptySet()
        autoScrollSuspended = false
    }

    val src = selectedDate ?: "live"

    /**
     * 行 id。
     *
     * 用 数据源 + 显示索引 + 时间戳 + 级别 + tag 拼。
     * 索引保证同一毫秒内两条完全相同日志也能区分。
     */
    fun rowIdOf(index: Int, e: DesktopLogger.Entry): String =
        "$src|$index|${e.timestamp}|${e.level}|${e.tag}"

    /**
     * 当前可见列表里被选中的日志（按显示顺序）。
     *
     * 性能 用 remember 缓存：selectedIds / filtered 不变时直接复用，
     * 避免每次重组都全表扫描（日志 1000 条时每帧扫 1000 次字符串拼接）。
     */
    val selectedEntries by remember(filtered, selectedIds) {
        derivedStateOf {
            filtered.filterIndexed { index, e -> rowIdOf(index, e) in selectedIds }
        }
    }

    fun allVisibleIds(): Set<String> =
        filtered.indices.mapTo(mutableSetOf()) { rowIdOf(it, filtered[it]) }

    fun copySelected(): Boolean {
        val picked = selectedEntries
        if (picked.isEmpty()) return false
        if (picked.size > 200) ToastBus.info(Localization.t("ui.copying"))
        val ok = SafeClipboard.setText(picked.joinToString("\n") { DesktopLogger.formatLine(it) })
        if (ok) {
            selectedIds = emptySet()
            ToastBus.info(Localization.t("ui.copied_logs", picked.size))
        } else {
            ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_failed_clipboard_busy"))
        }
        return ok
    }

    // 复制当前筛选后可见的全部日志
    fun copyVisible(): Boolean {
        if (filtered.isEmpty()) return false
        if (filtered.size > 200) ToastBus.info(Localization.t("ui.copying"))
        val ok = SafeClipboard.setText(filtered.joinToString("\n") { DesktopLogger.formatLine(it) })
        if (ok) ToastBus.info(Localization.t("ui.copied_logs", filtered.size))
        else ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_failed_clipboard_busy"))
        return ok
    }

    // 导出当前数据源的全部日志为 Markdown
    fun exportMarkdown() {
        val label = selectedDate ?: Localization.t("ui.all_logs")
        // 所见即所得：导出范围 = 当前级别筛选后的可见集合，而非数据源全量。
        val entries = filtered
        if (entries.isEmpty()) {
            ToastBus.warn(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_logs_to_export"))
            return
        }
        val f = DesktopLogger.exportMarkdown(label, entries)
        if (f != null) {
            selectedIds = emptySet()
            ToastBus.info(Localization.t("ui.exported_to", f.absolutePath), actionLabel = Localization.t("ui.open_folder")) {
                openPathInSystem(f.parent)
            }
        } else ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_failed"))
    }

    // ---- 全局 Ctrl+C：复制选中日志 ----
    val hasSelection by rememberUpdatedState(selectedIds.isNotEmpty())
    val copyAction by rememberUpdatedState { copySelected() }
    DisposableEffect(Unit) {
        val fkm = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val dispatcher = object : java.awt.KeyEventDispatcher {
            override fun dispatchKeyEvent(e: KeyEvent): Boolean {
                if (e.id != KeyEvent.KEY_PRESSED) return false
                if (e.keyCode != KeyEvent.VK_C) return false
                if ((e.modifiersEx and InputEvent.CTRL_DOWN_MASK) == 0) return false
                if (!hasSelection) return false
                // 只在主窗口处于激活状态时接管，避免抢别处的 Ctrl+C
                val active = fkm.activeWindow
                return !(active == null || active !== MainWindowHolder.currentWindow()) && copyAction()
            }
        }
        fkm.addKeyEventDispatcher(dispatcher)
        onDispose { fkm.removeKeyEventDispatcher(dispatcher) }
    }

    Column(Modifier.fillMaxSize()) {
        // 导出 / 刷新 移到标题栏；原来的 Row 3 删除
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.logs"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_entries_showing_p_p2", sourceEntries.size, filtered.size) +
                    if (selectedDate == null) " · " + net.xinkong.furagent.shared.i18n.Localization.t("ui.live") else " · $selectedDate",
            actions = {
                SecondaryButton(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_md")) { exportMarkdown() }
                SecondaryButton(net.xinkong.furagent.shared.i18n.Localization.t("common.refresh")) { refreshKey++ }
                // 危险操作收进溢出菜单，避免与导出/刷新同级抢注意力
                Box {
                    IconActionButton(
                        icon = Icons.Default.MoreVert,
                        onClick = { showOverflowMenu = true },
                        contentDescription = Localization.t("ui.more_options")
                    )
                    CompactDropdownMenu(
                        expanded = showOverflowMenu,
                        onDismissRequest = { showOverflowMenu = false },
                        containerColor = CardColor()
                    ) {
                        CompactDropdownMenuItem(
                            text = {
                                Text(Localization.t("ui.clear_logs"), fontSize = Type.Button, color = ErrorColor())
                            },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp), tint = ErrorColor())
                            },
                            onClick = {
                                showOverflowMenu = false
                                showClearConfirm = true
                            }
                        )
                    }
                }
            }
        )

        // ===== 清空二次确认（与手机端对齐）=====
        if (showClearConfirm) {
            ConfirmDialog(
                title = if (selectedDate == null) Localization.t("ui.clear_live_logs")
                else Localization.t("ui.clear_log_file", selectedDate ?: ""),
                message = if (selectedDate == null) Localization.t("ui.only_clears_live_logs_held_in_memory_does_not_affect_saved_f")
                else Localization.t("ui.clear_log_file_warning", selectedDate ?: ""),
                confirmText = Localization.t("ui.confirm_clear"),
                danger = true,
                onConfirm = {
                    if (selectedDate == null) DesktopLogger.clear()
                    else {
                        DesktopLogger.clearFiles()
                        refreshKey++
                        selectedDate = null
                    }
                    selectedIds = emptySet()
                    autoScrollSuspended = false
                    showClearConfirm = false
                },
                onDismiss = { showClearConfirm = false }
            )
        }

        Row(Modifier.weight(1f)) {
            // 左侧筛选导航：与知识库/设置页同一套分组栏，替代原先顶部 3 条控制栏。
            Column(
                Modifier
                    .width(180.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(horizontal = 8.dp, vertical = 12.dp)
            ) {
                KnowledgeNavGroupTitle(Localization.t("ui.filter_by_date"))
                KnowledgeNavItem(
                    label = Localization.t("ui.live"),
                    icon = Icons.Default.Description,
                    selected = selectedDate == null,
                    onClick = { selectedDate = null }
                )
                availableDates.forEach { date ->
                    KnowledgeNavItem(
                        label = date,
                        icon = Icons.Default.History,
                        selected = selectedDate == date,
                        onClick = { selectedDate = date }
                    )
                }
                if (availableDates.isEmpty()) {
                    Text(
                        Localization.t("ui.no_history_logs"),
                        fontSize = Type.Caption,
                        color = TextMuted(),
                        modifier = Modifier.padding(start = 12.dp, top = 8.dp)
                    )
                }

                Spacer(Modifier.height(12.dp))
                FurDivider()
                KnowledgeNavGroupTitle(Localization.t("ui.filter_by_level"))
                allLevels.forEach { (key, label) ->
                    val selected = key in enabledLevels
                    KnowledgeNavItem(
                        label = label,
                        selected = selected,
                        onClick = {
                            enabledLevels = if (selected) enabledLevels - key else enabledLevels + key
                        }
                    )
                }
                Spacer(Modifier.weight(1f))
                FurDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(Localization.t("ui.auto_scroll"), fontSize = Type.BodyS,
                        color = TextSecondary(), modifier = Modifier.weight(1f))
                    Switch(
                        checked = autoScroll,
                        onCheckedChange = { autoScroll = it },
                        colors = glassSwitchColors()
                    )
                }
            }

            // 右侧内容：选中条 + 错误提示 + 日志列表
            Column(Modifier.weight(1f).fillMaxHeight()) {
        val listState = rememberLazyListState()
        Box(
            Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            if (filtered.isEmpty()) {
                EmptyLogsState(
                    isEmpty = sourceEntries.isEmpty(),
                    allHidden = sourceEntries.isNotEmpty() && enabledLevels.isEmpty(),
                    isArchive = selectedDate != null,
                    levelCount = enabledLevels.size,
                    onShowAll = { enabledLevels = allLevels.map { it.first }.toSet() }
                )
            } else {
                // 外层 key 保证切数据源时整体重建
                key(selectedDate, enabledLevels, refreshKey) {
                    // 自动滚动暂停采用像素阈值 + 滞后区：距底 >80dp 进入暂停、≤40dp 恢复跟随。
                    // 距底像素 = 末尾可见项底部超出视口的部分 + 其下尚未布局项的估算高度；
                    // 内容不足一屏时差值为负、归零，不会误暂停。Switch 的 checked 状态始终不变。
                    val density = LocalDensity.current
                    val suspendEnterPx = with(density) { 80.dp.toPx() }
                    val suspendExitPx = with(density) { 40.dp.toPx() }
                    val distanceFromBottomPx by remember {
                        derivedStateOf {
                            val layout = listState.layoutInfo
                            val visible = layout.visibleItemsInfo
                            val last = visible.lastOrNull()
                            if (last == null || layout.totalItemsCount == 0) {
                                0f
                            } else {
                                val itemsBelow = layout.totalItemsCount - 1 - last.index
                                val overflowPx = ((last.offset + last.size) - layout.viewportEndOffset).toFloat()
                                val avgItemPx = if (visible.size >= 2) {
                                    ((visible.last().offset + visible.last().size - visible.first().offset)
                                        .toFloat() / visible.size).coerceAtLeast(1f)
                                } else {
                                    last.size.toFloat().coerceAtLeast(1f)
                                }
                                (overflowPx + itemsBelow * avgItemPx).coerceAtLeast(0f)
                            }
                        }
                    }
                    // 首次进入直接置底，不受距离阈值造成的「自动暂停」影响。
                    var initialJumpDone by remember(selectedDate, enabledLevels, refreshKey) {
                        mutableStateOf(false)
                    }
                    LaunchedEffect(initialJumpDone, filtered.size) {
                        if (!initialJumpDone && filtered.isNotEmpty()) {
                            listState.scrollToItem(filtered.size - 1)
                            initialJumpDone = true
                        }
                    }

                    LaunchedEffect(distanceFromBottomPx, autoScroll) {
                        if (!autoScroll) return@LaunchedEffect
                        if (!autoScrollSuspended && distanceFromBottomPx > suspendEnterPx) {
                            autoScrollSuspended = true
                        } else if (autoScrollSuspended && distanceFromBottomPx <= suspendExitPx) {
                            autoScrollSuspended = false
                        }
                    }

                    LaunchedEffect(selectedDate, enabledLevels, filtered.size, autoScroll) {
                        if (autoScroll && !autoScrollSuspended && filtered.isNotEmpty()) {
                            try {
                                listState.scrollToItem(filtered.size - 1)
                            } catch (_: Exception) {
                                ensureActive()
                            }
                        }
                    }

                    ScrollableLazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            horizontal = Spacing.PAGE_H,
                            vertical = Spacing.SM,
                        ),
                        verticalArrangement = Arrangement.spacedBy(Spacing.XS)
                    ) {
                        // 用 count + 索引作为 key。
                        // 同一毫秒内两条完全相同日志会撞 key，加 index 保证 100% 唯一。
                        items(
                            count = filtered.size,
                            key = { index -> rowIdOf(index, filtered[index]) }
                        ) { index ->
                            val entry = filtered[index]
                            val id = rowIdOf(index, entry)
                            val menu = rememberContextMenuState()
                            Box(menu.anchor().then(menu.sourceModifier())) {
                                LogRow(
                                    entry = entry,
                                    menu = menu,
                                    selected = id in selectedIds,
                                    onToggleSelect = {
                                        selectedIds = if (id in selectedIds) selectedIds - id
                                        else selectedIds + id
                                    },
                                    onRightClick = { x, y ->
                                        // 右键未选中的行：选中收敛到这一行（与文件列表一致）
                                        if (id !in selectedIds) selectedIds = setOf(id)
                                        menu.onPointer(x, y)
                                    }
                                )

                                CompactContextMenu(
                                    expanded = menu.expanded,
                                    onDismiss = {
                                        menu.dismiss()
                                                        },
                                    offset = menu.position.offset
                                ) {
                                    Item(
                                        label = net.xinkong.furagent.shared.i18n.Localization.t("common.copy"),
                                        icon = Icons.Default.ContentCopy,
                                        onClick = {
                                            menu.dismiss()
                                            copySelected()
                                        }
                                    )
                                    Item(
                                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_all_visible"),
                                        icon = Icons.Default.ContentCopy,
                                        onClick = {
                                            menu.dismiss()
                                            copyVisible()
                                        }
                                    )
                                    Item(
                                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_all_visible"),
                                        icon = Icons.Default.SelectAll,
                                        onClick = {
                                            menu.dismiss()
                                            selectedIds = allVisibleIds()
                                        }
                                    )
                                    Item(
                                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.deselect"),
                                        icon = Icons.Default.Close,
                                        onClick = {
                                            menu.dismiss()
                                            selectedIds = emptySet()
                                        }
                                    )
                                }
                            
                            }
                        }
                    }
                }
            }
            // 回到最新浮片：自动滚动仍开启、但用户上滚暂停跟随时出现。
            if (autoScroll && autoScrollSuspended && filtered.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = Spacing.PAGE_H, bottom = Spacing.XL)
                        .clip(RoundedCornerShape(Radius.SM))
                        .background(
                            MaterialTheme.colorScheme.surface.copy(
                                alpha = if (isDark) 0.95f else 0.94f
                            )
                        )
                        .border(
                            0.5.dp, BorderColor().copy(alpha = 0.5f),
                            RoundedCornerShape(Radius.SM)
                        )
                        .shadow(
                            Shadow.MD, RoundedCornerShape(Radius.SM),
                            ambientColor = ShadowColor(), spotColor = ShadowColor()
                        )
                        .clickable {
                            autoScrollSuspended = false
                            scope.launch {
                                try {
                                    listState.scrollToItem(filtered.size - 1)
                                } catch (_: Exception) {
                                    // 列表重建竞态时保持当前视点，不重试
                                }
                            }
                        }
                        .padding(horizontal = Spacing.MD, vertical = Spacing.XS),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("↓", fontSize = Type.BodyS, color = primaryInk)
                        Spacer(Modifier.width(Spacing.SM))
                        Text(Localization.t("ui.back_to_latest"), fontSize = Type.BodyS, color = primaryInk)
                    }
                }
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
    onShowAll: () -> Unit
) {
    // 三类空状态：真的没有日志 / 全级别被隐藏 / 筛选后无匹配。
    val filtered = !isEmpty && !allHidden
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier
                .size(96.dp)
                .clip(CircleShape)
                .background(AccentColor().copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Terminal,
                contentDescription = null,
                tint = TextMuted(),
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
            color = TextSecondary()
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
            color = TextMuted()
        )
        if (allHidden || filtered) {
            Spacer(Modifier.height(Spacing.LG))
            TextButtonInline(text = Localization.t("ui.levels_show_all"), enabled = true, onClick = onShowAll)
        }
    }
}


// Chip 组件 —— 统一复用公共库 GlassChip（Glass.kt），不再本地手搓

@Composable
private fun TextButtonInline(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val ink = if (furIsDark()) Semantic.DarkPrimaryInk else Semantic.LightPrimaryInk
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = Spacing.SM, vertical = Spacing.XS),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = Type.Caption,
            color = if (enabled) ink else TextMuted().copy(alpha = 0.38f),
            fontWeight = FontWeight.Medium
        )
    }
}

/** 桌面主题明暗：语义色只从这一处判断。 */
@Composable
private fun furIsDark(): Boolean = furColors().isDark

// 日志行

/**
 * 单行日志。
 *
 * 交互（与状态面板的本机文件行一致）：
 *   - 左键单击：toggle 选中
 *   - 右键：打开右键菜单
 *   - 悬停：轻微高亮
 */
@Composable
private fun LogRow(
    entry: DesktopLogger.Entry,
    menu: ContextMenuState,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onRightClick: (Float, Float) -> Unit
) {
    val time = remember(entry.timestamp) { DateFormats.formatTimeMs(entry.timestamp) }
    val rowSelected = selected
    val dark = furIsDark()
    val ink = if (dark) Semantic.DarkPrimaryInk else Semantic.LightPrimaryInk
    // 级别只看显式 level，tag 只作次要文本；CRASH 由 tag/level 共同识别。
    val level = FurLevel.fromEntry(entry.level, entry.tag)
    val semantic = SemanticLevel.of(level, dark)
    var expanded by remember(entry.timestamp, entry.tag, entry.message) { mutableStateOf(false) }
    val shouldCollapse = entry.message.length > 2000

    val interaction = remember { MutableInteractionSource() }
    val focusSource = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by focusSource.collectIsFocusedAsState()
    // 不再整行级别染色：透明 / hover / 选中三态，级别色只在 badge 上。
    val bg by animateColorAsState(
        targetValue = when {
            selected -> ink.copy(alpha = 0.10f)
            hovered -> CardHoverColor().copy(alpha = 0.6f)
            else -> Color.Transparent
        },
        animationSpec = furSpec(Motion.QUICK_MS),
        label = "logRowBg"
    )

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.XS))
            .background(bg)
            .drawBehind {
                // 选中态：左侧 2dp 指示条，不叠加描边。
                if (selected) {
                    drawRect(
                        color = ink,
                        size = Size(2.dp.toPx(), size.height)
                    )
                }
                // 键盘焦点：2dp 外圈，不只靠颜色变化表示焦点。
                if (focused) {
                    drawRect(
                        color = ink,
                        style = Stroke(width = 2.dp.toPx()),
                        size = Size(size.width, size.height)
                    )
                }
            }
            .hoverable(interaction)
            .then(menu.sourceModifier())
            .pointerInput(entry.timestamp, entry.message) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type != PointerEventType.Press) continue
                        val isRight = try {
                            event.buttons.isSecondaryPressed
                        } catch (_: Throwable) {
                            false
                        }
                        if (isRight) {
                            val change = event.changes.firstOrNull()
                            onRightClick(change?.position?.x ?: 0f, change?.position?.y ?: 0f)
                        } else onToggleSelect()
                    }
                }
            }
            .focusable(interactionSource = focusSource)
            .onKeyEvent { keyEvent ->
                if (keyEvent.type == KeyEventType.KeyUp &&
                    (keyEvent.key == Key.Enter || keyEvent.key == Key.Spacebar)
                ) {
                    onToggleSelect()
                    true
                } else false
            }
            .semantics {
                role = Role.Checkbox
                set(SemanticsProperties.Selected, rowSelected)
                set(
                    SemanticsProperties.ContentDescription,
                    listOf(
                        Localization.t(level.labelKey) + ", " + time + ", " + entry.tag + ", " + entry.message.take(40)
                    )
                )
            }
            .padding(horizontal = Spacing.MD, vertical = Spacing.XS),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            time,
            fontSize = Type.MonoSmall,
            fontFamily = FontFamily.Monospace,
            color = TextMuted(),
            modifier = Modifier.widthIn(64.dp, 96.dp)
        )
        Box(Modifier.width(56.dp)) {
            FurLevelBadge(level = level, label = Localization.t(level.labelKey))
        }
        Text(
            entry.tag,
            fontSize = Type.MonoSmall,
            fontFamily = FontFamily.Monospace,
            color = ink,
            modifier = Modifier.widthIn(60.dp, 120.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(Spacing.SM))
        Column(Modifier.weight(1f)) {
            Text(
                text = if (shouldCollapse && !expanded) entry.message.take(2000) else entry.message,
                fontSize = Type.MonoSmall,
                fontFamily = FontFamily.Monospace,
                color = TextPrimary(),
                lineHeight = Type.LineHeightLog,
                maxLines = if (shouldCollapse && !expanded) 3 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis
            )
            if (shouldCollapse) {
                Text(
                    text = if (expanded) Localization.t("common.collapse")
                           else Localization.t("ui.expand_all_chars", entry.message.length),
                    fontSize = Type.Caption,
                    color = ink,
                    modifier = Modifier
                        .padding(top = Spacing.XS)
                        .clickable { expanded = !expanded }
                )
            }
        }
    }
}
