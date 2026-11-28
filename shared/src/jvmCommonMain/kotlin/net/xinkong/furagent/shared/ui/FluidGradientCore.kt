package net.xinkong.furagent.shared.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 双端统一的灰黑渐变色板与滑块骨架。
 *
 * 色板唯一真相源：浅色 #1C1C1E -> #5A6068，深色 #F5F5F7 -> #AEB4BC。
 * 主题源与轨道/滑块色由平台注入，两端视觉保持一致。
 */
object FluidGradientCore {
    val LightStart = Color(0xFF1C1C1E)
    val LightEnd = Color(0xFF5A6068)
    val DarkStart = Color(0xFFF5F5F7)
    val DarkEnd = Color(0xFFAEB4BC)

    fun start(isDark: Boolean): Color = if (isDark) DarkStart else LightStart
    fun end(isDark: Boolean): Color = if (isDark) DarkEnd else LightEnd

    fun horizontal(isDark: Boolean, alpha: Float = 1f): Brush = Brush.horizontalGradient(
        listOf(start(isDark).copy(alpha = alpha), end(isDark).copy(alpha = alpha))
    )

    /** 整条渐变按进度压缩到填充宽度，滑块任意位置都能看到完整过渡。 */
    fun horizontalProgress(isDark: Boolean, fraction: Float): Brush {
        val f = fraction.coerceIn(0f, 1f)
        return Brush.horizontalGradient(
            colorStops = arrayOf(0f to start(isDark), f.coerceAtLeast(0.001f) to end(isDark))
        )
    }

    fun diagonal(isDark: Boolean, alpha: Float = 1f): Brush = Brush.linearGradient(
        listOf(start(isDark).copy(alpha = alpha), end(isDark).copy(alpha = alpha))
    )

    /** 带灰黑渐变轨道的滑块；原生交互（拖拽/键盘/无障碍）全部保留。 */
    @OptIn(ExperimentalMaterial3Api::class)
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
        animated: Boolean = false,
        isDark: Boolean,
        thumbColor: Color,
        trackColor: Color
    ) {
        val span = valueRange.endInclusive - valueRange.start
        val rawFraction = if (span > 0f) ((value - valueRange.start) / span).coerceIn(0f, 1f) else 0f
        val animatedFraction by animateFloatAsState(
            targetValue = rawFraction,
            animationSpec = tween(durationMillis = 180),
            label = "gradientSliderFill"
        )
        val fraction = if (animated) animatedFraction else rawFraction

        Slider(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier,
            enabled = enabled,
            valueRange = valueRange,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = Color.Transparent,
                activeTrackColor = Color.Transparent,
                inactiveTrackColor = Color.Transparent,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
                disabledThumbColor = Color.Transparent,
                disabledActiveTrackColor = Color.Transparent,
                disabledInactiveTrackColor = Color.Transparent
            ),
            thumb = {
                Box(
                    Modifier
                        .size(thumbSize)
                        .shadow(1.5.dp, CircleShape)
                        .background(thumbColor, CircleShape)
                )
            },
            track = { _ ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(trackHeight)
                        .clip(CircleShape)
                        .background(trackColor)
                ) {
                    if (fraction > 0f) {
                        Box(
                            Modifier
                                .fillMaxWidth(fraction)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(horizontalProgress(isDark, fraction))
                        )
                    }
                }
            }
        )
    }
}
