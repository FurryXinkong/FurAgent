package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import net.xinkong.furagent.desktop.core.TaskRuntime
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Shadow
import net.xinkong.furagent.shared.util.formatDuration
import kotlin.time.Duration.Companion.milliseconds

/**
 * 右上角工具运行浮层（统一版）。
 *
 * 列表用 LazyColumn 承载（最多 3 条），这样能用 Modifier.animateItem()。
 *
 * 只在有 task 时跑 tick，每秒一次（协程 delay），没有任何 task 时不启动。
 */
@Composable
fun TaskFloatingBar(modifier: Modifier = Modifier) {
    val tasks by TaskRuntime.tasks.collectAsState()

    val hasTasks = tasks.isNotEmpty()

    LaunchedEffect(hasTasks) {
        if (!hasTasks) return@LaunchedEffect
        while (true) {
            delay(1000.milliseconds)
            TaskRuntime.tickCleanup()
        }
    }

    AnimatedVisibility(
        visible = hasTasks,
        enter = fadeIn(furSpec(Motion.NORMAL_MS)) + scaleIn(
            animationSpec = furSpec(Motion.NORMAL_MS),
            initialScale = 0.94f,
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f)
        ),
        exit = fadeOut(furSpec(Motion.QUICK_MS)) + scaleOut(
            animationSpec = furSpec(Motion.NORMAL_MS),
            targetScale = 0.94f,
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f)
        ),
        modifier = modifier
    ) {
        val visible = tasks.takeLast(3)
        // 用普通 Column，不用 ScrollableLazyColumn：
        // 后者内部是 LazyColumn(Modifier.fillMaxSize())，放在这个 wrap-content 浮层里
        // 会撑到父容器（主窗口全屏 Box）的整个高度，形成一块从浮层延伸到屏幕底部的
        // 透明可滚动命中区，吞掉下方所有点击；浮层一消失就恢复——正是用户报的现象。
        // 最多 3 条卡片，本就不需要滚动；整体淡入淡出仍由外层 AnimatedVisibility 提供。
        Column(
            modifier = Modifier.widthIn(max = 620.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            visible.forEach { task -> TaskFloatItem(task) }
        }
    }
}

@Composable
private fun TaskFloatItem(task: TaskRuntime.RunningTask) {
    var expanded by remember(task.id) { mutableStateOf(false) }
    var showFullDialog by remember(task.id) { mutableStateOf(false) }

    // 时长直接读 TaskRuntime 的计算属性，不再各自维护本地秒表快照。
    // TaskFloatingBar 顶层每秒 tickCleanup() → refresh() 发新列表驱动重组，
    // 这里的数字与悬浮状态窗、工具结果共用同一口径（now - startedAt）。
    val elapsedMs = task.elapsedMs

    val (icon, tint, title) = when {
        task.running -> Triple(Icons.Default.PlayArrow, AccentColor(), "正在执行：${task.displayName}")
        task.cancelled -> Triple(Icons.Default.Stop, WarningColor(), "${task.displayName} 已取消")
        task.timedOut -> Triple(Icons.Default.Error, WarningColor(), "${task.displayName} 超时")
        task.exitCode == 0 -> Triple(Icons.Default.CheckCircle, ResultColor(), "${task.displayName} 完成")
        else -> Triple(Icons.Default.Error, ErrorColor(), "${task.displayName} 失败（退出码 ${task.exitCode ?: "?"}）")
    }

    val hasOutput = task.output.isNotBlank()

    GlassFloatingCard(modifier = Modifier.widthIn(max = 620.dp).fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (task.running) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = tint
                    )
                } else {
                    Icon(icon, null, tint = tint, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    title,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = TextPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (task.running) "已运行 ${formatDuration(elapsedMs)}"
                    else "耗时 ${formatDuration(elapsedMs)}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextMuted()
                )
                Spacer(Modifier.weight(1f))

                IconActionButton(
                    Icons.Default.OpenInFull,
                    onClick = { showFullDialog = true },
                    tint = TextSecondary(),
                    size = 30.dp
                )
                if (hasOutput) {
                    IconActionButton(
                        if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        onClick = { expanded = !expanded },
                        tint = TextSecondary(),
                        size = 30.dp
                    )
                }
                IconActionButton(
                    Icons.Default.Close,
                    onClick = {
                        if (task.running) TaskRuntime.cancel(task.id)
                        else TaskRuntime.remove(task.id)
                    },
                    tint = if (task.running) ErrorColor() else TextSecondary(),
                    size = 30.dp
                )
            }

            if (task.subtitle.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    task.subtitle,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextSecondary(),
                    maxLines = if (expanded) 6 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (task.progress != null && task.running) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { task.progress },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = AccentColor(),
                    trackColor = BorderSubtle()
                )
                if (task.detail.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        task.detail,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextSecondary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded && hasOutput,
                enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                        expandVertically(
                            animationSpec = furSpec(Motion.EXPAND_MS),
                            expandFrom = Alignment.Top
                        ),
                exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                        shrinkVertically(
                            animationSpec = furSpec(Motion.NORMAL_MS),
                            shrinkTowards = Alignment.Top
                        )
            ) {
                Column {
                    Spacer(Modifier.height(8.dp))
                    GlassDivider(color = BorderSubtle())
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 560.dp)
                            .clip(RoundedCornerShape(Radius.XS))
                            .background(BgColor())
                            .padding(8.dp)
                    ) {
                        val vScroll = rememberScrollState()
                        val hScroll = rememberScrollState()
                        LaunchedEffect(task.output) {
                            vScroll.animateScrollTo(vScroll.maxValue)
                        }
                        Text(
                            task.output.takeLast(8000),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextPrimary(),
                            lineHeight = 15.sp,
                            softWrap = false,
                            modifier = Modifier
                                .verticalScroll(vScroll)
                                .horizontalScroll(hScroll)
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = !expanded && hasOutput && task.progress == null && task.detail.isNotBlank(),
                enter = fadeIn(furSpec(Motion.QUICK_MS)) + expandVertically(furSpec(Motion.NORMAL_MS)),
                exit = fadeOut(furSpec(Motion.QUICK_MS)) + shrinkVertically(furSpec(Motion.QUICK_MS))
            ) {
                Column {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        task.detail,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextMuted(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            AnimatedVisibility(
                visible = task.running && !hasOutput && task.progress == null,
                enter = fadeIn(furSpec(Motion.QUICK_MS)) + expandVertically(furSpec(Motion.NORMAL_MS)),
                exit = fadeOut(furSpec(Motion.QUICK_MS)) + shrinkVertically(furSpec(Motion.QUICK_MS))
            ) {
                Column {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.waiting_for_output"),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextMuted(),
                        maxLines = 1
                    )
                }
            }
        }
    }

    if (showFullDialog) {
        TaskFullDialog(task, onDismiss = { showFullDialog = false })
    }
}

