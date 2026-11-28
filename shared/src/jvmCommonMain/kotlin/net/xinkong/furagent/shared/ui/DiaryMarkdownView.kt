package net.xinkong.furagent.shared.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import net.xinkong.furagent.shared.util.ComposeMarkdownRenderer
import net.xinkong.furagent.shared.util.MarkdownColors

/**
 * 双端统一的日记 Markdown 视图。
 *
 * 颜色与渲染参数只在这里维护一份；链接打开方式由平台注入
 * （桌面 openExternalUrl / 手机 openUrlSafely(context)）。
 */
@Composable
fun DiaryMarkdownView(
    text: String,
    modifier: Modifier = Modifier,
    onLinkClick: (String) -> Unit
) {
    val color = MaterialTheme.colorScheme.onSurface
    val link = MaterialTheme.colorScheme.primary
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    val divider = MaterialTheme.colorScheme.outlineVariant
    val colors = remember(color, link, codeBg, divider) {
        MarkdownColors(
            textColor = color,
            linkColor = link,
            codeBg = codeBg,
            quoteColor = color.copy(alpha = 0.6f),
            dividerColor = divider,
            tableBorderColor = divider
        )
    }
    ComposeMarkdownRenderer(
        text = text,
        colors = colors,
        modifier = modifier,
        onLinkClick = onLinkClick
    )
}
