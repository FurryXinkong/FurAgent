package net.xinkong.furagent.shared.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 功能页 Tab（双端唯一真相源）。
 * 原先手机 FeaturesPage 与桌面 FeaturesPage 各写一份，布局逐字相同、仅颜色来源不同。
 */
@Composable
fun FeatureTab(
    label: String,
    selected: Boolean,
    accent: Color,
    unselectedBorder: Color,
    unselectedText: Color,
    onClick: () -> Unit
) {
    // 诉求 #6：选中态颜色平滑过渡；圆角 18dp 违反视觉规范，收敛到 Radius.SM(12dp)。
    val shape = RoundedCornerShape(Radius.SM)
    val animSpec = Motion.timed<Color>(Motion.QUICK_MS, LocalReducedMotion.current)
    val borderCol by animateColorAsState(
        targetValue = if (selected) accent else unselectedBorder,
        animationSpec = animSpec,
        label = "featureTabBorder"
    )
    val txtCol by animateColorAsState(
        targetValue = if (selected) accent else unselectedText,
        animationSpec = animSpec,
        label = "featureTabText"
    )
    val bgCol by animateColorAsState(
        targetValue = if (selected) accent.copy(alpha = 0.12f) else Color.Transparent,
        animationSpec = animSpec,
        label = "featureTabBg"
    )
    Box(
        Modifier
            .clip(shape)
            .background(bgCol)
            .border(1.dp, borderCol, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = 12.sp,
            color = txtCol,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
        )
    }
}
