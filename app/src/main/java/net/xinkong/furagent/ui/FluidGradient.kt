package net.xinkong.furagent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import net.xinkong.furagent.shared.ui.FluidGradientCore

/**
 * 流体渐变（手机端）—— 灰黑色板与滑块骨架来自 shared，两端统一。
 * 仅保留主题源与平台色注入，调用点无需改动。
 */
object FluidGradient {
    val LightStart: Color get() = FluidGradientCore.LightStart
    val LightEnd: Color get() = FluidGradientCore.LightEnd
    val DarkStart: Color get() = FluidGradientCore.DarkStart
    val DarkEnd: Color get() = FluidGradientCore.DarkEnd

    @Composable fun start(): Color = FluidGradientCore.start(isDark())
    @Composable fun end(): Color = FluidGradientCore.end(isDark())
    @Composable fun horizontal(alpha: Float = 1f): Brush = FluidGradientCore.horizontal(isDark(), alpha)
    @Composable fun horizontalProgress(fraction: Float): Brush = FluidGradientCore.horizontalProgress(isDark(), fraction)
    @Composable fun diagonal(alpha: Float = 1f): Brush = FluidGradientCore.diagonal(isDark(), alpha)
}

@Composable
private fun isDark(): Boolean = net.xinkong.furagent.ui.theme.LocalFurDark.current

@Composable
fun GradientSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    trackHeight: Dp = 6.dp,
    thumbSize: Dp = 16.dp,
    animated: Boolean = false
) {
    val scheme = MaterialTheme.colorScheme
    val dark = isDark()
    FluidGradientCore.GradientSlider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        trackHeight = trackHeight,
        thumbSize = thumbSize,
        animated = animated,
        isDark = dark,
        thumbColor = when {
            !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.6f)
            dark -> scheme.primary
            else -> Color.White
        },
        trackColor = if (enabled) scheme.surfaceVariant else scheme.surfaceVariant.copy(alpha = 0.5f)
    )
}
