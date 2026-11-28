package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** 当前主题是否深色：统一读 LocalFurDark，不再用 background.luminance() 猜测（诉求 #14）。 */
@Composable
private fun isFurDark(): Boolean = LocalFurDark.current

/**
 * 日志级别 badge。
 *
 * 高度来自 Type.Caption + 6/2 padding，圆角 Radius.MICRO；
 * 颜色只读 SemanticLevel：普通级别用 fill alpha 底 + ink 字，CRASH 用实心 fill + 白字。
 * 去掉颜色后仍可凭文字区分级别（无障碍 §6.4）。
 */
@Composable
fun FurLevelBadge(
    level: FurLevel,
    label: String,
    modifier: Modifier = Modifier
) {
    val semantic = SemanticLevel.of(level, isFurDark())
    val background = if (level == FurLevel.CRASH) {
        semantic.fill
    } else {
        semantic.fill.copy(alpha = semantic.fillAlpha)
    }
    Box(
        modifier
            .clip(RoundedCornerShape(Radius.MICRO))
            .background(background)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = Type.Caption,
            fontWeight = FontWeight.SemiBold,
            color = if (level == FurLevel.CRASH) Color.White else semantic.ink,
            maxLines = 1
        )
    }
}

/**
 * 过滤 Chip（日期单选 / 级别多选共用）。
 *
 * 视觉高度约 30dp、圆角 Radius.SM；选中态用 tint 淡底 + ink 字且无边框，
 * 未选中态用 surfaceVariant 淡底 + 0.5dp 弱描边。
 * 触控区按无障碍规范 ≥ 48dp。
 *
 * @param tint 文字与圆点的语义 ink（不是 fill，避免小字对比度不足）
 * @param dot 是否显示前置语义圆点；日期 Chip 的成功色圆点由调用方传 tint 决定
 * @param stateLabel 读屏状态说明，如「已选中」
 */
@Composable
fun FurFilterChip(
    label: String,
    selected: Boolean,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dot: Boolean = false,
    stateLabel: String? = null
) {
    val dark = isFurDark()
    val shape = RoundedCornerShape(Radius.SM)
    val background = if (selected) {
        tint.copy(alpha = if (dark) 0.20f else 0.12f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(
            alpha = if (dark) GlassRecipe.DARK_CHIP_ALPHA else GlassRecipe.LIGHT_CHIP_ALPHA
        )
    }
    val foreground = if (selected) tint else MaterialTheme.colorScheme.onSurfaceVariant
    // 外层只负责命中区（≥48dp）与读屏语义，不绘制视觉块。
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Checkbox
                if (stateLabel != null) stateDescription = stateLabel
            },
        contentAlignment = Alignment.Center
    ) {
        // 内层是约 30dp 的视觉块，承载底色 / 描边 / 圆角 / 内边距。
        Box(
            Modifier
                .clip(shape)
                .background(background)
                .then(
                    if (selected) Modifier else Modifier.border(
                        0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), shape
                    )
                )
                .padding(horizontal = Spacing.MD, vertical = Spacing.XS),
            contentAlignment = Alignment.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (dot) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .background(if (selected) tint else tint.copy(alpha = 0.4f), CircleShape)
                    )
                    Spacer(Modifier.width(Spacing.SM))
                }
                Text(
                    label,
                    fontSize = Type.BodyS,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = foreground
                )
            }
        }
    }
}

/**
 * 隐藏调试明细的弱化文字链。
 *
 * 视觉按 Type.Caption，触控区 ≥ 48dp；默认中性弱文字，点击由 ripple 反馈。
 */
@Composable
fun FurHintLink(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(Radius.TINY))
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.SM, vertical = Spacing.XS),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = Type.Caption,
            color = if (isFurDark()) Semantic.DarkMutedLow else Semantic.LightMuted,
            maxLines = 1
        )
    }
}

/**
 * 加载 / 错误内联条。
 *
 * h40dp、radius SM；错误用 errorInk@0.06 色块表达，不加边框 / 阴影（视觉 P3）。
 * 右侧动作是可选文字按钮，触控区 ≥ 48dp。
 */
@Composable
fun FurInlineNotice(
    message: String,
    isError: Boolean,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val dark = isFurDark()
    val ink = if (isError) {
        SemanticLevel.of(FurLevel.ERROR, dark).ink
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    androidx.compose.foundation.layout.Row(
        modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(Radius.SM))
            .background(
                if (isError) ink.copy(alpha = 0.06f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            )
            .padding(horizontal = Spacing.MD),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(16.dp).clip(CircleShape).background(ink),
            contentAlignment = Alignment.Center
        ) {
            Text("!", fontSize = Type.Caption, color = if (dark) Color.Black else Color.White)
        }
        Spacer(Modifier.width(Spacing.MD))
        Text(
            message,
            fontSize = Type.BodyS,
            color = ink,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
        )
        if (actionText != null && onAction != null) {
            Spacer(Modifier.width(Spacing.LG))
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(Radius.TINY))
                    .clickable(onClick = onAction)
                    .padding(horizontal = Spacing.SM),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    actionText,
                    fontSize = Type.BodyS,
                    color = if (dark) Semantic.DarkPrimaryInk else Semantic.LightPrimaryInk
                )
            }
        }
    }
}

/**
 * 空状态「筛选中 · N/4 级别」徽标：中性 DEBUG ink，纯展示。
 */
@Composable
fun FurFilterBadge(
    text: String,
    modifier: Modifier = Modifier
) {
    val dark = isFurDark()
    val ink = SemanticLevel.of(FurLevel.DEBUG, dark).ink
    Box(
        modifier
            .clip(RoundedCornerShape(Radius.MICRO))
            .background(ink.copy(alpha = if (dark) 0.14f else 0.10f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = Type.Caption, fontWeight = FontWeight.SemiBold, color = ink)
    }
}
