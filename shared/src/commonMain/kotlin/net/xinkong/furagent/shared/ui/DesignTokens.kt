package net.xinkong.furagent.shared.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp

/**
 * FurAgent 设计 token（双端唯一真相源）。
 *
 * 原先桌面与手机各定义一套 token，现统一到本文件；
 * 两端调用点直接引用本文件的 Radius/Shadow/Spacing/Type，不再有本地别名。
 */

object Radius {
    /** 微型圆角：内联标签、Badge、进度条、内嵌装饰 */
    val MICRO: Dp = 4.dp

    /** 极小圆角：内嵌 Chip、紧凑元素 */
    val TINY: Dp = 6.dp

    /** 图标按钮、Badge、小 Chip */
    val XS: Dp = 8.dp

    /** 小卡片、列表项圆角 */
    val SM_PLUS: Dp = 10.dp

    /** 所有按钮、输入框、SidebarItem、NavItem、Chip */
    val SM: Dp = 12.dp

    /** 中等卡片、内嵌元素 */
    val MD_MINUS: Dp = 14.dp

    /** 所有卡片（GlassCard）、所有对话框、Toast */
    val MD: Dp = 16.dp

    /** 输入卡片、悬浮窗 */
    val LG: Dp = 20.dp

    /** 底部抽屉、Drawer */
    val XL: Dp = 24.dp

    /**
     * 对话框与弹窗统一圆角。
     * 历史上这里曾是 28dp，导致同类产品出现 14/16/28 三种圆角；
     * 「简而美」规范下与 [MD] 对齐，全项目对话框只保留一种圆角。
     * 底部抽屉仍用 [XL]。
     */
    val DIALOG: Dp = 16.dp

    /** 药丸形状：头像、圆形装饰 */
    val PILL: Dp = 50.dp

    /** 极细分隔线、细线装饰 */
    val HAIRLINE: Dp = 2.dp
}

object Shadow {
    val NONE: Dp = 0.dp

    /** 普通卡片常态 */
    val SM: Dp = 2.dp

    /** 卡片 hover、悬浮工具栏 */
    val MD: Dp = 4.dp

    /** Toast、下载浮层、悬浮窗 */
    val LG: Dp = 8.dp

    /** 模态对话框、输入卡片 */
    val XL: Dp = 20.dp
}

object Spacing {
    // 页面级
    /** 页面左右 padding */
    val PAGE_H: Dp = 32.dp

    /** 页面上下 padding */
    val PAGE_V: Dp = 16.dp

    /** 卡片之间 */
    val CARD_GAP: Dp = 12.dp

    // 卡片内
    /** 卡片 padding */
    val CARD_PADDING: Dp = 16.dp

    /** 卡片内行间距 */
    val ROW_GAP: Dp = 12.dp

    // 列表项
    /** 列表项水平 padding */
    val LIST_H: Dp = 16.dp

    /** 列表项垂直 padding */
    val LIST_V: Dp = 12.dp

    // 通用小间距
    val XS: Dp = 4.dp
    val SM: Dp = 8.dp
    val MD: Dp = 12.dp
    val LG: Dp = 16.dp
    val XL: Dp = 24.dp
}

object Type {
    /** 空状态大字 */
    val Display: TextUnit = 42.sp

    /** App 标题、PageTitleBar 主标题 */
    val TitleXL: TextUnit = 20.sp

    /** 卡片组标题 */
    val TitleL: TextUnit = 16.sp

    /** 卡片标题、Section 标题 */
    val TitleM: TextUnit = 14.sp

    /** 正文 */
    val Body: TextUnit = 14.sp

    /** 次级标题、空状态标题 */
    val TitleS: TextUnit = 15.sp

    /** 强调标题、大号提示 */
    val TitleXXL: TextUnit = 18.sp

    /** 极小标签（仅在必须压缩时使用） */
    val Micro: TextUnit = 10.sp

    /** 次要文本 */
    val BodyS: TextUnit = 12.sp

    /** 按钮、桌面正文：13sp（字重由调用方显式指定为 600） */
    val Button: TextUnit = 13.sp

    /** 日志行 lineHeight（两端共用）：18sp */
    val LineHeightLog: TextUnit = 18.sp

    /** 时间戳、ID、token 数 */
    val Caption: TextUnit = 11.sp

    /** 路径、ID（配 Monospace 字体） */
    val Mono: TextUnit = 12.sp

    /** 更小的路径显示（配 Monospace 字体） */
    val MonoSmall: TextUnit = 11.sp
}
