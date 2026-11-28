package net.xinkong.furagent.shared.util

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.atan2
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import net.xinkong.furagent.shared.icons.Icons

/**
 * 行内代码背景的 annotation tag。
 *
 * 背景不能用 SpanStyle.background 画：Compose 的 TextAnnotatedStringNode.draw()
 * 先画 selection 高亮、后画文本（含 span 背景），于是代码底色会盖在选区之上，
 * 选中时像「浮在选中层上方的深块」。改由 [drawInlineCodeBackgrounds] 在 Text 的
 * drawBehind 里画，顺序就在选区之前，和代码块 Box 背景的层级一致。
 */
private const val INLINE_CODE_BG_TAG = "inlineCodeBg"

/**
 * 在 Text 的 drawBehind 中绘制行内代码底色。
 *
 * 调用方必须把 [text] 里行内代码的范围用 [INLINE_CODE_BG_TAG] 标注好。
 * 用 getPathForRange 取每行实际占位（含首尾空格），逐段填充，换行时自然断开。
 */
internal fun DrawScope.drawInlineCodeBackgrounds(text: AnnotatedString, layoutResult: TextLayoutResult, color: Color) {
    text.getStringAnnotations(INLINE_CODE_BG_TAG, 0, text.length).forEach { range ->
        if (range.start >= range.end) return@forEach
        val path = try {
            layoutResult.getPathForRange(range.start, range.end)
        } catch (_: Exception) {
            null
        }
        if (path != null) drawPath(path, color)
    }
}

/** 给 Text 挂上「绘制在选区之下」的行内代码底色。layoutResult 由 Text 的 onTextLayout 回填。 */
internal fun Modifier.inlineCodeBackground(
    text: AnnotatedString,
    layoutResult: () -> TextLayoutResult?,
    color: Color
): Modifier = drawBehind {
    layoutResult()?.let { drawInlineCodeBackgrounds(text, it, color) }
}

/**
 * Markdown 渲染配色。
 *
 * @Immutable 很关键：调用方每次重组都会 new 一个 MarkdownColors，
 * 不加这个注解 Compose 会认为参数变了，导致下游 pointerInput 的 key 变化、
 * 手势检测器反复重建——表现就是「文字有时能选中、有时选不中」。
 */
@Immutable
data class MarkdownColors(
    val textColor: Color,
    val linkColor: Color,
    val codeBg: Color,
    val quoteColor: Color,
    val dividerColor: Color,
    val tableBorderColor: Color,
    // 代码高亮配色：可选。未指定时由渲染器按 codeBg 明暗自动派生，构造点无需改动。
    val codeKeyword: Color = Color.Unspecified,
    val codeString: Color = Color.Unspecified,
    val codeComment: Color = Color.Unspecified,
    val codeNumber: Color = Color.Unspecified
) {
    /** 代码块高亮调色板：调用方给了就用，否则按背景明暗派生一套协调色。 */
    fun codePalette(): CodeHighlighter.Palette {
        val dark = codeBg.luminance() < 0.5f
        return CodeHighlighter.Palette(
            plain = textColor,
            keyword = if (codeKeyword != Color.Unspecified) codeKeyword
                      else if (dark) Color(0xFFC792EA) else Color(0xFF8B3CCF),
            string = if (codeString != Color.Unspecified) codeString
                     else if (dark) Color(0xFFA5D6A7) else Color(0xFF2E7D32),
            comment = if (codeComment != Color.Unspecified) codeComment
                      else textColor.copy(alpha = 0.55f),
            number = if (codeNumber != Color.Unspecified) codeNumber
                     else if (dark) Color(0xFFF78C6C) else Color(0xFFB6531A),
            function = if (dark) Color(0xFF82AAFF) else Color(0xFF1E5AA8),
            type = if (dark) Color(0xFFFFCB6B) else Color(0xFF8A6D00)
        )
    }

    private fun Color.luminance(): Float =
        0.2126f * red + 0.7152f * green + 0.0722f * blue
}

