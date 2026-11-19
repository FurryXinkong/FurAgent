package net.xinkong.furagent.shared.util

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import net.xinkong.furagent.shared.icons.Icons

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
    val tableBorderColor: Color
)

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
                    Text(
                        text = block.code,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        color = colors.textColor,
                        lineHeight = 18.sp,
                        modifier = Modifier.horizontalScroll(rememberScrollState())
                    )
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
        modifier = modifier.pointerInput(textKey, hasGesture) {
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
                is MdSpan.InlineCode -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = colors.codeBg, color = colors.textColor, fontSize = fontSize * 0.9f)) { append(" ${span.text} ") }
                is MdSpan.Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = colors.textColor, fontSize = fontSize)) { append(span.text) }
                is MdSpan.Link -> {
                    pushStringAnnotation(tag = "url", annotation = span.url)
                    withStyle(SpanStyle(color = colors.linkColor, textDecoration = TextDecoration.Underline, fontSize = fontSize, fontWeight = if (bold) FontWeight.Bold else null)) { append(span.text) }
                    pop()
                }
            }
        }
    }
}
