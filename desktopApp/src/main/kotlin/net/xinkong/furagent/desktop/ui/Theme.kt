package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.ui.DesktopDarkPalette
import net.xinkong.furagent.shared.ui.DesktopLightPalette
import net.xinkong.furagent.shared.ui.DesktopPalette

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import net.xinkong.furagent.shared.ui.LocalFurDark
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.rememberMiSansFontFamily

val LocalFurColors = staticCompositionLocalOf { DesktopDarkPalette }

@Composable
fun furColors(): DesktopPalette = LocalFurColors.current

private fun materialLight(c: DesktopPalette) = lightColorScheme(
    primary = c.accent,
    onPrimary = c.onAccent,
    primaryContainer = c.accentSoft,
    onPrimaryContainer = c.accent,
    background = c.bg,
    onBackground = c.textPrimary,
    surface = c.card,
    onSurface = c.textPrimary,
    surfaceVariant = c.cardHover,
    onSurfaceVariant = c.textSecondary,
    outline = c.border,
    outlineVariant = c.borderSubtle,
    error = c.error,
    onError = Color.White,
    errorContainer = c.error.copy(alpha = 0.12f),
    onErrorContainer = Color(0xFF7F1D1D),
    // 容器色阶从 palette 派生（对齐 materialDark 的做法），避免固定浅灰与 furColors() 派生不同源。
    surfaceContainerLowest = c.card,
    surfaceContainerLow = c.card,
    surfaceContainer = c.cardHover,
    surfaceContainerHigh = c.cardHover,
    surfaceContainerHighest = c.cardStrong,
    surfaceBright = c.card,
    surfaceDim = c.bg,
    scrim = Color.Black
)

private fun materialDark(c: DesktopPalette) = darkColorScheme(
    primary = c.accent,
    onPrimary = c.onAccent,
    primaryContainer = c.accentSoft,
    onPrimaryContainer = c.accent,
    background = c.bg,
    onBackground = c.textPrimary,
    surface = c.card,
    onSurface = c.textPrimary,
    surfaceVariant = c.cardHover,
    onSurfaceVariant = c.textSecondary,
    outline = c.border,
    outlineVariant = c.borderSubtle,
    error = c.error,
    onError = Color(0xFF1A1A1C),
    errorContainer = c.error.copy(alpha = 0.20f),
    onErrorContainer = Color(0xFFFFB4AB),
    // 容器色阶从 palette 派生，和卡片/背景同色系；固定硬编码会和卡片色错位显脏。
    surfaceContainerLowest = c.bg,
    surfaceContainerLow = c.card,
    surfaceContainer = c.card,
    surfaceContainerHigh = c.cardHover,
    surfaceContainerHighest = c.cardStrong,
    surfaceBright = c.cardStrong,
    surfaceDim = c.bg,
    scrim = Color.Black
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(Radius.TINY),
    small = RoundedCornerShape(Radius.SM),
    medium = RoundedCornerShape(Radius.MD),
    large = RoundedCornerShape(Radius.LG),
    extraLarge = RoundedCornerShape(Radius.XL)
)

// 全局字体 MiSans —— 构造逻辑在 shared（rememberMiSansFontFamily），
// 字体资源只存 shared/composeResources/font 一份，双端共用。
@Composable
private fun rememberMiSansTypography(): Typography {
    val family = rememberMiSansFontFamily()
    return remember(family) {
        val base = Typography()
        Typography(
            displayLarge = base.displayLarge.copy(fontFamily = family),
            displayMedium = base.displayMedium.copy(fontFamily = family),
            displaySmall = base.displaySmall.copy(fontFamily = family),
            headlineLarge = base.headlineLarge.copy(fontFamily = family),
            headlineMedium = base.headlineMedium.copy(fontFamily = family),
            headlineSmall = base.headlineSmall.copy(fontFamily = family),
            titleLarge = base.titleLarge.copy(fontFamily = family),
            titleMedium = base.titleMedium.copy(fontFamily = family),
            titleSmall = base.titleSmall.copy(fontFamily = family),
            bodyLarge = base.bodyLarge.copy(fontFamily = family),
            bodyMedium = base.bodyMedium.copy(fontFamily = family),
            bodySmall = base.bodySmall.copy(fontFamily = family),
            labelLarge = base.labelLarge.copy(fontFamily = family),
            labelMedium = base.labelMedium.copy(fontFamily = family),
            labelSmall = base.labelSmall.copy(fontFamily = family),
        )
    }
}

@Composable
fun FurAgentTheme(
    themeMode: String = "system",
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val darkTheme = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }
    val colors = if (darkTheme) DesktopDarkPalette else DesktopLightPalette
    val m3 = if (darkTheme) materialDark(colors) else materialLight(colors)
    // 减弱动效：桌面无系统 API，读 JVM property（-Dfuragent.reduceMotion=true）供测试/无障碍工具切换。
    val reduceMotion = remember { System.getProperty("furagent.reduceMotion") == "true" }
    CompositionLocalProvider(
        LocalFurColors provides colors,
        LocalFurDark provides darkTheme,
        LocalReducedMotion provides reduceMotion
    ) {
        MaterialTheme(
            colorScheme = m3,
            shapes = AppShapes,
            typography = rememberMiSansTypography(),
            content = content
        )
    }
}