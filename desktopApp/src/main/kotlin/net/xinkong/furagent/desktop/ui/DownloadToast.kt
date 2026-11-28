package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.core.DownloadManager
import net.xinkong.furagent.desktop.openPathInSystem
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.formatFileSize
import kotlin.time.Duration.Companion.milliseconds

/**
 * 下载浮层（右下角 Toast）。
 *
 * 拆分 从 Glass.kt 抽出（原文件 1400+ 行，职责过杂）。同包，引用零改动。
 */

@Composable
fun DownloadToastBar(modifier: Modifier = Modifier) {
    val tasks by DownloadManager.tasks.collectAsState()

    fun isRecent(task: DownloadManager.Task): Boolean {
        return (task.status == DownloadManager.Status.COMPLETED ||
                task.status == DownloadManager.Status.FAILED) &&
                System.currentTimeMillis() - task.finishedAt < 6000
    }

    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(tasks) {
        while (tasks.any { isRecent(it) }) {
            kotlinx.coroutines.delay(500.milliseconds)
            tick++
        }
    }
    @Suppress("UNUSED_EXPRESSION") tick

    val active = tasks.filter {
        it.status == DownloadManager.Status.PENDING ||
                it.status == DownloadManager.Status.DOWNLOADING
    }
    val recentlyFinished = tasks.filter { isRecent(it) }
    // 体验优化 优先保留所有活跃任务。
    // 活跃任务 >= 3 个时全部显示（用户的下载不该被顶掉）；
    // 否则按顺序用最近完成的任务补齐到 3 个。
    val shown = if (active.size >= 3) {
        active
    } else {
        active + recentlyFinished.takeLast(3 - active.size)
    }

    AnimatedVisibility(
        visible = shown.isNotEmpty(),
        enter = fadeIn(furSpec(Motion.NORMAL_MS)) + slideInVertically(
            animationSpec = furSpec(Motion.SLOW_MS),
            initialOffsetY = { it / 2 }
        ),
        exit = fadeOut(furSpec(Motion.NORMAL_MS)) + slideOutVertically(
            animationSpec = furSpec(Motion.EXPAND_MS),
            targetOffsetY = { it / 2 }
        ),
        modifier = modifier
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            shown.forEach { task ->
                key(task.id) {
                    AnimatedVisibility(
                        visible = true,
                        enter = fadeIn(furSpec(Motion.NORMAL_MS)) + slideInVertically(
                            animationSpec = furSpec(Motion.SLOW_MS),
                            initialOffsetY = { it }
                        ) + expandVertically(
                            animationSpec = furSpec(Motion.SLOW_MS),
                            expandFrom = Alignment.Bottom
                        ),
                        exit = fadeOut(furSpec(Motion.NORMAL_MS)) + shrinkVertically(
                            animationSpec = furSpec(Motion.NORMAL_MS),
                            shrinkTowards = Alignment.Bottom
                        )
                    ) {
                        DownloadToastItem(task)
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadToastItem(task: DownloadManager.Task) {
    val status = task.status
    // 自走秒表：活跃任务每秒重算已用时长，长下载才看得出「在动」。
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val ticking = status == DownloadManager.Status.DOWNLOADING || status == DownloadManager.Status.PENDING
    LaunchedEffect(ticking) {
        while (ticking) {
            nowMs = System.currentTimeMillis()
            kotlinx.coroutines.delay(1000.milliseconds)
        }
    }
    val elapsedSec = ((nowMs - task.startedAt) / 1000).coerceAtLeast(0)
    val icon = when (status) {
        DownloadManager.Status.COMPLETED -> Icons.Default.CheckCircle
        DownloadManager.Status.FAILED -> Icons.Default.Error
        else -> Icons.Default.Download
    }
    val iconTint by animateColorAsState(
        when (status) {
            DownloadManager.Status.COMPLETED -> ResultColor()
            DownloadManager.Status.FAILED -> ErrorColor()
            else -> AccentColor()
        },
        furSpec(Motion.EXPAND_MS), label = "downloadIconTint"
    )

    val animatedProgress by animateFloatAsState(
        targetValue = task.progress.coerceIn(0f, 1f),
        animationSpec = furSpec(Motion.SLOW_MS),
        label = "downloadProgress"
    )

    val animatedDownloaded by animateFloatAsState(
        targetValue = task.downloadedBytes.toFloat(),
        animationSpec = furSpec(Motion.SLOW_MS),
        label = "downloadBytes"
    )

    GlassFloatingCard(modifier = Modifier.width(340.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = iconTint, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    task.fileName,
                    fontSize = 12.sp,
                    color = TextPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                HoverTip(
                    if (status == DownloadManager.Status.PENDING ||
                        status == DownloadManager.Status.DOWNLOADING
                    ) net.xinkong.furagent.shared.i18n.Localization.t("ui.cancel_download") else net.xinkong.furagent.shared.i18n.Localization.t("ui.remove_record")
                ) {
                    IconActionButton(
                        Icons.Default.Close,
                        onClick = {
                            if (status == DownloadManager.Status.PENDING ||
                                status == DownloadManager.Status.DOWNLOADING
                            ) {
                                DownloadManager.cancel(task.id)
                            } else {
                                DownloadManager.remove(task.id)
                            }
                        },
                        tint = TextSecondary(),
                        size = 22.dp
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            when (status) {
                DownloadManager.Status.DOWNLOADING -> {
                    if (task.totalBytes > 0) {
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier.fillMaxWidth().height(4.dp),
                            color = AccentColor(),
                            trackColor = BorderSubtle()
                        )
                    } else {
                        // 总量未知时（pip 阶段、还在探测大小）用不定态进度条：
                        // 走动的条比死死停在 0% 更能说明「没卡死」。
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(4.dp),
                            color = AccentColor(),
                            trackColor = BorderSubtle()
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        buildString {
                            if (task.note.isNotBlank()) append(task.note).append(" · ")
                            append(formatFileSize(task.downloadedBytes))
                            if (task.totalBytes > 0) append(" / ").append(formatFileSize(task.totalBytes))
                            if (task.speedBps > 0) append(" · ").append(formatSpeed(task.speedBps))
                            if (task.etaSeconds >= 0) append(" · 剩余 ").append(formatEta(task.etaSeconds))
                            append(" · 已用 ").append(formatElapsed(elapsedSec))
                        },
                        fontSize = 10.sp,
                        color = TextMuted(),
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                DownloadManager.Status.PENDING -> {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.preparing"), fontSize = 10.sp, color = TextMuted())
                }
                DownloadManager.Status.COMPLETED -> {
                    // 完成后不自动打开；文件名可点击才打开（点 "打开" 跳到所在目录）。
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "已完成 · ${formatFileSize(task.totalBytes)}",
                            fontSize = 10.sp, color = ResultColor(), fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.open_folder"),
                            fontSize = 10.sp,
                            color = AccentColor(),
                            modifier = Modifier.clickable {
                                openPathInSystem(java.io.File(task.savePath).parent ?: task.savePath)
                            }
                        )
                    }
                }
                DownloadManager.Status.FAILED -> {
                    Text("失败：${task.error ?: "未知错误"}", fontSize = 10.sp, color = ErrorColor())
                }
                DownloadManager.Status.CANCELLED -> {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.cancelled"), fontSize = 10.sp, color = TextMuted())
                }
            }
        }
    }
}

/** 长任务的已用时长：28s / 3m12s / 1h05m。 */
private fun formatElapsed(seconds: Long): String {
    if (seconds < 60) return "${seconds}s"
    val m = seconds / 60
    val s = seconds % 60
    return if (m < 60) "${m}m${s}s" else "${m / 60}h${(m % 60).toString().padStart(2, '0')}m"
}
