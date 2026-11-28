package net.xinkong.furagent.shared.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.icons.Icons

/**
 * 双端统一的消息渲染件骨架。
 *
 * 颜色、圆角等主题差异由调用方注入，交互状态与动画只在这里维护一份。
 */
object MessageRenderers {

    /** 实时推理步骤：推理中逐行展开，带脉冲指示点。 */
    @Composable
    fun LiveReasoningStep(
        text: String,
        arrowColor: Color,
        accent: Color,
        bodyColor: Color
    ) {
        var expanded by remember { mutableStateOf(true) }
        val lineCount = remember(text) { text.count { it == '\n' } + 1 }
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                val rotation by animateFloatAsState(
                    targetValue = if (expanded) 90f else 0f,
                    animationSpec = spring(dampingRatio = 0.7f, stiffness = 400f),
                    label = "liveReasoningArrow"
                )
                Icon(
                    Icons.Default.ChevronRight,
                    contentDescription = if (expanded) Localization.t("common.collapse") else Localization.t("ui.expand"),
                    tint = arrowColor,
                    modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = rotation }
                )
                Spacer(Modifier.width(6.dp))
                PulsingDot(accent)
                Spacer(Modifier.width(6.dp))
                Text(
                    Localization.t("ui.wp_thinking_line", lineCount),
                    fontSize = 12.sp,
                    color = accent.copy(alpha = 0.9f)
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(
                    animationSpec = furSpec(Motion.QUICK_MS),
                    expandFrom = Alignment.Top
                ),
                exit = shrinkVertically(furSpec(Motion.QUICK_MS), shrinkTowards = Alignment.Top)
            ) {
                Column(Modifier.padding(start = 20.dp, top = 4.dp)) {
                    Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = bodyColor)
                }
            }
        }
    }

    /** 已完成推理的折叠面板。 */
    @Composable
    fun ReasoningPanel(
        text: String,
        accent: Color,
        muted: Color,
        bodyColor: Color,
        headerShape: Shape? = null
    ) {
        var expanded by remember { mutableStateOf(false) }
        val lines = remember(text) { text.count { it == '\n' } + 1 }
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { if (headerShape != null) it.clip(headerShape) else it }
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Psychology,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(Localization.t("ui.deep_thinking_line", lines), fontSize = 11.sp, color = muted)
                Spacer(Modifier.weight(1f))
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) Localization.t("common.collapse") else Localization.t("ui.expand"),
                    tint = muted,
                    modifier = Modifier.size(14.dp)
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(
                    animationSpec = furSpec(Motion.NORMAL_MS),
                    expandFrom = Alignment.Top
                ) + fadeIn(furSpec(Motion.QUICK_MS)),
                exit = shrinkVertically(
                    animationSpec = furSpec(Motion.NORMAL_MS),
                    shrinkTowards = Alignment.Top
                ) + fadeOut(furSpec(Motion.QUICK_MS))
            ) {
                Text(
                    text,
                    fontSize = 12.sp,
                    color = bodyColor,
                    modifier = Modifier.padding(start = 20.dp, top = 4.dp)
                )
            }
        }
    }

    /** diff 补丁视图：按行着色，不截断（diff 是审计依据）。 */
    @Composable
    fun PatchView(
        patch: String,
        containerColor: Color,
        containerShape: Shape,
        metaColor: Color,
        accent: Color,
        addedColor: Color,
        removedColor: Color,
        bodyColor: Color,
        topPadding: androidx.compose.ui.unit.Dp = 0.dp
    ) {
        val lines = remember(patch) { patch.lines() }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = topPadding)
                .clip(containerShape)
                .background(containerColor)
                .padding(8.dp)
        ) {
            lines.forEach { line ->
                val color = when {
                    line.startsWith("+++") || line.startsWith("---") -> metaColor
                    line.startsWith("@@") -> accent
                    line.startsWith("+") -> addedColor
                    line.startsWith("-") -> removedColor
                    else -> bodyColor
                }
                Text(
                    line,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = color,
                    lineHeight = 16.sp
                )
            }
        }
    }
}