@Composable
fun ComposeMarkdownRenderer(
    text: String,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    onLinkClick: ((String) -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onTap: (() -> Unit)? = null,
    /** 代码块右上角复制按钮；不传则不显示。 */
    onCopyCode: ((String) -> Unit)? = null
) {
    val blocks = remember(text) { MarkdownParser.parseBlocks(text) }

    Column(modifier = modifier) {
        blocks.forEachIndexed { index, block ->
            // key(block) 让每个块独立记忆：流式输出时只有最后一块在变，
            // 前面的块不会因为父组件重组而重新解析行内 markdown。
            key(index, block) {
                RenderBlock(block, colors, maxLines, onLinkClick, onLongPress, onTap, onCopyCode)
            }
            if (index < blocks.size - 1) {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
internal fun RenderBlock(
    block: MdBlock,
    colors: MarkdownColors,
    maxLines: Int,
    onLinkClick: ((String) -> Unit)?,
    onLongPress: (() -> Unit)?,
    onTap: (() -> Unit)?,
    onCopyCode: ((String) -> Unit)? = null
) {
    when (block) {
        is MdBlock.Heading -> {
            val fontSize = when (block.level) {
                1 -> 20.sp
                2 -> 18.sp
                3 -> 16.sp
                else -> 15.sp
            }
            MarkdownStyledText(
                text = remember(block.text, colors, fontSize) {
                    buildInlineAnnotatedString(block.text, colors, fontSize, true)
                },
                colors = colors,
                maxLines = maxLines,
                onLinkClick = onLinkClick,
                onLongPress = onLongPress,
                onTap = onTap,
                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)
            )
        }

        is MdBlock.Paragraph -> {
            MarkdownStyledText(
                text = remember(block.text, colors) {
                    buildInlineAnnotatedString(block.text, colors, 14.sp, false)
                },
                colors = colors,
                maxLines = maxLines,
                onLinkClick = onLinkClick,
                onLongPress = onLongPress,
                onTap = onTap
            )
        }

        is MdBlock.BulletList -> {
            Column(modifier = Modifier.padding(start = 4.dp)) {
                block.items.forEach { item ->
                    Row(modifier = Modifier.padding(vertical = 2.dp)) {
                        Text(
                            text = "\u2022",
                            color = colors.textColor,
                            fontSize = 14.sp,
                            modifier = Modifier.width(16.dp).padding(top = 2.dp)
                        )
                        MarkdownStyledText(
                            text = remember(item, colors) {
                                buildInlineAnnotatedString(item, colors, 14.sp, false)
                            },
                            colors = colors,
                            maxLines = maxLines,
                            onLinkClick = onLinkClick,
                            onLongPress = onLongPress,
                            onTap = onTap
                        )
                    }
                }
            }
        }

        is MdBlock.OrderedList -> {
            Column(modifier = Modifier.padding(start = 4.dp)) {
                block.items.forEachIndexed { index, item ->
                    Row(modifier = Modifier.padding(vertical = 2.dp)) {
                        Text(
                            text = "${block.start + index}.",
                            color = colors.textColor,
                            fontSize = 14.sp,
                            modifier = Modifier.width(24.dp).padding(top = 2.dp)
                        )
                        MarkdownStyledText(
                            text = remember(item, colors) {
                                buildInlineAnnotatedString(item, colors, 14.sp, false)
                            },
                            colors = colors,
                            maxLines = maxLines,
                            onLinkClick = onLinkClick,
                            onLongPress = onLongPress,
                            onTap = onTap
                        )
                    }
                }
            }
        }

        is MdBlock.Quote -> {
            Row(
                modifier = Modifier
                    .padding(vertical = 4.dp)
                    .fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .padding(end = 12.dp)
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(colors.quoteColor, RoundedCornerShape(2.dp))
                )
                MarkdownStyledText(
                    text = remember(block.text, colors) {
                        buildInlineAnnotatedString(block.text, colors, 14.sp, false, italic = true)
                    },
                    colors = colors,
                    maxLines = maxLines,
                    onLinkClick = onLinkClick,
                    onLongPress = onLongPress,
                    onTap = onTap
                )
            }
        }

        is MdBlock.CodeBlock -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.codeBg, RoundedCornerShape(6.dp))
            ) {
                // 复制按钮放在 Text 之外的兄弟节点。zIndex(2f) 保证它绘制在代码 Column 之上、
                // 命中测试也优先——否则后声明的 Column(horizontalScroll) 会盖住按钮导致点不到。
                if (onCopyCode != null) {
                    IconButton(
                        onClick = { onCopyCode(block.code) },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(2.dp)
                            .zIndex(2f)
                            .background(colors.codeBg, RoundedCornerShape(4.dp))
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_code"),
                            tint = colors.textColor.copy(alpha = 0.7f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Column(modifier = Modifier.padding(12.dp)) {
                    if (block.language.isNotBlank()) {
                        Text(
                            text = block.language,
                            fontSize = 10.sp,
                            color = colors.textColor.copy(alpha = 0.5f),
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    // 语法高亮：只改样式不改文本，复制仍是原代码。
                    val codeText = remember(block.code, block.language, colors) {
                        if (block.code.isBlank()) AnnotatedString(block.code)
                        else CodeHighlighter.highlight(block.code, block.language, colors.codePalette())
                    }
                    Text(
                        text = codeText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        color = colors.textColor,
                        lineHeight = 18.sp,
                        modifier = Modifier.horizontalScroll(rememberScrollState())
                    )
                }
            }
        }

        is MdBlock.Formula -> {
            // 块级公式：居中显示，左右留白；轻量 LaTeX 渲染，复制仍是原始 latex。
            Box(
                Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                MarkdownStyledText(
                    text = remember(block.latex, block.display) {
                        LatexRenderer.render(block.latex, block.display)
                    },
                    colors = colors,
                    maxLines = maxLines,
                    onLinkClick = null,
                    onLongPress = onLongPress,
                    onTap = onTap
                )
            }
        }

        is MdBlock.Mermaid -> {
            val diagram = remember(block.code) { MermaidLayout.parse(block.code) }
            val placement = remember(diagram) { MermaidLayout.layout(diagram) }
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(colors.codeBg, RoundedCornerShape(6.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "DIAGRAM · ${diagram.title.ifBlank { diagram.kind.uppercase() }}",
                    fontSize = 10.sp,
                    color = colors.textColor.copy(alpha = 0.5f),
                    fontFamily = FontFamily.Monospace
                )
                if (placement.nodes.isEmpty() && placement.groups.isEmpty()) {
                    Text("(空图)", fontSize = 11.sp, color = colors.textColor.copy(alpha = 0.5f))
                } else {
                    DiagramCanvas(placement, colors)
                }
            }
        }

        is MdBlock.Divider -> {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                thickness = 1.dp,
                color = colors.dividerColor
            )
        }

        is MdBlock.Table -> {
            RenderTable(block, colors)
        }
    }
}

/**
 * 把 [MermaidLayout.Placement] 画成规范方框连线图。
 *
 * 底层 Canvas 画连线（含回边右侧绕行）与箭头，上层 Box 画节点形状与文字。
 * 文字不进 Canvas，避开 drawText 的跨平台 API 风险，双端一致。
 */
private fun diagramPath(shape: String, w: Float, h: Float): Path = Path().apply {
    when (shape) {
        "diamond" -> {
            moveTo(w / 2f, 0f); lineTo(w, h / 2f); lineTo(w / 2f, h); lineTo(0f, h / 2f); close()
        }
        "hexagon" -> {
            moveTo(w * 0.22f, 0f); lineTo(w * 0.78f, 0f); lineTo(w, h / 2f)
            lineTo(w * 0.78f, h); lineTo(w * 0.22f, h); lineTo(0f, h / 2f); close()
        }
        else -> {
            moveTo(0f, 0f); lineTo(w, 0f); lineTo(w, h); lineTo(0f, h); close()
        }
    }
}

@Composable
private fun DiagramCanvas(placement: MermaidLayout.Placement, colors: MarkdownColors) {
    // 富结构图（@group）走卡片面板渲染；普通图保持原有方框连线路径。
    if (placement.groups.isNotEmpty()) {
        RichDiagramCanvas(placement, colors)
        return
    }
    val cols = placement.cols.coerceAtLeast(1)
    val rows = placement.rows.coerceAtLeast(1)
    val nodeH = 44.dp
    val rowGap = 42.dp
    val rowStep = nodeH + rowGap
    val totalH = rowStep * rows - rowGap
    val lineColor = colors.linkColor
    val busReserve = 26.dp   // 右侧预留给回边绕行，避免回边压在节点上

    BoxWithConstraints(Modifier.fillMaxWidth().height(totalH)) {
        val canvasW = maxWidth
        val colStep = (canvasW - busReserve) / cols
        val sidePad = 4.dp
        val nodeW = (colStep - sidePad * 2).coerceAtLeast(52.dp)

        fun nodeCenter(n: MermaidLayout.PlacedNode): Offset = Offset(
            colStep.value * n.col + colStep.value / 2,
            rowStep.value * n.row + nodeH.value / 2
        )

        /** 统一返回 dp 折线；Canvas 内再乘 density 转 px，标签直接用 dp。 */
        fun route(e: MermaidLayout.PlacedEdge): List<Offset> {
            val a = nodeCenter(e.from)
            val b = nodeCenter(e.to)
            val halfW = nodeW.value / 2f
            val halfH = nodeH.value / 2f
            if (e.isBack || b.y <= a.y) {
                // 回边 / 同层反向：从源右侧出，走右侧总线绕回目标右侧
                val busX = canvasW.value - 10f - e.lane * 7f
                return listOf(
                    Offset(a.x + halfW, a.y),
                    Offset(busX, a.y),
                    Offset(busX, b.y),
                    Offset(b.x + halfW, b.y)
                )
            }
            if (b.y == a.y && b.x > a.x) {
                return listOf(Offset(a.x + halfW, a.y), Offset(b.x - halfW, b.y))
            }
            return listOf(Offset(a.x, a.y + halfH), Offset(b.x, b.y - halfH))
        }

        Canvas(Modifier.matchParentSize()) {
            placement.edges.forEach { e ->
                val pts = route(e)
                val effect = if (e.dashed) PathEffect.dashPathEffect(floatArrayOf(7f, 5f), 0f) else null
                for (i in 0 until pts.size - 1) {
                    val p = Offset(pts[i].x * density, pts[i].y * density)
                    val q = Offset(pts[i + 1].x * density, pts[i + 1].y * density)
                    drawLine(lineColor, p, q, strokeWidth = 1.4f, pathEffect = effect)
                }
                if (e.arrow && pts.size >= 2) {
                    val endDp = pts.last()
                    val prevDp = pts[pts.size - 2]
                    val end = Offset(endDp.x * density, endDp.y * density)
                    val ang = atan2(endDp.y - prevDp.y, endDp.x - prevDp.x)
                    val wing = 8.dp.toPx()
                    val spread = 0.42
                    val l1 = Offset(
                        end.x - wing * cos(ang - spread).toFloat(),
                        end.y - wing * sin(ang - spread).toFloat()
                    )
                    val l2 = Offset(
                        end.x - wing * cos(ang + spread).toFloat(),
                        end.y - wing * sin(ang + spread).toFloat()
                    )
                    drawLine(lineColor, end, l1, strokeWidth = 1.4f)
                    drawLine(lineColor, end, l2, strokeWidth = 1.4f)
                }
            }
        }

        placement.nodes.forEach { n ->
            // 判断/六边形用强调色描边，一眼区分语义节点与普通方框
            val semantic = n.shape == "diamond" || n.shape == "hexagon"
            val nodeColor = if (semantic) colors.quoteColor else lineColor
            val corner = when (n.shape) {
                "circle", "stadium" -> RoundedCornerShape(50)
                "round" -> RoundedCornerShape(14.dp)
                else -> RoundedCornerShape(8.dp)
            }
            var mod = Modifier
                .offset(x = colStep * n.col + sidePad, y = rowStep * n.row)
                .width(nodeW)
                .height(nodeH)
            mod = if (semantic) {
                mod.drawBehind {
                    val path = diagramPath(n.shape, size.width, size.height)
                    drawPath(path, colors.codeBg)
                    drawPath(path, nodeColor, style = Stroke(width = 1.4.dp.toPx()))
                }
            } else {
                mod.border(1.dp, nodeColor.copy(alpha = 0.75f), corner)
                    .background(colors.codeBg, corner)
            }
            Box(mod) {
                Text(
                    text = n.label,
                    fontSize = if (semantic) 10.sp else 11.sp,
                    color = colors.textColor,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }

        placement.edges.forEach { e ->
            val label = e.label
            if (label.isBlank() || label.length > 12) return@forEach
            val pts = route(e)
            val anchor = if (e.isBack && pts.size >= 4) {
                Offset(pts[1].x, (pts[1].y + pts[2].y) / 2f)
            } else {
                Offset((pts.first().x + pts.last().x) / 2f, (pts.first().y + pts.last().y) / 2f)
            }
            val lx = (anchor.x - 20f).coerceIn(0f, (canvasW.value - 40f).coerceAtLeast(0f))
            Box(
                Modifier
                    .offset(x = lx.dp, y = anchor.y.dp - 8.dp)
                    .width(40.dp)
                    .height(16.dp)
                    .background(colors.codeBg)
            ) {
                Text(
                    text = label,
                    fontSize = 9.sp,
                    color = lineColor,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }
    }
}

/**
 * 富结构图：浅色大容器里并排若干彩色分组面板，面板内是双行文字卡片；
 * 底部用带箭头的说明行和小标签承载「组间规则 / 实现注记」。
 * 普通流程图不走这里，保持原有像素级渲染。
 */
@Composable
private fun RichDiagramCanvas(p: MermaidLayout.Placement, colors: MarkdownColors) {
    val outer = RoundedCornerShape(12.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .border(1.dp, colors.dividerColor, outer)
            .background(colors.codeBg.copy(alpha = 0.5f), outer)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (p.title.isNotBlank()) {
            Text(
                text = p.title,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.textColor
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            p.groups.forEach { g ->
                val panel = RoundedCornerShape(10.dp)
                Column(
                    Modifier
                        .weight(1f)
                        .background(Color(g.color).copy(alpha = 0.10f), panel)
                        .border(1.dp, Color(g.color).copy(alpha = 0.45f), panel)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = g.title,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(g.color),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (g.subtitle.isNotBlank()) {
                        Text(
                            text = g.subtitle,
                            fontSize = 10.sp,
                            color = colors.textColor.copy(alpha = 0.65f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    p.nodes.filter { it.groupId == g.id }.forEach { n ->
                        val card = RoundedCornerShape(6.dp)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .background(Color(n.color).copy(alpha = 0.16f), card)
                                .border(1.dp, Color(n.color).copy(alpha = 0.55f), card)
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = n.label,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.textColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (n.subtitle.isNotBlank()) {
                                Text(
                                    text = n.subtitle,
                                    fontSize = 9.sp,
                                    color = colors.textColor.copy(alpha = 0.72f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        // 无归属节点（混写 @group 与普通节点时）兜底展示，避免内容消失。
        val loose = p.nodes.filter { it.groupId.isBlank() }
        if (loose.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                loose.forEach { n ->
                    val card = RoundedCornerShape(6.dp)
                    Column(
                        Modifier
                            .weight(1f)
                            .background(Color(n.color).copy(alpha = 0.14f), card)
                            .border(1.dp, Color(n.color).copy(alpha = 0.5f), card)
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text(n.label, fontSize = 11.sp, color = colors.textColor, maxLines = 1)
                        if (n.subtitle.isNotBlank()) {
                            Text(
                                n.subtitle,
                                fontSize = 9.sp,
                                color = colors.textColor.copy(alpha = 0.72f),
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // 带标注的箭头说明：对应「当前组可见集合 = 全局层 + 本组层」这类关键规则。
        p.edges.filter { it.label.isNotBlank() }.forEach { e ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("→", fontSize = 13.sp, color = colors.linkColor)
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "${e.from.label} → ${e.to.label}：${e.label}",
                    fontSize = 10.sp,
                    color = colors.textColor.copy(alpha = 0.8f)
                )
            }
        }
        if (p.note.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.width(18.dp).height(24.dp)) {
                    val x = size.width / 2f
                    drawLine(colors.linkColor, Offset(x, 0f), Offset(x, size.height - 7f), strokeWidth = 1.3f)
                    drawLine(colors.linkColor, Offset(x - 4f, size.height - 9f), Offset(x, size.height), strokeWidth = 1.3f)
                    drawLine(colors.linkColor, Offset(x + 4f, size.height - 9f), Offset(x, size.height), strokeWidth = 1.3f)
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = p.note,
                    fontSize = 10.sp,
                    color = colors.textColor.copy(alpha = 0.78f)
                )
            }
        }

        if (p.badges.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                p.badges.forEach { b ->
                    val pill = RoundedCornerShape(10.dp)
                    Text(
                        text = b,
                        fontSize = 9.sp,
                        color = colors.linkColor,
                        modifier = Modifier
                            .border(1.dp, colors.linkColor.copy(alpha = 0.42f), pill)
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun RenderTable(table: MdBlock.Table, colors: MarkdownColors) {
    if (table.headers.isEmpty()) return
    val colCount = table.headers.size
    val weight = 1f / colCount

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, colors.tableBorderColor, RoundedCornerShape(4.dp))
    ) {
        Row(modifier = Modifier.fillMaxWidth().background(colors.codeBg.copy(alpha = 0.5f))) {
            table.headers.forEach { header ->
                MarkdownStyledText(
                    text = remember(header, colors) {
                        buildInlineAnnotatedString(header, colors, 14.sp, true)
                    },
                    colors = colors,
                    modifier = Modifier.weight(weight).padding(8.dp),
                    maxLines = Int.MAX_VALUE
                )
            }
        }
        HorizontalDivider(color = colors.tableBorderColor)

        table.rows.forEachIndexed { rowIndex, row ->
            Row(modifier = Modifier.fillMaxWidth()) {
                for (i in 0 until colCount) {
                    val cellText = row.getOrElse(i) { "" }
                    MarkdownStyledText(
                        text = remember(cellText, colors) {
                            buildInlineAnnotatedString(cellText, colors, 14.sp, false)
                        },
                        colors = colors,
                        modifier = Modifier.weight(weight).padding(8.dp),
                        maxLines = Int.MAX_VALUE
                    )
                }
            }
            if (rowIndex < table.rows.size - 1) {
                HorizontalDivider(color = colors.tableBorderColor.copy(alpha = 0.3f))
            }
        }
    }
}

/**
 * 统一处理点击、长按和链接跳转的 Text 组件
 * 完美兼容 SelectionContainer
 */
@Composable
private fun MarkdownStyledText(
    text: AnnotatedString,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
    maxLines: Int,
    onLinkClick: ((String) -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onTap: (() -> Unit)? = null
) {
    var layoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }

    // 关键：pointerInput 的 key 只能是稳定值。
    // 过去把 onLinkClick / onTap / onLongPress 三个 lambda 也放进 key，
    // 而调用方每次重组都内联新建 lambda → key 变化 → detectTapGestures 协程被取消重建，
    // 400ms 的长按计时反复归零。滚动长消息时列表持续重组，
    // 于是「按住气泡按不到，必须翻到最上面静止后才能选中」。
    // 改用 rememberUpdatedState 读取最新回调，key 只留纯字符串。
    val textKey = text.text
    val latestLink by rememberUpdatedState(onLinkClick)
    val latestTap by rememberUpdatedState(onTap)
    val latestLong by rememberUpdatedState(onLongPress)
    val hasGesture = onLinkClick != null || onTap != null || onLongPress != null

    Text(
        text = text,
        modifier = modifier
            .inlineCodeBackground(text, { layoutResult }, colors.codeBg)
            .pointerInput(textKey, hasGesture) {
            if (hasGesture) {
                detectTapGestures(
                    onLongPress = { latestLong?.invoke() },
                    onTap = { offset ->
                        val layout = layoutResult
                        val link = latestLink
                        val hitLink = if (layout != null && link != null) {
                            try {
                                val pos = layout.getOffsetForPosition(offset)
                                text.getStringAnnotations("url", pos, pos).firstOrNull()
                            } catch (_: Exception) { null }
                        } else null

                        if (hitLink != null) {
                            link?.invoke(hitLink.item)
                        } else {
                            latestTap?.invoke()
                        }
                    }
                )
            }
        },
        onTextLayout = { layoutResult = it },
        color = colors.textColor,
        lineHeight = 22.sp, // 统一行高
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis
    )
}

internal fun buildInlineAnnotatedString(
    text: String,
    colors: MarkdownColors,
    fontSize: androidx.compose.ui.unit.TextUnit,
    bold: Boolean,
    italic: Boolean = false
): AnnotatedString {
    val spans = MarkdownParser.parseInline(text)
    return buildAnnotatedString {
        spans.forEach { span ->
            when (span) {
                is MdSpan.Text -> withStyle(SpanStyle(fontSize = fontSize, fontWeight = if (bold) FontWeight.Bold else null, fontStyle = if (italic) FontStyle.Italic else null)) { append(span.text) }
                is MdSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = colors.textColor, fontSize = fontSize, fontStyle = if (italic) FontStyle.Italic else null)) { append(span.text) }
                is MdSpan.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = colors.textColor, fontSize = fontSize, fontWeight = if (bold) FontWeight.Bold else null)) { append(span.text) }
                is MdSpan.BoldItalic -> withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic, color = colors.textColor, fontSize = fontSize)) { append(span.text) }
                is MdSpan.InlineCode -> {
                    // 底色由 drawBehind 画（见 INLINE_CODE_BG_TAG），不再放进 SpanStyle.background：
                    // Compose 先画选区、后画 span 背景，放在 span 里会盖住选区。
                    pushStringAnnotation(tag = INLINE_CODE_BG_TAG, annotation = "")
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = colors.textColor, fontSize = fontSize * 0.9f)) { append(" ${span.text} ") }
                    pop()
                }
                is MdSpan.Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = colors.textColor, fontSize = fontSize)) { append(span.text) }
                is MdSpan.Link -> {
                    pushStringAnnotation(tag = "url", annotation = span.url)
                    // 来源引用角标：[1](url) 这类纯数字链接渲染成上标小角标（可点击），
                    // 与 chat-demo 的 [1] 引用一致；普通文字链接保持下划线原样。
                    if (span.text.matches(Regex("""^\d{1,2}$"""))) {
                        withStyle(
                            SpanStyle(
                                color = colors.linkColor,
                                fontSize = fontSize * 0.72f,
                                fontWeight = FontWeight.Bold,
                                baselineShift = BaselineShift.Superscript
                            )
                        ) { append(span.text) }
                    } else {
                        withStyle(SpanStyle(color = colors.linkColor, textDecoration = TextDecoration.Underline, fontSize = fontSize, fontWeight = if (bold) FontWeight.Bold else null)) { append(span.text) }
                    }
                    pop()
                }
            }
        }
    }
}