@Composable
private fun TaskFullDialog(
    task: TaskRuntime.RunningTask,
    onDismiss: () -> Unit
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }

    val scale by animateFloatAsState(
        targetValue = if (visible) 1f else 0.92f,
        animationSpec = furSpec(Motion.NORMAL_MS),
        label = "fullDialogScale"
    )
    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = furSpec(Motion.NORMAL_MS),
        label = "fullDialogAlpha"
    )
    val scrimAlpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = furSpec(Motion.NORMAL_MS),
        label = "fullDialogScrim"
    )

    // 全屏对话框与浮条共用 TaskRuntime 的实时时长；外层浮条的每秒 refresh
    // 会持续重组这里，无需第二个独立的秒表协程。
    val elapsedMs = task.elapsedMs

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            // P2 #5：任务面板是可操作配置界面，误触遮罩不应关闭。
            dismissOnClickOutside = false,
            dismissOnBackPress = false
        )
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { this.alpha = scrimAlpha }
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                ),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                color = CardColor(),
                shape = RoundedCornerShape(Radius.MD),
                border = BorderStroke(1.dp, BorderColor()),
                shadowElevation = Shadow.XL,
                modifier = Modifier
                    .widthIn(min = 900.dp, max = 1600.dp)
                    .heightIn(min = 600.dp, max = 1000.dp)
                    .padding(24.dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        this.alpha = alpha
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { }
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${task.displayName} 输出",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimary()
                        )
                        Spacer(Modifier.width(12.dp))
                        if (task.subtitle.isNotBlank()) {
                            Text(
                                task.subtitle,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        Text(
                            if (task.running) "已运行 ${formatDuration(elapsedMs)}"
                            else "耗时 ${formatDuration(elapsedMs)}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextMuted()
                        )
                        Spacer(Modifier.width(8.dp))
                        IconActionButton(
                            Icons.Default.Close,
                            onClick = onDismiss,
                            tint = TextSecondary(),
                            size = 28.dp
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    GlassDivider(color = BorderSubtle())
                    Spacer(Modifier.height(10.dp))

                    Box(
                        Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(Radius.XS))
                            .background(BgColor())
                            .padding(12.dp)
                    ) {
                        val vScroll = rememberScrollState()
                        val hScroll = rememberScrollState()
                        LaunchedEffect(task.output) {
                            vScroll.animateScrollTo(vScroll.maxValue)
                        }
                        val displayText = when {
                            task.output.isNotBlank() -> task.output
                            task.running -> net.xinkong.furagent.shared.i18n.Localization.t("ui.waiting_for_output_2")
                            else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.no_output_2")
                        }
                        Text(
                            displayText,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextPrimary(),
                            lineHeight = 16.sp,
                            softWrap = false,
                            modifier = Modifier
                                .verticalScroll(vScroll)
                                .horizontalScroll(hScroll)
                        )
                    }
                }
            }
        }
    }
}