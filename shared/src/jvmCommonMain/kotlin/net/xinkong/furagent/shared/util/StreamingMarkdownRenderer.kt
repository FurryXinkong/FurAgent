package net.xinkong.furagent.shared.util

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 流式专用 Markdown 渲染：按行增量，边出边看。
 *
 * 与 [ComposeMarkdownRenderer] 的区别：
 *  - 那个用于**已完成**消息，整段解析一次；
 *  - 本组件用于**正在生成**的消息，把文本拆成「稳定前缀 + 尾部活跃行」：
 *    已换行的部分按块缓存，只有新行完成才解析；最后一行每字符更新只做行内样式。
 *
 * 结果是：用户每一行写完就能看到 Markdown 排版，而不是等气泡结束才一次性刷出来；
 * 同时不会对每个字符做块级解析，避免卡顿。
 */
@Composable
fun StreamingMarkdownRenderer(
    text: String,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    onCopyCode: ((String) -> Unit)? = null,
    onLinkClick: ((String) -> Unit)? = null
) {
    val incremental = remember { IncrementalMarkdown() }
    val split = remember(text) { incremental.split(text) }

    // 稳定前缀：只有换行推进时才重新解析，块对象复用让 Compose 跳过未变块。
    val blocks = remember(split.stable) { incremental.blocksFor(split.stable) }

    Column(modifier = modifier) {
        blocks.forEachIndexed { index, block ->
            androidx.compose.runtime.key(index, block) {
                RenderBlock(block, colors, maxLines, onLinkClick, null, null, onCopyCode)
            }
            if (index < blocks.size - 1 || split.tail.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
            }
        }
        // 尾部活跃行：只做行内样式，不建块结构。成本恒定，不随历史长度增长。
        if (split.tail.isNotEmpty()) {
            val tailText = remember(split.tail, colors) {
                val styled = buildInlineAnnotatedString(
                    text = split.tail,
                    colors = colors,
                    fontSize = 15.sp,
                    bold = false
                )
                // 尾部新字渐显：最近 14 个字符从淡到实，模拟打字机，
                // 保留行内样式（加粗 / 链接 / 代码）不被覆盖。
                net.xinkong.furagent.shared.ui.applyStreamingGradientToAnnotated(
                    styled, colors.textColor
                )
            }
            val tailLayout = remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
            Text(
                text = tailText,
                style = TextStyle(color = colors.textColor, fontSize = 15.sp, lineHeight = 21.sp),
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.inlineCodeBackground(tailText, { tailLayout.value }, colors.codeBg),
                onTextLayout = { tailLayout.value = it }
            )
        }
    }
}

/** 供调用方在流式结束后复用同一套颜色，避免两端样式漂移。 */
@Composable
fun rememberStreamMarkdownColors(
    textColor: androidx.compose.ui.graphics.Color,
    linkColor: androidx.compose.ui.graphics.Color,
    codeBg: androidx.compose.ui.graphics.Color,
    quoteColor: androidx.compose.ui.graphics.Color,
    dividerColor: androidx.compose.ui.graphics.Color
): MarkdownColors = remember(textColor, linkColor, codeBg, quoteColor, dividerColor) {
    MarkdownColors(
        textColor = textColor,
        linkColor = linkColor,
        codeBg = codeBg,
        quoteColor = quoteColor,
        dividerColor = dividerColor,
        tableBorderColor = dividerColor
    )
}
