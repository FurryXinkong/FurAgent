package net.xinkong.furagent.shared.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 统一可点击面（诉求 #2/#4，D-4 反例修复）。
 *
 * 把「clip + 自绘 hover/pressed/disabled 三态 + indication=null + ≥48dp 命中区」
 * 收进一个 shared 原子，消除各调用点 `.background(bg, shape).clickable{}`
 * 忘记 `.clip(shape)` 导致默认 ripple 越出圆角的通病。
 *
 * - 底色用 [animateColorAsState] 自绘，不依赖未裁剪的矩形 ripple；
 * - 完整实现 hover / pressed / disabled 三态，避免「按下无反馈」的可访问性退化；
 * - [minHitSize] 默认 48dp 满足 WCAG 2.5.8 命中区要求。
 */
@Composable
fun FurClickableSurface(
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hoverColor: Color,
    pressedColor: Color = hoverColor,
    /** 常态底色；默认透明。需要常驻底色的场景（如占用率胶囊）传入即可，hover 仍会覆盖。 */
    baseColor: Color = Color.Transparent,
    enabled: Boolean = true,
    minHitSize: Dp = 48.dp,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()

    val animSpec = Motion.timed<Color>(Motion.QUICK_MS, LocalReducedMotion.current)
    val bgColor by animateColorAsState(
        targetValue = when {
            !enabled -> baseColor
            pressed -> pressedColor
            hovered -> hoverColor
            else -> baseColor
        },
        animationSpec = animSpec,
        label = "FurClickableSurface.bg"
    )

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = minHitSize, minHeight = minHitSize)
            .clip(shape)
            .background(bgColor)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = contentAlignment
    ) {
        content()
    }
}
