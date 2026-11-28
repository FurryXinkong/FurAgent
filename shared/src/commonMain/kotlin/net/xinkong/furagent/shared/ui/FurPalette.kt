package net.xinkong.furagent.shared.ui

import androidx.compose.ui.graphics.Color

/**
 * FurAgent 统一色板（双端唯一真相源）。
 *
 * 原先手机 ui/theme/Color.kt 与桌面 ui/Theme.kt 各定义一套色板，
 * 主题色相同但基础色微调不同，改一处容易漏另一处。现把两端色值集中到本文件，
 * 两端 theme 只负责「用哪套色值构造 ColorScheme」，不再各自持有色值常量。
 *
 * 注意：两端保留各自的色值微调（Phone / Desktop），因为那是平台视觉差异，
 * 不是重复造轮子；重复的是「分散定义」，本文件消除的是这个。
 */

// ===== 手机色板 =====
object PhonePalette {
    // 主题色收敛为黑白：选中/主操作不再使用紫蓝，靠字重与中性底色区分层级。
    val LightPrimary = Color(0xFF1C1C1E)
    val LightOnPrimary = Color(0xFFFFFFFF)
    val LightPrimaryContainer = Color(0xFFEDEDEF)
    val LightOnPrimaryContainer = Color(0xFF1C1C1E)
    val LightBackground = Color(0xFFF5F5F7)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceGlass = Color(0xE6FFFFFF)
    val LightSurfaceVariant = Color(0xFFF0F0F2)
    val LightOnSurface = Color(0xFF1C1C1E)
    val LightOnSurfaceVariant = Color(0xFF6E6E73)
    val LightOutline = Color(0xFFE5E5EA)
    val LightOutlineVariant = Color(0xFFEFEFF4)
    val LightError = Color(0xFFFF3B30)
    val LightSuccess = Color(0xFF34C759)

    // 暗色主色同样收敛为黑白：选中/主操作靠字重与中性底色，不再用蓝紫表达层级。
    val DarkPrimary = Color(0xFFF5F5F7)
    val DarkOnPrimary = Color(0xFF0A0A0C)
    val DarkPrimaryContainer = Color(0xFF303034)
    val DarkOnPrimaryContainer = Color(0xFFF5F5F7)
    val DarkBackground = Color(0xFF0A0A0C)
    val DarkSurface = Color(0xFF191A1D)
    val DarkSurfaceGlass = Color(0xCC191A1D)
    val DarkSurfaceVariant = Color(0xFF28292C)
    val DarkOnSurface = Color(0xFFF5F5F7)
    val DarkOnSurfaceVariant = Color(0xFF8E8E93)
    val DarkOutline = Color(0xFF33343A)
    val DarkOutlineVariant = Color(0xFF2A2A2C)
    // 状态色深色收敛：浅色那套高饱和亮绿/亮红在暗底上刺眼，降一档明度保辨识度。
    val DarkError = Color(0xFFE5484D)
    val DarkSuccess = Color(0xFF3FB950)

    val LightSurfaceContainerLowest = Color(0xFFFFFFFF)
    val LightSurfaceContainerLow = Color(0xFFFAFAFC)
    val LightSurfaceContainer = Color(0xFFF3F3F5)
    val LightSurfaceContainerHigh = Color(0xFFEDEDEF)
    val LightSurfaceContainerHighest = Color(0xFFE7E7EA)
    val DarkSurfaceContainerLowest = Color(0xFF0A0A0C)
    val DarkSurfaceContainerLow = Color(0xFF151517)
    val DarkSurfaceContainer = Color(0xFF1C1C1E)
    val DarkSurfaceContainerHigh = Color(0xFF26262A)
    val DarkSurfaceContainerHighest = Color(0xFF303034)
}

// ===== 桌面色板（FurColors 的浅/深两套值）=====
data class DesktopPalette(
    val bg: Color, val bgGradientTop: Color, val bgGradientBottom: Color,
    val sidebarBg: Color, val sidebarItemHover: Color, val sidebarItemActive: Color,
    val card: Color, val cardHover: Color, val cardStrong: Color,
    val border: Color, val borderSubtle: Color,
    val textPrimary: Color, val textSecondary: Color, val textMuted: Color,
    val accent: Color, val accentHover: Color, val accentSoft: Color, val onAccent: Color,
    val tool: Color, val result: Color, val error: Color, val warning: Color,
    val shadow: Color, val isDark: Boolean
)

