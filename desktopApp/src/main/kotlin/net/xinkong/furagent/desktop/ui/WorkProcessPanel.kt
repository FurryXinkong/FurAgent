package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.PulsingDot
import net.xinkong.furagent.shared.ui.MessageRenderers

import net.xinkong.furagent.shared.ui.TreeBranch
import net.xinkong.furagent.shared.ui.ParallelGroupHeader

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.*

// ── 工作过程面板（从 ChatPage.kt 拆分）───────────────────────

@Composable
internal fun WorkProcessRow(
    group: ChatListItem.WorkProcess,
    onCopy: (ChatMessage) -> Unit,
    onReExecute: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit,
    liveReasoning: String = ""
) {
    // 标题统计缓存，避免每次重组重算
    val contentCount = remember(group.items) {
        group.items.count { it.type == "reasoning" || it.type == "text" }
    }
    CollapsiblePanel(
        accent = ToolColor(),
        isRunning = group.toolResultCount < group.toolCallCount,
        defaultExpanded = true,
        header = {
            Icon(
                Icons.Default.Build,
                contentDescription = null,
                tint = ToolColor(),
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                buildString {
                    append(net.xinkong.furagent.shared.i18n.Localization.t("ui.work_process"))
                    if (group.toolCallCount > 0) {
                        append(" · " + net.xinkong.furagent.shared.i18n.Localization.t("ui.n_tool_calls", group.toolCallCount))
                    }
                    if (contentCount > 0) {
                        append(" · " + net.xinkong.furagent.shared.i18n.Localization.t("ui.n_contents", contentCount))
                    }
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = TextPrimary()
            )
            if (group.durationMs > 0) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "· " + net.xinkong.furagent.shared.i18n.Localization.t("ui.elapsed_colon", formatDuration(group.durationMs)),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextMuted()
                )
            }
        }
    ) {
        WorkProcessItemList(
            items = group.items,
            onCopy = onCopy,
            onReExecute = onReExecute,
            onDelete = onDelete,
            onImageClick = onImageClick,
            liveReasoning = liveReasoning
        )
    }
}

/**
 * 工作过程 / 工具组共用的条目渲染。
 *
 * tool_call 与配对的 tool_result 合成一行紧凑条目；中间文字、思考各成一条；
 * 未配对的结果（中断、旧数据缺调用）也采用紧凑行 + 点击展开，不再是大卡片；
 * 子会话返回渲染为可点击入口（点击切入子会话）。
 */
