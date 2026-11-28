package net.xinkong.furagent.shared.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.i18n.Localization

/**
 * 双端统一的可折叠面板骨架（工作流步骤、工具组、推理块共用）。
 *
 * 交互状态（默认展开 / 执行中自动展开 / 用户手动干预后不再自动收起）只在这里维护一份；
 * 容器色、内容色、圆角与边框透明度由平台注入，保留各自主题观感。
 *
 * @param accent       强调色，用于边框、执行进度圈
 * @param containerColor 面板底色
 * @param contentColor 展开箭头颜色
 * @param shape        面板圆角
 * @param borderAlpha  边框透明度（桌面 0.3 / 手机 0.45）
 */
@Composable
fun FurCollapsiblePanel(
    accent: Color,
    containerColor: Color,
    contentColor: Color,
    shape: Shape,
    borderAlpha: Float = 0.4f,
    isRunning: Boolean = false,
    modifier: Modifier = Modifier,
    /** 默认展开，且任务结束不自动收起（工作过程用；工具组保持默认折叠）。 */
    defaultExpanded: Boolean = false,
    header: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    var expanded by remember { mutableStateOf(isRunning || defaultExpanded) }
    var userToggled by remember { mutableStateOf(false) }
    LaunchedEffect(isRunning) {
        if (!isRunning && !userToggled && !defaultExpanded) expanded = false
    }

    Column(modifier.fillMaxWidth()) {
        Surface(
            color = containerColor,
            shape = shape,
            border = BorderStroke(1.dp, accent.copy(alpha = borderAlpha)),
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .clickable {
                    expanded = !expanded
                    userToggled = true
                }
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                header()
                Spacer(Modifier.weight(1f))
                // 运行中的动态提示，让新手一眼看出「还在执行」而不是卡住
                if (isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = accent
                    )
                    Spacer(Modifier.width(8.dp))
                }
                val rotation by animateFloatAsState(
                    targetValue = if (expanded) 180f else 0f,
                    animationSpec = spring(dampingRatio = 0.7f, stiffness = 400f),
                    label = "collapsibleArrow"
                )
                Icon(
                    Icons.Default.ExpandMore,
                    contentDescription = if (expanded) Localization.t("common.collapse") else Localization.t("ui.expand"),
                    tint = contentColor,
                    modifier = Modifier
                        .size(16.dp)
                        .graphicsLayer { rotationZ = rotation }
                )
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = furSpec(Motion.EXPAND_MS),
                expandFrom = Alignment.Top
            ) + fadeIn(furSpec(Motion.NORMAL_MS)),
            exit = shrinkVertically(
                animationSpec = furSpec(Motion.NORMAL_MS),
                shrinkTowards = Alignment.Top
            ) + fadeOut(furSpec(Motion.QUICK_MS))
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, start = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                content()
            }
        }
    }
}
