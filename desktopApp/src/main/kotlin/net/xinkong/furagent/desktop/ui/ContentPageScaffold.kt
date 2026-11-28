package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Shadow
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ui.furSpec

/**
 * 主内容区常规页面统一骨架。
 *
 * 编辑页与分组资料/记忆页共用：编辑页顶部只有标题，关闭走右下角浮空卡片的「取消」；
 * 非编辑页（分组资料等无 bottomActions）保留返回箭头。中间一个滚动容器；
 * Esc 退出在这里统一处理。所有 hover/press 走 Motion 档位并尊重减弱动效。
 */
@Composable
fun ContentPageScaffold(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    trailing: @Composable RowScope.() -> Unit = {},
    bottomActions: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val currentBack by rememberUpdatedState(onBack)
    DisposableEffect(Unit) {
        val manager = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val dispatcher = object : java.awt.KeyEventDispatcher {
            override fun dispatchKeyEvent(e: java.awt.event.KeyEvent): Boolean {
                if (e.id == java.awt.event.KeyEvent.KEY_PRESSED &&
                    e.keyCode == java.awt.event.KeyEvent.VK_ESCAPE
                ) {
                    currentBack()
                    return true
                }
                return false
            }
        }
        manager.addKeyEventDispatcher(dispatcher)
        onDispose { manager.removeKeyEventDispatcher(dispatcher) }
    }

    // 不铺任何背景页：编辑页是主内容区的真实页面分支，底层就是 GlassBackground，
    // 不再叠一层半透明遮罩。内容由各字段自己的卡片承载。
    // 根 Box 让「内容列」和「浮空操作条」成为兄弟层：操作条覆盖在上面但不参与内容测量。
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.PAGE_H, vertical = Spacing.PAGE_V),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 编辑页右下角已有「取消」，左上角不再重复放返回箭头；无操作条的页面（分组资料）保留。
            if (bottomActions == null) {
                val interaction = remember { MutableInteractionSource() }
                val hovered by interaction.collectIsHoveredAsState()
                val pressed by interaction.collectIsPressedAsState()
                val backBg by animateColorAsState(
                    targetValue = when {
                        pressed -> AccentSoft()
                        hovered -> CardHoverColor()
                        else -> Color.Transparent
                    },
                    animationSpec = furSpec<Color>(Motion.QUICK_MS),
                    label = "pageBackBg"
                )
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = Localization.t("common.close"),
                    tint = TextSecondary(),
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(Radius.XS))
                        .background(backBg)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = { currentBack() }
                        )
                        .padding(4.dp)
                )
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        subtitle,
                        fontSize = 11.sp,
                        color = TextMuted(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            trailing()
        }

        // 唯一滚动容器：调用方内容里不要再嵌 heightIn(max=...) 的第二层滚动。
        // 滚动区一直延伸到页面底部；底部操作不占布局高度，真正浮在内容之上。
        ScrollableColumn(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = Spacing.PAGE_H)
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    // 留出浮空条的高度，最后一个字段也能滚到条上方，不会被挡住。
                    .padding(bottom = if (bottomActions != null) FLOATING_ACTION_SPACE else 0.dp),
                content = content
            )
        }
        }
    }

    if (bottomActions != null) {
        // 浮空操作条：与聊天输入框同一套圆角/阴影/描边语言，宽度随内容，不铺满整行。
        // 覆盖整个页面做 BottomEnd 对齐，但没有背景、不接收点击，下面的内容照常可见可滚。
        Box(
            Modifier
                .fillMaxSize()
                .padding(horizontal = Spacing.PAGE_H, vertical = Spacing.PAGE_V),
            contentAlignment = Alignment.BottomEnd
        ) {
            GlassFloatingCard {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = bottomActions
                )
            }
        }
    }
}

/** 浮空操作条预留的滚动底部空间：卡片高度 + 上下留白。 */
private val FLOATING_ACTION_SPACE: androidx.compose.ui.unit.Dp = 72.dp