val DesktopLightPalette = DesktopPalette(
    bg = Color(0xFFFAFAFA), bgGradientTop = Color(0xFFFFFFFF), bgGradientBottom = Color(0xFFF2F3F5),
    sidebarBg = Color(0xE8F5F6F7), sidebarItemHover = Color(0xFFEAEBEE), sidebarItemActive = Color(0xFFE9EAED),
    card = Color(0xFFFFFFFF), cardHover = Color(0xFFF7F8FA), cardStrong = Color(0xFFEDEFF2),
    border = Color(0xFFE4E6EA), borderSubtle = Color(0xFFEDEFF2),
    textPrimary = Color(0xFF1A1D21), textSecondary = Color(0xFF6B7280), textMuted = Color(0xFF9CA3AF),
    accent = Color(0xFF1A1D21), accentHover = Color(0xFF3A3F45), accentSoft = Color(0xFFE9EAED), onAccent = Color.White,
    // 状态色与 SemanticLevel 的 ink 对齐：同一级别双端同值、文字对比度达标。
    tool = Color(0xFFA86400), result = Color(0xFF1E7E3C), error = Color(0xFFC4291F), warning = Color(0xFFA86400),
    shadow = Color(0x14000000), isDark = false
)

val DesktopDarkPalette = DesktopPalette(
    // 暗色去「AI 感」：背景梯度收窄、卡片更实、选中项去紫、阴影减半。
    bg = Color(0xFF0A0A0C), bgGradientTop = Color(0xFF15171A), bgGradientBottom = Color(0xFF101214),
    sidebarBg = Color(0xE018191C), sidebarItemHover = Color(0xFF25272A), sidebarItemActive = Color(0xFF2B2E33),
    card = Color(0xFF1E2023), cardHover = Color(0xFF26282C), cardStrong = Color(0xFF2D3034),
    border = Color(0xFF34373B), borderSubtle = Color(0xFF2D3034),
    textPrimary = Color(0xFFECEDEF), textSecondary = Color(0xFF9BA1A8), textMuted = Color(0xFF6B7076),
    accent = Color(0xFFECEDEF), accentHover = Color(0xFFFFFFFF), accentSoft = Color(0xFF303034), onAccent = Color(0xFF0A0A0C),
    // 状态色深色收敛：降明度保辨识，避免暗底上高饱和「荧光」观感。
    // 同上，深色 ink 变体。
    tool = Color(0xFFF0C471), result = Color(0xFF79D68D), error = Color(0xFFFF8B8F), warning = Color(0xFFF0C471),
    shadow = Color(0x4D000000), isDark = true
)


// ===== 语义令牌：状态色 fill / ink 分离 =====

/**
 * 语义颜色集中处。
 *
 * 级别相关的 fill / ink 见 [SemanticLevel]；此处只放中性色与主色 ink。
 * 引入目的：两端不再用 luminance() 反复猜主题明暗，也不再把 fill 直接当小字颜色。
 */
object Semantic {
    /** 主色 ink（文字 / 图标）：浅 #1C1C1E，深 #F5F5F7，主题色收敛为黑白。 */
    val LightPrimaryInk = Color(0xFF1C1C1E)
    val DarkPrimaryInk = Color(0xFFF5F5F7)

    /** 次要文字：浅 #6E6E73，深 #A6ABB3。 */
    val LightMuted = Color(0xFF6E6E73)
    val DarkMuted = Color(0xFFA6ABB3)

    /** 弱文字：深 #7C828B（隐藏明细文字链用）。 */
    val DarkMutedLow = Color(0xFF7C828B)

    /** 深色弱描边 #2A2C31。 */
    val DarkOutlineSubtle = Color(0xFF2A2C31)

    /** 页面背景渐变端点（统一两端 GlassBackground）。 */
    val LightBgTop = Color(0xFFFBFCFE)
    val LightBgBottom = Color(0xFFF2F4F8)
    val DarkBgTop = Color(0xFF121317)
    val DarkBgBottom = Color(0xFF0A0A0C)

    /** 统一卡片底，消除手机 #191A1D 与桌面 #1E2023 的分歧。 */
    val DarkCard = Color(0xFF1C1D21)
}

/**
 * 日志级别：4 档 + CRASH（ERROR 的实心强调态，不占筛选档位）。
 *
 * labelKey 指向 i18n，badge 文案一律由调用方经 Localization.t() 取得。
 */
enum class FurLevel(val labelKey: String) {
    DEBUG("ui.debug"),
    INFO("ui.info"),
    WARN("ui.warning"),
    ERROR("ui.error"),
    CRASH("ui.crash");

