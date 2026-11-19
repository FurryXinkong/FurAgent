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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.shared.icons.Icons
import java.util.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * 全局轻提示（右上角浮层）。
 *
 * 3 秒自动消失，也可点 × 提前关闭，最多同时堆叠 3 条。
 */
object ToastBus {

    enum class Level { INFO, WARN, ERROR }

    data class Message(
        val id: String,
        val text: String,
        val level: Level,
        /** 可选动作：例如「打开文件夹」。有 action 的提示停留更久，且不点绝不触发。 */
        val actionLabel: String? = null,
        val action: (() -> Unit)? = null,
        val timestamp: Long = System.currentTimeMillis()
    )

    private const val MAX_VISIBLE = 3

    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    fun info(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) =
        push(text, Level.INFO, actionLabel, action)
    fun warn(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) =
        push(text, Level.WARN, actionLabel, action)
    fun error(text: String) = push(text, Level.ERROR)

    fun push(
        text: String,
        level: Level = Level.INFO,
        actionLabel: String? = null,
        action: (() -> Unit)? = null
    ) {
        if (text.isBlank()) return
        // 体验优化 5 秒内相同内容去重，避免密集报错时同一消息堆 3 条
        val now = System.currentTimeMillis()
        if (_messages.value.any { it.text == text && now - it.timestamp < 5000L }) {
            return
        }
        val msg = Message(UUID.randomUUID().toString(), text, level, actionLabel, action)
        val newList = (_messages.value + msg).takeLast(MAX_VISIBLE)
        _messages.value = newList
    }

    fun dismiss(id: String) {
        _messages.value = _messages.value.filterNot { it.id == id }
    }

    fun clear() {
        _messages.value = emptyList()
    }
}

@Composable
fun ToastHost(modifier: Modifier = Modifier) {
    val messages by ToastBus.messages.collectAsState()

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
                    fadeInSpec = tween(220),
                    placementSpec = tween(260),
                    fadeOutSpec = tween(180)
                )
            ) {
                ToastItem(msg, onDismiss = { ToastBus.dismiss(msg.id) })
            }
        }
    }
}

@Composable
private fun ToastItem(msg: ToastBus.Message, onDismiss: () -> Unit) {
    LaunchedEffect(msg.id) {
        // 带动作的提示停留更久（12s），给用户时间决定是否点击；不点则绝不执行动作。
        // 错误级 15s 兜底，普通提示 3s。
        val ttl = when {
            msg.level == ToastBus.Level.ERROR -> 15_000L
            msg.action != null -> 12_000L
            else -> 3_000L
        }
        delay(ttl.milliseconds)
        onDismiss()
    }

    val (icon, tint) = when (msg.level) {
        ToastBus.Level.INFO -> Icons.Default.Info to AccentColor()
        ToastBus.Level.WARN -> Icons.Default.Warning to WarningColor()
        ToastBus.Level.ERROR -> Icons.Default.Error to ErrorColor()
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
            if (msg.action != null && msg.actionLabel != null) {
                Spacer(Modifier.width(6.dp))
                Text(
                    msg.actionLabel,
                    fontSize = 12.sp,
                    color = AccentColor(),
                    modifier = Modifier.clickable {
                        msg.action()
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