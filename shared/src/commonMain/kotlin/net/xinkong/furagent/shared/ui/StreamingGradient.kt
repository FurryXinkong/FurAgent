package net.xinkong.furagent.shared.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlin.math.pow

/**
 * 给已经带样式的 AnnotatedString 叠加尾部渐隐，保留原有加粗 / 链接 / 代码等样式。
 * 用于流式渲染的「当前活跃行」——那一行已经过 parseInline，用纯 String 版会丢样式。
 *
 * 本函数是流式渐变的唯一实现。旧的 String 版曾零调用（死代码），已删除。
 */
fun applyStreamingGradientToAnnotated(
    source: AnnotatedString,
    baseColor: Color,
    fadeChars: Int = 14
): AnnotatedString {
    val len = source.text.length
    if (len <= 1) return source
    val fade = fadeChars.coerceAtMost(len).coerceAtLeast(1)
    val start = (len - fade).coerceAtLeast(0)
    return buildAnnotatedString {
        append(source)
        for (i in start until len) {
            val alpha = alphaForPositionFromEnd(len - 1 - i, fade)
            if (alpha >= 1f) continue
            addStyle(
                SpanStyle(color = baseColor.copy(alpha = alpha)),
                start = i,
                end = i + 1
            )
        }
    }
}

/**
 * 渐变透明度曲线。
 *
 * @param posFromEnd 从 0（最新字符，最淡）到 fade-1（最老字符，几乎不透明）
 * @param fade       渐变总字符数
 * @return alpha 值 0.0（完全透明）~ 1.0（完全不透明）
 *
 * 曲线：`0.08 + 0.92 * norm^1.3`，norm = posFromEnd / (fade-1)。
 *  - 前段（最新几个字符）变化慢，避免最新字符淡到看不见
 *  - 后段（较老字符）变化快，避免末尾出现硬边界
 *  - 相比线性曲线，视觉上"从雾里浮出来"的过程更自然
 */
private fun alphaForPositionFromEnd(posFromEnd: Int, fade: Int): Float {
    if (fade <= 1) return 1f
    if (posFromEnd >= fade - 1) return 1f
    val norm = posFromEnd.toFloat() / (fade - 1).toFloat()
    return 0.08f + 0.92f * norm.toDouble().pow(1.3).toFloat()
}