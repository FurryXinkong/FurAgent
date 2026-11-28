package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties

/**
 * 紧凑菜单设计令牌 —— 与桌面侧边栏会话右键菜单（CompactMenu.kt）逐值对齐。
 *
 * 全项目所有下拉/上下文菜单统一走本文件，消除原生 Material3 菜单
 * （48dp 行高、默认 tonal elevation、方角）与侧边栏菜单的视觉割裂。
 */
object CompactMenuTokens {
    val ContainerRadius = Radius.MD
    val ItemRadius = Radius.XS
    val ItemHeight = 34.dp
    val ItemOuterPadding = 4.dp
    val ItemInnerPadding = 8.dp
    val IconSize = 16.dp
    val IconTextGap = 10.dp
    val ItemTextSize = FurUi.BodyText
    val ShadowElevation = FurUi.FloatingElevation
}

/** 菜单配色从 MaterialTheme 派生；桌面主题已把 surface/card 对齐，手机端自动跟随明暗主题。 */
data class CompactMenuColors(
    val container: Color,
    val itemHover: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val danger: Color
)

@Composable
fun compactMenuColors(): CompactMenuColors {
    val c = MaterialTheme.colorScheme
    return CompactMenuColors(
        container = c.surfaceContainerHighest,
        itemHover = c.surfaceVariant,
        divider = c.outlineVariant,
        textPrimary = c.onSurface,
        textSecondary = c.onSurfaceVariant,
        textMuted = c.onSurfaceVariant.copy(alpha = 0.75f),
        accent = c.primary,
        danger = c.error
    )
}

/** 侧边栏右键菜单同款容器：16dp 圆角、无 tonal、8dp 投影。 */
@Composable
fun CompactDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset.Zero,
    properties: PopupProperties = PopupProperties(focusable = true),
    containerColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = compactMenuColors()
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
        properties = properties,
        shape = RoundedCornerShape(CompactMenuTokens.ContainerRadius),
        containerColor = (containerColor ?: colors.container).copy(alpha = 1f),
        tonalElevation = 0.dp,
        shadowElevation = CompactMenuTokens.ShadowElevation,
        content = content
    )
}

/**
 * 侧边栏右键菜单同款菜单项：34dp 行、4dp 外边距、8dp 圆角 hover 底、16dp 图标、12sp 文字。
 *
 * danger / selected 为附加语义参数；未传时与普通菜单项完全一致。
 */
@Composable
fun CompactDropdownMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    danger: Boolean = false
) {
    val colors = compactMenuColors()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val active = selected || hovered
    val animSpec = Motion.timed<Color>(Motion.QUICK_MS, LocalReducedMotion.current)
    val bg by animateColorAsState(
        targetValue = when {
            pressed && enabled -> colors.accent.copy(alpha = 0.18f)
            active -> colors.itemHover
            else -> Color.Transparent
        },
        animationSpec = animSpec,
        label = "compactMenuItemBg"
    )
    val tint by animateColorAsState(
        targetValue = when {
            danger -> colors.danger
            active -> colors.accent
            else -> colors.textSecondary
        },
        animationSpec = animSpec,
        label = "compactMenuItemTint"
    )
    val labelColor by animateColorAsState(
        targetValue = if (danger) colors.danger else if (active) colors.accent else colors.textPrimary,
        animationSpec = animSpec,
        label = "compactMenuItemText"
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(CompactMenuTokens.ItemHeight)
            .padding(horizontal = CompactMenuTokens.ItemOuterPadding)
            .clip(RoundedCornerShape(CompactMenuTokens.ItemRadius))
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = CompactMenuTokens.ItemInnerPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Box(Modifier.size(CompactMenuTokens.IconSize)) { leadingIcon() }
            Spacer(Modifier.width(CompactMenuTokens.IconTextGap))
        }
        ProvideTextStyle(
            LocalTextStyle.current.copy(
                fontSize = CompactMenuTokens.ItemTextSize,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                color = labelColor
            )
        ) {
            Box(Modifier.weight(1f)) { text() }
        }
        if (trailingIcon != null) {
            Spacer(Modifier.width(CompactMenuTokens.ItemInnerPadding))
            Box(Modifier.size(CompactMenuTokens.IconSize)) { trailingIcon() }
        }
    }
}
