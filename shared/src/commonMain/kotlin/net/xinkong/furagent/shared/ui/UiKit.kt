package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * FurAgent「简而美」UI 套件令牌 —— 与桌面侧边栏会话右键菜单同一套设计语言。
 *
 * 设计原则（与 [CompactMenuTokens] 同源，双端唯一真相源）：
 * 1. 两级圆角：容器 16dp / 内部项 8dp；按钮与输入框 12dp。
 * 2. 描边恒定 1dp，不再出现 0.5dp / 1.5dp / 2dp。
 * 3. 阴影只给真正浮起的层：静态卡片 2dp、浮层 8dp。
 * 4. 静止透明、hover 才显底色；强调色只给选中与主操作。
 * 5. 紧凑字阶：正文 12sp、辅助 11sp、按钮 13sp、标题 16sp。
 */
object FurUi {
    /** 卡片、对话框、浮层、Toast 的容器圆角 */
    val ContainerRadius = Radius.MD

    /** 按钮、输入框、Tab、Chip */
    val ControlRadius = Radius.SM

    /** 列表项、卡片内部 hover 底、菜单项 */
    val ItemRadius = Radius.XS

    /** 全项目统一描边宽度 */
    val BorderWidth: Dp = 1.dp

    /** 分隔线厚度：1dp 在明暗主题下都清晰可见 */
    val DividerThickness: Dp = 1.dp

    /** 静态卡片阴影 */
    val CardElevation = Shadow.SM

    /** 浮层阴影（Toast / 下拉 / 悬浮窗 / 对话框） */
    val FloatingElevation = Shadow.LG

    /** 紧凑列表项与菜单项高度 */
    val RowHeight = 34.dp

    /** 菜单/按钮图标标准尺寸 */
    val IconSize = 16.dp

    /** 正文：与 CompactMenuTokens.ItemTextSize 一致 */
    val BodyText = 12.sp

    /** 辅助信息、时间戳 */
    val CaptionText = 11.sp

    /** 按钮文字 */
    val ButtonText = 13.sp
}

/** 统一容器圆角形状，避免各调用点反复写 RoundedCornerShape(16.dp)。 */
fun furContainerShape(): RoundedCornerShape = RoundedCornerShape(FurUi.ContainerRadius)

/** 统一控件圆角形状。 */
fun furControlShape(): RoundedCornerShape = RoundedCornerShape(FurUi.ControlRadius)

/**
 * 分组标题：12sp / SemiBold / 中性色 / 0.3sp 字距。
 *
 * 用中性色而非强调色——强调色留给「选中」和「主操作」，避免整页到处高亮。
 * 桌面 SectionLabel 与手机 PocoGroupTitle 均委托到此处。
 */
@Composable
fun FurSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp),
        fontSize = FurUi.BodyText,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.3.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1
    )
}

/**
 * 全项目统一分隔线：1dp、玻璃色派生。
 *
 * 桌面 GlassDivider 与手机 PocoDivider 均委托到此处。
 */
@Composable
fun FurDivider(modifier: Modifier = Modifier, startIndent: Dp = 0.dp) {
    Box(
        modifier
            .fillMaxWidth()
            .padding(start = startIndent)
            .height(FurUi.DividerThickness)
            .background(glassDivider())
    )
}
