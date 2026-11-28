package net.xinkong.furagent.shared.ui

import net.xinkong.furagent.shared.ui.furDurationSpec
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.icons.Icons

/**
 * 消息渲染的纯展示基础件（双端唯一真相源）。
 *
 * 原先手机 ChatUI 与桌面 WorkProcessPanel/MessageComponents 各写一份，
 * 逐字相同或仅颜色来源不同（MaterialTheme vs AccentColor）。
 * 颜色由调用方传入，两端视觉保持不变。
 */

/** 树形分支线：isLast 决定竖线是否画到底。 */
@Composable
fun TreeBranch(lineColor: Color, isLast: Boolean, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val x = 7.dp.toPx()
                val y = 14.dp.toPx()
                val branchEnd = 15.dp.toPx()
                val stroke = 2.dp.toPx()
                drawLine(
                    color = lineColor,
                    start = Offset(x, 0f),
                    end = Offset(x, if (isLast) y else size.height),
                    strokeWidth = stroke
                )
                drawLine(
                    color = lineColor,
                    start = Offset(x, y),
                    end = Offset(branchEnd, y),
                    strokeWidth = stroke
                )
            }
            .padding(start = 18.dp)
    ) {
        content()
    }
}

/** 流式输出末尾的闪烁光标。 */
@Composable
fun BlinkingCursor(color: Color) {
    val infiniteTransition = rememberInfiniteTransition(label = "cursor")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.2f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = furDurationSpec<Float>(Motion.SLOW_MS),
            repeatMode = RepeatMode.Reverse
        ),
        label = "cursorAlpha"
    )
    Text(
        "\u258e",
        color = color.copy(alpha = alpha),
        fontSize = 14.sp,
        fontWeight = FontWeight.Bold
    )
}

/** 并行批次头部：「并行 N 个」。 */
@Composable
fun ParallelGroupHeader(count: Int, accent: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.AutoMirrored.Filled.CallSplit,
            contentDescription = null,
            tint = accent.copy(alpha = 0.85f),
            modifier = Modifier.size(13.dp)
        )
        Spacer(Modifier.width(5.dp))
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.parallel_n", count),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = accent.copy(alpha = 0.85f)
        )
    }
}

/** 思考中的脉冲圆点。 */
@Composable
fun PulsingDot(color: Color) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = furDurationSpec<Float>(Motion.SLOW_MS),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )
    Box(
        Modifier.size(6.dp).background(color.copy(alpha = alpha), CircleShape)
    )
}

/**
 * 居中的灰色系统提示胶囊（QQ「消息已撤回」那种），双端唯一实现。
 *
 * 用途：系统提示 / 执行异常 / 压缩进度 / 日期分隔。颜色与圆角由调用方传入，
 * 两端视觉保持各自主题，但布局、裁剪、单行策略只在这里维护一份。
 */
@Composable
fun SystemNoticePill(
    text: String,
    surfaceColor: Color,
    textColor: Color,
    shape: Shape,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    verticalPadding: Dp = 4.dp,
    fontSize: TextUnit = 11.sp,
    fontWeight: FontWeight? = null,
    /** 异常文案可能很长，默认允许换行；日期等短标签传 1 保持单行。 */
    maxLines: Int = Int.MAX_VALUE
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        Surface(color = surfaceColor, shape = shape) {
            Text(
                text = text,
                fontSize = fontSize,
                fontWeight = fontWeight,
                color = textColor,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = horizontalPadding, vertical = verticalPadding)
            )
        }
    }
}

/** 日期分隔胶囊：复用 [SystemNoticePill]，只保留自己的间距与字重。 */
@Composable
fun DateSeparatorChip(
    text: String,
    surfaceColor: Color,
    textColor: Color,
    shape: Shape
) = SystemNoticePill(
    text = text,
    surfaceColor = surfaceColor,
    textColor = textColor,
    shape = shape,
    modifier = Modifier.padding(vertical = 8.dp),
    horizontalPadding = 14.dp,
    verticalPadding = 3.dp,
    fontWeight = FontWeight.Medium,
    maxLines = 1
)

/** 会话底部的轮次 / 步数 / token 状态行：双端共用，避免再写第二套布局。 */
@Composable
fun SessionStatusBar(
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = color
        )
    }
}

/** 底部拖拽把手。 */
@Composable
fun GlassDragHandle(shape: Shape) {
    Box(
        modifier = Modifier
            .padding(vertical = 12.dp)
            .width(36.dp)
            .height(4.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f))
    )
}
