package net.xinkong.furagent.shared.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.PlanTasks

/**
 * 对话内富内容块：把 AI 回复里的图表渲染成卡片。
 *
 * 图表格式刻意用极简纯文本（不引 JSON 解析），AI 容易写对：
 * ```chart
 * bar|季度营收
 * Q1:12
 * Q2:19
 * Q3:15
 * ```
 * 支持 bar / line / pie。
 *
 * 注意：任务清单**不在这里渲染**。它属于聊天页顶层功能区（与输入框同层），
 * 由 [TaskProgressBanner] 承载；早期塞在 AI 气泡尾部会导致手机端被挤到
 * 气泡外侧最右边、宽度趋近于零而完全看不见。
 *
 * 双端共用：Android 走 RichMessageText，桌面走 MessageComponents。
 */
private data class ChartData(
    val type: String,
    val title: String,
    val labels: List<String>,
    val values: List<Float>
)

private val CHART = Regex("```chart\\s*\\n([\\s\\S]*?)```")

private fun parseChart(body: String): ChartData? {
    val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return null
    val head = lines[0].split("|", limit = 2)
    val type = head[0].lowercase()
    val title = head.getOrElse(1) { "" }
    val pairs = lines.drop(1).mapNotNull { line ->
        val idx = line.indexOf(':')
        if (idx <= 0) return@mapNotNull null
        val value = line.substring(idx + 1).trim().toFloatOrNull() ?: return@mapNotNull null
        line.substring(0, idx).trim() to value
    }
    if (pairs.isEmpty()) return null
    return ChartData(type, title, pairs.map { it.first }, pairs.map { it.second })
}

/** 把富内容块从正文里去掉，避免 Markdown 又把原始代码块显示一遍。 */
fun stripInlineBlocks(text: String): String =
    CHART.replace(PlanTasks.strip(PlanTasks.stripStreaming(text)), "").trim()

@Composable
fun InlineBlocks(content: String, modifier: Modifier = Modifier) {
    val charts = remember(content) {
        CHART.findAll(content).mapNotNull { parseChart(it.groupValues[1]) }.toList()
    }
    if (charts.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        charts.forEach { ChartCard(it) }
    }
}

/**
 * 任务进度常驻条 —— 聊天页顶层功能区，与输入框同层，不随消息列表滚动。
 *
 * 粘滞策略（修复「计划执行到一半 UI 突然消失」）：
 *  - 扫描**全量**会话历史。早期只扫最后 40 条，而一轮并行工具会产生十几条
 *    tool_call / tool_result，几轮就把带清单的 assistant 消息挤出窗口；
 *  - 某一轮没解析到清单（纯工具调用、流式代码块未闭合、模型漏写）时，
 *    保留上一次的进度继续显示，不再直接隐藏；
 *  - 用户可手动关闭（× 暂缓）、或切换会话清空；
 *  - 全部完成后短暂展示「全部完成」，随后自动淡出——任务已经结束，
 *    不该让完成态横幅长期占着输入框上方（用户反馈）。自动淡出有过渡动画，
 *    不是瞬间消失，不会误判为「执行中消失」。
 *
 * 底色用不透明 surfaceContainerHigh + 描边：早期用半透明 surfaceVariant 叠在
 * 玻璃输入卡片上，两层透明叠加导致文字发虚、几乎看不清。
 */
