package net.xinkong.furagent.shared.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * 辅助徽章文字——防「中文竖排」的通用组件。
 *
 * 问题背景：Compose 的 Text 在窄宽度下会把中文逐字换行（「1 个配置项」变成
 * 「1 个 / 配 / 置 / 项」竖排），尤其在 Row 里标题 + 多个徽章并列、外层被
 * 图标/开关/按钮挤占时极易发生。
 *
 * 本组件强制三件事，任何宽度下都不会竖排：
 * 1. `softWrap = false` —— 不换行
 * 2. `maxLines = 1` —— 只一行
 * 3. `overflow = Ellipsis` —— 超宽显示省略号
 *
 * 用法：标题旁的「N 个参数」「N 项配置」「运行中」等辅助文字一律用它，
 * 不要用裸 Text。标题本身用普通 Text + `Modifier.weight(1f, fill=false)`。
 */
@Composable
fun FurBadgeText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = 11.sp,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    style: TextStyle = LocalTextStyle.current
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        textAlign = textAlign,
        style = style,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis
    )
}
