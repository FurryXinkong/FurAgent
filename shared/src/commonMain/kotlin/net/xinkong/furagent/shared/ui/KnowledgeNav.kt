package net.xinkong.furagent.shared.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 知识库分区标识 —— 双端共用同一套索引，避免两端各自定义导致行为漂移。
 *
 * 顺序即导航顺序：前 3 项是「内容」（用户日常任务），后 4 项是「管理」（低频运维）。
 */
enum class KnowledgeSection(val labelKey: String) {
    DOCS("ui.documents"),
    MEMORY("ui.kn_section_memory"),
    DIARY("ui.kn_section_diary"),
    PROFILE("ui.profile"),
    VECTOR("ui.vector"),
    GOVERNANCE("ui.governance"),
    SYNC("ui.sync");

    val isContent: Boolean get() = ordinal <= DIARY.ordinal

    companion object {
        fun of(index: Int): KnowledgeSection =
            entries.getOrNull(index) ?: DOCS
    }
}

/**
 * 知识库导航项：34dp 行、8dp 圆角、hover 才显底色、16dp 图标、12sp 文字。
 *
 * 与 CompactMenuTokens 同源——左侧导航与右键菜单是同一套设计语言，
 * 选中态用主色淡底 + SemiBold，其余状态保持中性，不靠边框和阴影抢注意力。
 */
@Composable
fun KnowledgeNavItem(
    label: String,
    icon: ImageVector? = null,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val active = selected || hovered
    val colors = MaterialTheme.colorScheme
    // 选中/悬停态用短过渡（Motion.quick），切换分组不再生硬跳变。
    val reduceMotion = LocalReducedMotion.current
    val animMs = Motion.duration(Motion.QUICK_MS, reduceMotion)
    val tint by animateColorAsState(
        targetValue = if (selected) colors.primary else colors.onSurfaceVariant,
        animationSpec = tween(animMs), label = "navTint"
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            selected -> colors.primary.copy(alpha = 0.10f)
            hovered -> colors.surfaceVariant
            else -> Color.Transparent
        },
        animationSpec = tween(animMs), label = "navBg"
    )
    val textColor by animateColorAsState(
        targetValue = if (active) colors.onSurface else colors.onSurfaceVariant,
        animationSpec = tween(animMs), label = "navText"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(FurUi.RowHeight)
            .padding(horizontal = 4.dp)
            .clip(RoundedCornerShape(FurUi.ItemRadius))
            .background(containerColor)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Box(Modifier.size(FurUi.IconSize)) { Icon(icon, null, tint = tint) }
            Spacer(Modifier.width(10.dp))
        }
        Text(
            label,
            modifier = Modifier.weight(1f),
            fontSize = FurUi.BodyText,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = textColor,
            maxLines = 1
        )
        if (trailing != null) trailing()
    }
}

/** 导航分组标题：分段之间留足呼吸，用中性弱色，不与内容标题抢层级。 */
@Composable
fun KnowledgeNavGroupTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.padding(start = 14.dp, top = 16.dp, bottom = 6.dp),
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