@Composable
fun TaskProgressBanner(
    historyTexts: List<String>,
    sessionKey: String = "",
    modifier: Modifier = Modifier
) {
    val parsed = remember(historyTexts) { PlanTasks.latestForUi(historyTexts) }

    // 粘滞：只在解析到新清单时更新；解析不到时保持上一次进度。
    var sticky by remember(sessionKey) { mutableStateOf<List<PlanTasks.Task>>(emptyList()) }
    LaunchedEffect(sessionKey, parsed) {
        if (parsed.isNotEmpty()) sticky = parsed
    }
    // sessionKey 为空（新会话未落库）时禁用粘滞：两个不同会话都传 "" 会串台。
    val tasks = if (sessionKey.isBlank()) parsed
        else parsed.ifEmpty { sticky }
    if (tasks.isEmpty()) return
    // 用内容签名区分「同一份清单」：× 暂缓后这份清单不再自动重现，
    // 直到用户点小角标恢复、或 AI 输出了新清单（签名变化）。
    val signature = tasks.joinToString("|") { "${it.status.name}:${it.title}" }
    var snoozedSignature by remember(sessionKey) { mutableStateOf<String?>(null) }
    var expanded by remember(sessionKey) { mutableStateOf(false) }
    val total = tasks.size
    val done = tasks.count { it.status == PlanTasks.Status.DONE }
    val allDone = done == total

    // 全部完成：短暂展示成功态后自动淡出，不再长期占用输入框上方空间。
    // 按 sessionKey+签名记忆，切换清单/会话后重新计时。
    var autoHidden by remember(sessionKey, signature) { mutableStateOf(false) }
    LaunchedEffect(allDone, signature) {
        if (allDone) {
            kotlinx.coroutines.delay(2400)
            autoHidden = true
        }
    }

    // 暂缓态：留一个极小的角标，点它恢复显示完整横幅。
    if (signature == snoozedSignature) {
        // 自绘 hover + 显式 clip：默认矩形 ripple 会溢出圆角（截图反馈的选中越框）。
        val badgeInteraction = remember { MutableInteractionSource() }
        val badgeHovered by badgeInteraction.collectIsHoveredAsState()
        val badgeBg by animateColorAsState(
            targetValue = if (badgeHovered)
                MaterialTheme.colorScheme.surfaceContainerHighest
            else MaterialTheme.colorScheme.surfaceVariant,
            animationSpec = Motion.timed(Motion.QUICK_MS, LocalReducedMotion.current),
            label = "taskBadgeHover"
        )
        Text(
            "任务 $done/$total · 已暂缓（点此恢复）",
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(badgeBg)
                .clickable(
                    interactionSource = badgeInteraction,
                    indication = null
                ) { snoozedSignature = null; expanded = true }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
        return
    }

    val current = tasks.firstOrNull { it.status == PlanTasks.Status.DOING }
        ?: tasks.firstOrNull { it.status == PlanTasks.Status.PENDING }
    val ratio = if (total > 0) done.toFloat() / total else 0f
    // 进度条平滑推进：每完成一项不再硬跳，300ms 补间。
    val animatedRatio by animateFloatAsState(
        targetValue = ratio,
        animationSpec = Motion.timed(300, LocalReducedMotion.current),
        label = "taskProgress"
    )

    val shape = RoundedCornerShape(12.dp)
    val bg = MaterialTheme.colorScheme.surfaceContainerHigh
    // 自绘 hover 底色：关闭默认 indication（矩形 ripple 会越出圆角），并裁剪整卡（诉求 #2）。
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val hoverBg by animateColorAsState(
        targetValue = if (hovered) MaterialTheme.colorScheme.surfaceContainerHighest else bg,
        animationSpec = Motion.timed(Motion.QUICK_MS, LocalReducedMotion.current),
        label = "taskBannerHover"
    )
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val accent = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val track = MaterialTheme.colorScheme.surfaceVariant

    AnimatedVisibility(
        visible = !autoHidden,
        enter = fadeIn(Motion.timed(Motion.NORMAL_MS, LocalReducedMotion.current)) +
            expandVertically(Motion.timed(Motion.EXPAND_MS, LocalReducedMotion.current)),
        exit = fadeOut(Motion.timed(Motion.NORMAL_MS, LocalReducedMotion.current)) +
            shrinkVertically(Motion.timed(Motion.EXPAND_MS, LocalReducedMotion.current))
    ) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(hoverBg)
            .border(1.dp, borderColor, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null
            ) { expanded = !expanded }
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                if (allDone) net.xinkong.furagent.shared.i18n.Localization.t("ui.all_done") else "任务  $done/$total",
                fontSize = 12.sp,
                color = accent
            )
            Text(
                text = current?.let { "▶ ${it.title}" } ?: net.xinkong.furagent.shared.i18n.Localization.t("ui.all_done_2"),
                fontSize = 11.sp,
                color = muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                fontSize = 11.sp,
                color = accent
            )
            // 独立命中区 ≥48dp（WCAG 2.5.8），与整卡展开点击互不吞事件。
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { snoozedSignature = signature },
                contentAlignment = Alignment.Center
            ) {
                Text("×", fontSize = 18.sp, color = muted)
            }
        }
        Spacer(Modifier.height(7.dp))
        Canvas(modifier = Modifier.fillMaxWidth().height(4.dp)) {
            drawRect(color = track, size = Size(size.width, size.height))
            drawRect(
                color = accent,
                topLeft = Offset.Zero,
                size = Size(size.width * animatedRatio, size.height)
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(Motion.timed(Motion.EXPAND_MS, LocalReducedMotion.current)) +
                fadeIn(Motion.timed(Motion.NORMAL_MS, LocalReducedMotion.current)),
            exit = shrinkVertically(Motion.timed(Motion.NORMAL_MS, LocalReducedMotion.current)) +
                fadeOut(Motion.timed(Motion.QUICK_MS, LocalReducedMotion.current))
        ) {
            Column {
                Spacer(Modifier.height(8.dp))
                TaskLines(tasks)
            }
        }
    }
    }
}

