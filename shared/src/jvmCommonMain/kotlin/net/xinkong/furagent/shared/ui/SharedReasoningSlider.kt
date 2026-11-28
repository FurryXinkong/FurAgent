package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.xinkong.furagent.shared.ThinkingLevel
import kotlin.math.roundToInt

/**
 * 双端统一的推理强度滑块骨架。
 *
 * GradientSlider 的渐变配色由平台注入（手机灰黑 / 桌面蓝紫），
 * 档位映射与步进逻辑只在这里维护一份。
 */
@Composable
fun SharedReasoningSlider(
    level: ThinkingLevel,
    onChange: (ThinkingLevel) -> Unit,
    gradientSlider: @Composable (
        value: Float,
        onValueChange: (Float) -> Unit,
        valueRange: ClosedFloatingPointRange<Float>,
        steps: Int,
        trackHeight: androidx.compose.ui.unit.Dp,
        thumbSize: androidx.compose.ui.unit.Dp,
        animated: Boolean,
        modifier: Modifier
    ) -> Unit
) {
    val levels = ThinkingLevel.uiOrder()
    val lastIndex = (levels.size - 1).coerceAtLeast(1)
    val currentIndex = levels.indexOf(level).coerceIn(0, lastIndex).toFloat()

    gradientSlider(
        currentIndex,
        { v ->
            val idx = v.roundToInt().coerceIn(0, lastIndex)
            if (levels[idx] != level) onChange(levels[idx])
        },
        0f..lastIndex.toFloat(),
        (levels.size - 2).coerceAtLeast(0),
        8.dp,
        18.dp,
        true,
        Modifier.padding(horizontal = 4.dp)
    )
}