    /** CRASH 在筛选时归 ERROR 档。 */
    fun filterKey(): String = if (this == CRASH) "ERROR" else name

    companion object {
        /** 把级别字符串归类为语义级别；未知值按 INFO 处理。 */
        fun of(raw: String?): FurLevel = when (raw?.trim()?.uppercase()) {
            "DEBUG" -> DEBUG
            "INFO" -> INFO
            "WARN", "WARNING" -> WARN
            "ERROR", "ERR", "CRASH" -> ERROR
            else -> INFO
        }

        /** 旧日志没有显式 level 时按业务 type 兜底归类。 */
        fun ofLegacyType(type: String?): FurLevel = when (type?.trim()?.uppercase()) {
            "ERR", "ERROR", "CRASH" -> ERROR
            "WARN", "WARNING" -> WARN
            "DEBUG" -> DEBUG
            else -> INFO
        }

        /**
         * 从日志条目的级别与 type/tag 取展示级别。
         *
         * 显式 level 优先；缺失时按 type/tag 兜底。CRASH 作为 ERROR 的实心强调态返回，
         * 筛选时调用方把它映射回 ERROR 档即可。
         */
        fun fromEntry(level: String?, typeOrTag: String?): FurLevel {
            val tag = typeOrTag?.trim()?.uppercase()
            val lv = level?.trim()?.uppercase()
            if (tag == "CRASH" || lv == "CRASH") return CRASH
            return when (lv) {
                "DEBUG", "INFO", "WARN", "ERROR" -> FurLevel.of(lv)
                else -> ofLegacyType(tag)
            }
        }
    }
}

/** 单一级别的配色：fill 用于色块 / 圆点，ink 用于文字，fillAlpha 用于 badge 底色。 */
data class LevelSemantic(
    val fill: Color,
    val ink: Color,
    val fillAlpha: Float
)

/**
 * 级别语义色（双端唯一真相源）。
 *
 * 旧代码按 type 做 12 色映射、或按级别给整行刷底色，导致「同一级别不同颜色」。
 * 现在所有 badge / 圆点 / 文字只读本对象；CRASH 用实心 fill + 白字强调。
 */
object SemanticLevel {
    // 浅色：ink 均满足小字 >= 4.5:1
    private val LightDebug = LevelSemantic(Color(0xFF6E6E73), Color(0xFF6E6E73), 0.10f)
    private val LightInfo = LevelSemantic(Color(0xFF1E7E3C), Color(0xFF1E7E3C), 0.10f)
    private val LightWarn = LevelSemantic(Color(0xFFA86400), Color(0xFFA86400), 0.12f)
    private val LightError = LevelSemantic(Color(0xFFC4291F), Color(0xFFC4291F), 0.12f)
    private val LightCrash = LevelSemantic(Color(0xFFC4291F), Color.White, 1f)

    // 深色：fill / ink 用高对比的浅色版本，alpha 统一 0.14
    private val DarkDebug = LevelSemantic(Color(0xFF9BA1A8), Color(0xFF9BA1A8), 0.14f)
    private val DarkInfo = LevelSemantic(Color(0xFF79D68D), Color(0xFF79D68D), 0.14f)
    private val DarkWarn = LevelSemantic(Color(0xFFF0C471), Color(0xFFF0C471), 0.14f)
    private val DarkError = LevelSemantic(Color(0xFFFF8B8F), Color(0xFFFF8B8F), 0.14f)
    private val DarkCrash = LevelSemantic(Color(0xFFE5484D), Color.White, 1f)

    /** 取某级别在指定主题下的配色。 */
    fun of(level: FurLevel, isDark: Boolean): LevelSemantic = when (level) {
        FurLevel.DEBUG -> if (isDark) DarkDebug else LightDebug
        FurLevel.INFO -> if (isDark) DarkInfo else LightInfo
        FurLevel.WARN -> if (isDark) DarkWarn else LightWarn
        FurLevel.ERROR -> if (isDark) DarkError else LightError
        FurLevel.CRASH -> if (isDark) DarkCrash else LightCrash
    }

    /** 供两端 Glass.kt 的状态色函数委托：实心 fill。 */
    fun fill(level: FurLevel, isDark: Boolean): Color = of(level, isDark).fill

    /** 供两端 Glass.kt 的状态色函数委托：文字安全 ink。 */
    fun ink(level: FurLevel, isDark: Boolean): Color = of(level, isDark).ink
}
