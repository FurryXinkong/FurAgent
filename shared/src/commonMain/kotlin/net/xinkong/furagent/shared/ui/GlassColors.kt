package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 玻璃拟态颜色工具集。
 *
 * 从 Android（Glass.kt）和 Desktop（Glass.kt）提取的完全相同的 8 个颜色函数 + 高光组件。
 * 两端不再各自实现，统一 import shared 版本。
 */

// ── 玻璃色 ──────────────────────────────────────────────

@Composable
fun glassSheetBg(): Color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)

@Composable
fun glassCardBg(): Color {
    val isDark = LocalFurDark.current
    // 暗底上的半透明卡片会显出彩色光晕，像塑料/玻璃模板；暗色保持接近实心。
    return MaterialTheme.colorScheme.surfaceVariant.copy(
        alpha = if (isDark) GlassRecipe.DARK_CARD_ALPHA else GlassRecipe.LIGHT_CARD_ALPHA
    )
}

@Composable
fun glassCardBorder(): Color {
    val isDark = LocalFurDark.current
    return MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.75f else 0.6f)
}

@Composable
fun glassInputBg(): Color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)

@Composable
fun glassInputBorder(): Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)

@Composable
fun glassDivider(): Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)

@Composable
fun glassFloatingBg(): Color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f)

@Composable
// 页面背景必须完全不透明：0.96 的半透明会在页面过渡时透出底层
// 页面文字（截图里标题旁的 "gent" 字样）与一圈黑边。
// 桌面端不用本函数（走 GlassBackground 渐变），可安全改为不透明。
fun glassPageBg(): Color = MaterialTheme.colorScheme.surface

// ── 玻璃高光 ────────────────────────────────────────────

@Composable
fun GlassSheen(
    modifier: Modifier = Modifier,
    height: Dp = 80.dp,
    alpha: Float = 0.06f
) {
    val isDark = LocalFurDark.current
    val sheenColor = if (isDark) {
        Color.White.copy(alpha = alpha * 0.7f)
    } else {
        Color.White.copy(alpha = alpha * 1.6f)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .background(
                Brush.verticalGradient(
                    colors = listOf(sheenColor, Color.Transparent)
                )
            )
    )
}

// ── 阴影色 ──────────────────────────────────────────────

@Composable
fun glassShadowColor(): Color {
    val isDark = LocalFurDark.current
    return Color.Black.copy(alpha = if (isDark) GlassRecipe.DARK_SHADOW_ALPHA else GlassRecipe.LIGHT_SHADOW_ALPHA)
}

/**
 * 玻璃材质参数（双端唯一真相源）。
 *
 * alpha 用于容器叠加，blur / noise 供桌面 Haze 分档使用；
 * 数值与视觉规范 §2.5 / §3 对齐，端内不再各自写魔法数字。
 */
object GlassRecipe {
    // 内容卡片
    const val LIGHT_CARD_ALPHA = 0.72f
    const val DARK_CARD_ALPHA = 0.92f
    // 工具栏 / TopBar
    const val LIGHT_CHROME_ALPHA = 0.85f
    const val DARK_CHROME_ALPHA = 0.90f
    // Chip / 分段控件
    const val LIGHT_CHIP_ALPHA = 0.70f
    const val DARK_CHIP_ALPHA = 0.86f
    // 浮层 / Toast / Dialog
    const val LIGHT_FLOAT_ALPHA = 0.94f
    const val DARK_FLOAT_ALPHA = 0.95f
    // 高光
    const val LIGHT_SHEEN_ALPHA = 0.08f
    const val DARK_SHEEN_ALPHA = 0.05f
    // 阴影
    const val LIGHT_SHADOW_ALPHA = 0.08f
    const val DARK_SHADOW_ALPHA = 0.24f
    // 桌面 Haze 分档（dp / noise）
    const val CHROME_BLUR_DP = 10f
    const val CARD_BLUR_DP = 18f
    const val FLOAT_BLUR_DP = 24f
    const val CARD_NOISE = 0.03f
    const val FLOAT_NOISE = 0.02f
}