@Composable
internal fun WorkProcessItemList(
    items: List<ChatMessage>,
    onCopy: (ChatMessage) -> Unit,
    onReExecute: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit,
    liveReasoning: String = ""
) {
    // 配对逻辑在 shared buildWorkProcessEntries（一次构建 + remember 缓存）
    val entries = remember(items) { buildWorkProcessEntries(items) }
    // 并行批次分段：同 parallelGroup 的条目收在一段，UI 上标出「并行 N」
    val runs = remember(entries) { buildWorkProcessRuns(entries) }
    runs.forEachIndexed { runIndex, run ->
        key(run.key) {
            if (!run.isParallel) {
                run.entries.forEach { e ->
                    key(e.main.id) {
                        AnimatedVisibility(
                            visible = true,
                            enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.NORMAL_MS))
                        ) {
                            TreeBranch(TextSecondary(), isLast = runIndex == runs.lastIndex) {
                                WorkProcessEntryRow(
                                    e = e, onCopy = onCopy, onReExecute = onReExecute,
                                    onDelete = onDelete, onImageClick = onImageClick
                                )
                            }
                        }
                    }
                }
            } else {
                AnimatedVisibility(
                    visible = true,
                    enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.NORMAL_MS))
                ) {
                    TreeBranch(TextSecondary(), isLast = runIndex == runs.lastIndex) {
                        Column(Modifier.fillMaxWidth()) {
                            ParallelGroupHeader(run.entries.size, AccentColor())
                            Column(Modifier.padding(start = 10.dp)) {
                                run.entries.forEach { e ->
                                    key(e.main.id) {
                                        WorkProcessEntryRow(
                                            e = e, onCopy = onCopy, onReExecute = onReExecute,
                                            onDelete = onDelete, onImageClick = onImageClick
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
    // 实时思考 流式生成中的思考挂在工具列表末尾（最后一个工具调用之后），
    // 点开就是完整流式内容。不再丢在气泡外面单独占一行。
    if (liveReasoning.isNotBlank()) {
        key("live_reasoning") {
            TreeBranch(TextSecondary(), isLast = true) {
                LiveReasoningStep(liveReasoning)
            }
        }
    }
}

/**
 * 实时思考条目：工作过程里正在流式生成的那一段。
 * 默认展开、内容随流增长，标题带呼吸点表示还在跑。
 */
@Composable
internal fun LiveReasoningStep(text: String) = MessageRenderers.LiveReasoningStep(
    text = text,
    arrowColor = TextSecondary(),
    accent = AccentColor(),
    bodyColor = TextSecondary()
)


/** 并行批次标题：告诉用户这 N 个工具是一起跑的，不是排队。 */

@Composable
private fun WorkProcessEntryRow(
    e: WorkProcessEntry,
    onCopy: (ChatMessage) -> Unit,
    onReExecute: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit
) {
    // 所有工作过程条目统一套自定义右键菜单：此前只有 tool_result 走
    // CopyableWorkItem，tool_call 与中间回复仍是 Compose 原生白色"复制"菜单
    // （跟随系统主题、且没有复制以外的操作）。外层统一包，子项不必各自处理。
    CopyableWorkItem(msg = e.main, onCopy = onCopy) {
        when (e.main.type) {
            "tool_call" -> WorkProcessToolItem(
                call = e.main, result = e.result, status = e.status,
                onCopy = onCopy, onReExecute = onReExecute,
                onDelete = onDelete, onImageClick = onImageClick
            )
            "tool_result" -> if (SubSessionInfo.isSubSession(e.main.content)) {
                SubSessionCard(e.main)
            } else {
                WorkProcessResultItem(
                    result = e.main, onCopy = onCopy, onDelete = onDelete, onImageClick = onImageClick
                )
            }
            "reasoning" -> ReasoningStep(e.main.content)
            else -> WorkProcessText(e.main)
        }
    }
}

/**
 * 工作过程里未配对的工具返回：一行紧凑展示，点击展开完整输出。
 */
@Composable
internal fun WorkProcessResultItem(
    result: ChatMessage,
    onCopy: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit
) {
    var expanded by remember(result.id) { mutableStateOf(false) }
    val failed = remember(result.content) { isToolFailure(result.content) }
    // 文件存在性探测必须在 IO 线程：早期在 remember 计算里同步 File.exists()，
    // 动画期间 Compose 每帧重组都会重做，UNC/网络盘会直接把 UI 事件线程卡死。
    var images by remember(result.content) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(result.content) {
        images = withContext(Dispatchers.IO) { ImagePathExtractor.extract(result.content) }
    }
    Column(Modifier.fillMaxWidth()) {
        Surface(
            color = CardColor(),
            shape = RoundedCornerShape(Radius.XS),
            border = BorderStroke(1.dp, BorderColor()),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.XS))
                // 整行点击展开；拖选文字时移动超过 slop 会 cancel tap，不冲突选择
                .clickable { expanded = !expanded }
        ) {
            SelectionContainer {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .background(if (failed) ErrorColor() else ResultColor(), CircleShape)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (failed) {
                        val reason = ProtocolDisplay.localizedFailureReason(result.content)
                        if (reason.isNotBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_reason", reason) else net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_result_failed")
                    } else net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_result"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary()
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.output_n_lines", toolResultLineCount(result.content)),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextSecondary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                    tint = TextSecondary(),
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .clickable { expanded = !expanded }
                )
            }
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.QUICK_MS)),
            exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
        ) {
            Column(
                Modifier.fillMaxWidth().padding(start = 18.dp, top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SelectionContainer {
                    Text(
                        net.xinkong.furagent.shared.util.ProtocolDisplay.localize(result.content),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextPrimary(),
                        lineHeight = 18.sp
                    )
                }
                if (images.isNotEmpty()) {
                    images.forEach { path ->
                        MessageImage(path) { onImageClick(path) }
                    }
                }
            }
        }
    }
}



/**
 * 工作过程内的单个工具调用（调用 + 返回配对），默认折叠为一行紧凑摘要。
 *
 * 折叠态：状态点 + 工具名 + 主参数摘要 + 「输出 N 行」。
 * 展开态：复用 MessageItemWithMenu 显示完整内容（含右键菜单）。
 */
@Composable
internal fun WorkProcessToolItem(
    call: ChatMessage,
    result: ChatMessage?,
    status: Boolean?,
    onCopy: (ChatMessage) -> Unit,
    onReExecute: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val (label, argSummary) = remember(call.content) { toolCallLabel(call.content) }
    Column(Modifier.fillMaxWidth()) {
        Surface(
            color = CardColor(),
            shape = RoundedCornerShape(Radius.XS),
            border = BorderStroke(1.dp, BorderColor()),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.XS))
                // 整行点击展开。用 detectTapGestures 而非 clickable：只在位移小于 slop 时
                // 触发 tap，拖选文字时自动取消、不吞 SelectionContainer 的 drag，两者共存。
                .pointerInput(call.id) { detectTapGestures(onTap = { expanded = !expanded }) }
        ) {
            SelectionContainer {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
            if (status != null) {
                Box(
                    Modifier
                        .size(10.dp)
                        .background(
                            if (status) ResultColor() else ErrorColor(),
                            CircleShape
                        )
                        .border(1.5.dp, if (status) ResultColor().copy(alpha = 0.3f) else ErrorColor().copy(alpha = 0.3f), CircleShape)
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                label,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (argSummary.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    argSummary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextSecondary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            // 失败状态加文字说明，红点对新手不自解释
            if (status == false) {
                val failReason = remember(result?.content) {
                    result?.content?.let { extractFailureReason(it) } ?: ""
                }
                Text(
                    if (failReason.isNotBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_reason", failReason) else net.xinkong.furagent.shared.i18n.Localization.t("ui.failed"),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = ErrorColor(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 6.dp).weight(1f, fill = false)
                )
            }
            Spacer(Modifier.width(4.dp))
            Icon(
                if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                tint = TextSecondary(),
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .clickable { expanded = !expanded }
            )
            }
            }
        }
        if (result != null || expanded) {
            // 子层树线：「输出 N 行」与展开详情作为工具节点的下一级
            val childLine = TextSecondary()
            Box(
                Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        val cx = 7.dp.toPx()
                        val cy = 9.dp.toPx()
                        val stroke = 2.dp.toPx()
                        val endY = if (expanded) size.height else cy
                        drawLine(childLine, Offset(cx, 0f), Offset(cx, endY), strokeWidth = stroke)
                        drawLine(
                            childLine,
                            Offset(cx, cy),
                            Offset(15.dp.toPx(), cy),
                            strokeWidth = stroke
                        )
                    }
                    .padding(start = 18.dp)
            ) {
                Column {
                    if (result != null) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.output_n_lines", toolResultLineCount(result.content)),
                            fontSize = 11.sp,
                            color = TextMuted(),
                            modifier = Modifier
                                .clip(RoundedCornerShape(Radius.MICRO))
                                .clickable { expanded = !expanded }
                                .padding(end = 6.dp, bottom = 2.dp)
                        )
                    }
                    AnimatedVisibility(
                        visible = expanded,
                        enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.QUICK_MS)),
                        exit = shrinkVertically(furSpec(Motion.NORMAL_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MessageItemWithMenu(
                                msg = call,
                                onCopy = onCopy,
                                onRegenerate = {},
                                onEditAndRegenerate = {},
                                onReExecute = onReExecute,
                                onContinue = {},
                                onDelete = onDelete,
                                onImageClick = onImageClick,
                                toolStatus = status
                            )
                            if (result != null) {
                                MessageItemWithMenu(
                                    msg = result,
                                    onCopy = onCopy,
                                    onRegenerate = {},
                                    onEditAndRegenerate = {},
                                    onReExecute = onReExecute,
                                    onContinue = {},
                                    onDelete = onDelete,
                                    onImageClick = onImageClick
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 工作过程内部的中间文字回复。
 *
 * 与普通消息气泡同款样式，默认限制 2 行，点击气泡展开/收起（右下倒三角指示）。
 */
@Composable
internal fun WorkProcessText(msg: ChatMessage) {
    var expanded by remember { mutableStateOf(false) }
    val needsCollapse = remember(msg.content) {
        shouldCollapseContent(msg.content)
    }
    Text(
        net.xinkong.furagent.shared.i18n.Localization.t("ui.intermediate_reply"),
        fontSize = 11.sp,
        color = TextMuted(),
        modifier = Modifier.padding(start = 8.dp, bottom = 2.dp)
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Surface(
            color = CardColor(),
            shape = RoundedCornerShape(Radius.MD),
            border = BorderStroke(1.dp, BorderColor()),
            modifier = Modifier
                .widthIn(max = 1000.dp)
                .clip(RoundedCornerShape(Radius.MD))
                // 不在整行挂 clickable：会吞掉 SelectionContainer 的拖选手势。
                // 展开由下方箭头 Icon 独立承担（见 needsCollapse 分支）。
        ) {
            Column(
                Modifier
                    .padding(horizontal = 16.dp, vertical = 11.dp)
                    // 大文本用更快 spring（近似瞬间完成），小文本保留流畅动画
                    .animateContentSize(
                        animationSpec = spring(
                            dampingRatio = 1f,
                            stiffness = if (msg.content.length > 8000) Spring.StiffnessHigh else Spring.StiffnessMediumLow
                        )
                    )
            ) {
                if (needsCollapse) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        val rotation by animateFloatAsState(
                            targetValue = if (expanded) 180f else 0f,
                            animationSpec = spring(dampingRatio = 0.7f, stiffness = 400f),
                            label = "wpChevron"
                        )
                        Icon(
                            Icons.Default.ExpandMore,
                            contentDescription = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                            tint = TextSecondary(),
                            modifier = Modifier
                                .size(16.dp)
                                .clip(CircleShape)
                                .clickable { expanded = !expanded }
                                .graphicsLayer { rotationZ = rotation }
                        )
                    }
                }
                // 始终用 MarkdownText（有 remember 缓存，解析只跑一次）
                // 大文本的真正瓶颈是 maxLines 限制，不是 markdown 解析
                //
                // 展开后不限行数：工具参数/结果必须完整可见，
                // 否则用户无法审计 AI 到底执行了什么（write_file 的 content、
                // execute_command 的 command 都可能很长）。
                SelectionContainer {
                    MarkdownText(
                        text = msg.content,
                        color = TextPrimary(),
                        maxLines = if (expanded) Int.MAX_VALUE else 2
                    )
                }
            }
        }
    }
}

/**
 * 思考过程
 */
@Composable
internal fun ReasoningStep(text: String) {
    var expanded by remember { mutableStateOf(false) }
    val lines = remember(text) { text.count { it == '\n' } + 1 }
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.MICRO))
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.wp_reasoning_line", lines),
                fontSize = 11.sp,
                color = TextMuted(),
                modifier = Modifier.padding(end = 6.dp, bottom = 2.dp)
            )
            Spacer(Modifier.weight(1f))
            Icon(
                if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                tint = TextSecondary(),
                modifier = Modifier.size(14.dp)
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = furSpec(Motion.NORMAL_MS),
                expandFrom = Alignment.Top
            ) + fadeIn(furSpec(Motion.QUICK_MS)),
            exit = shrinkVertically(
                animationSpec = furSpec(Motion.NORMAL_MS),
                shrinkTowards = Alignment.Top
            ) + fadeOut(furSpec(Motion.QUICK_MS))
        ) {
            Text(
                text,
                fontSize = 12.sp,
                color = TextSecondary(),
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            )
        }
    }
}