@Composable
private fun TaskLines(tasks: List<PlanTasks.Task>) {
    val done = MaterialTheme.colorScheme.primary
    val doing = MaterialTheme.colorScheme.primary
    val pending = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        tasks.forEach { task ->
            val mark = when (task.status) {
                PlanTasks.Status.DONE -> "✓"
                PlanTasks.Status.DOING -> "▶"
                PlanTasks.Status.PENDING -> "○"
            }
            val color = when (task.status) {
                PlanTasks.Status.DONE -> done
                PlanTasks.Status.DOING -> doing
                PlanTasks.Status.PENDING -> pending
            }
            Text(
                "$mark  ${task.title}", fontSize = 12.sp, color = color,
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ChartCard(chart: ChartData) {
    val accent = MaterialTheme.colorScheme.primary
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val bg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        if (chart.title.isNotBlank()) {
            Text(chart.title, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(8.dp))
        }
        if (chart.values.isEmpty()) return@Column
        Canvas(modifier = Modifier.fillMaxWidth().height(120.dp)) {
            val max = (chart.values.maxOfOrNull { it } ?: 1f).coerceAtLeast(1f)
            val n = chart.values.size
            when (chart.type) {
                "pie" -> {
                    val total = chart.values.sum().coerceAtLeast(1f)
                    var start = -90f
                    val side = size.height.coerceAtMost(size.width)
                    chart.values.forEachIndexed { i, v ->
                        val sweep = v / total * 360f
                        drawArc(
                            color = accent.copy(alpha = 1f - i * 0.12f),
                            startAngle = start,
                            sweepAngle = sweep,
                            useCenter = true,
                            topLeft = Offset((size.width - side) / 2f, 0f),
                            size = Size(side, side)
                        )
                        start += sweep
                    }
                }
                "line" -> {
                    val step = if (n > 1) size.width / (n - 1) else 0f
                    val points = chart.values.mapIndexed { i, v ->
                        Offset(i * step, size.height - (v / max) * (size.height - 12f))
                    }
                    for (i in 1 until points.size) {
                        drawLine(accent, points[i - 1], points[i], strokeWidth = 4f)
                    }
                    points.forEach { drawCircle(accent, radius = 5f, center = it) }
                }
                else -> {
                    val slot = size.width / n
                    val barWidth = slot * 0.6f
                    chart.values.forEachIndexed { i, v ->
                        val h = (v / max) * (size.height - 12f)
                        drawRect(
                            color = accent,
                            topLeft = Offset(i * slot + (slot - barWidth) / 2f, size.height - h),
                            size = Size(barWidth, h)
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            chart.labels.forEach { label ->
                Text(label, fontSize = 10.sp, color = muted)
            }
        }
    }
}
