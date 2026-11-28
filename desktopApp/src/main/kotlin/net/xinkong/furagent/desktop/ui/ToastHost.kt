package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Motion
import kotlin.time.Duration.Companion.milliseconds

/**
 * 全局轻提示（右上角浮层）。
 *
 * 3 秒自动消失，也可点 × 提前关闭，最多同时堆叠 3 条。
 */
import net.xinkong.furagent.shared.system.FurToastBus
typealias ToastBus = FurToastBus


@Composable
fun ToastHost(modifier: Modifier = Modifier) {
    val messages by ToastBus.messages.collectAsState()
    val reduced = LocalReducedMotion.current
    val fadeMs = Motion.duration(Motion.NORMAL_MS, reduced)
    val placementMs = Motion.duration(Motion.SLOW_MS, reduced)
    val exitMs = Motion.duration(Motion.QUICK_MS, reduced)

    LazyColumn(
        modifier = modifier.widthIn(min = 240.dp, max = 380.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.End
    ) {
        items(
            count = messages.size,
            key = { idx -> messages[idx].id }
        ) { idx ->
            val msg = messages[idx]
            Box(
                Modifier.animateItem(
                    fadeInSpec = tween(fadeMs),
                    placementSpec = tween(placementMs),
                    fadeOutSpec = tween(exitMs)
                )
            ) {
                ToastItem(msg, onDismiss = { ToastBus.dismiss(msg.id) })
            }
        }
    }
}

@Composable
private fun ToastItem(msg: FurToastBus.Message, onDismiss: () -> Unit) {
    LaunchedEffect(msg.id) {
        // 带动作的提示停留更久（12s），给用户时间决定是否点击；不点则绝不执行动作。
        // 错误级 15s 兜底，普通提示 3s。
        val ttl = when {
            msg.level == FurToastBus.Level.ERROR -> 15_000L
            msg.action != null -> 12_000L
            else -> 3_000L
        }
        delay(ttl.milliseconds)
        onDismiss()
    }

    val (icon, tint) = when (msg.level) {
        FurToastBus.Level.INFO -> Icons.Default.Info to AccentColor()
        FurToastBus.Level.WARN -> Icons.Default.Warning to WarningColor()
        FurToastBus.Level.ERROR -> Icons.Default.Error to ErrorColor()
    }

    GlassFloatingCard(
        modifier = Modifier.widthIn(min = 240.dp, max = 380.dp),
        borderColor = tint.copy(alpha = 0.4f)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                msg.text,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = TextPrimary(),
                modifier = Modifier.weight(1f).padding(top = 1.dp)
            )
            val action = msg.action
            val actionLabel = msg.actionLabel
            if (action != null && actionLabel != null) {
                Spacer(Modifier.width(6.dp))
                Text(
                    actionLabel,
                    fontSize = 12.sp,
                    color = AccentColor(),
                    modifier = Modifier.clickable {
                        action()
                        onDismiss()
                    }.padding(horizontal = 2.dp, vertical = 1.dp)
                )
            }
            Spacer(Modifier.width(8.dp))
            IconActionButton(
                Icons.Default.Close,
                onClick = onDismiss,
                tint = TextSecondary(),
                size = 20.dp
            )
        }
    }
}