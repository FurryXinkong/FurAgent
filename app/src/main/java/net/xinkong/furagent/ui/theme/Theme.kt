package net.xinkong.furagent.ui.theme
import net.xinkong.furagent.shared.ui.PhonePalette
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.LocalReducedMotion

import android.app.Activity
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import android.provider.Settings
import androidx.core.view.WindowCompat

// Light 色板
private val LightColors = lightColorScheme(
    primary = PhonePalette.LightPrimary,
    onPrimary = PhonePalette.LightOnPrimary,
    primaryContainer = PhonePalette.LightPrimaryContainer,
    onPrimaryContainer = PhonePalette.LightOnPrimaryContainer,
    background = PhonePalette.LightBackground,
    onBackground = PhonePalette.LightOnSurface,
    surface = PhonePalette.LightSurface,
    onSurface = PhonePalette.LightOnSurface,
    surfaceVariant = PhonePalette.LightSurfaceVariant,
    onSurfaceVariant = PhonePalette.LightOnSurfaceVariant,
    outline = PhonePalette.LightOutline,
    outlineVariant = PhonePalette.LightOutlineVariant,
    error = PhonePalette.LightError,
    onError = Color(0xFFFFFFFF),
    errorContainer = PhonePalette.LightError.copy(alpha = 0.12f),
    onErrorContainer = Color(0xFF7F1D1D),
    secondary = PhonePalette.LightOnSurfaceVariant,
    onSecondary = PhonePalette.LightOnPrimary,
    secondaryContainer = PhonePalette.LightSurfaceVariant,
    onSecondaryContainer = PhonePalette.LightOnSurface,
    tertiary = PhonePalette.LightPrimary,
    onTertiary = PhonePalette.LightOnPrimary,
    tertiaryContainer = PhonePalette.LightPrimaryContainer,
    onTertiaryContainer = PhonePalette.LightOnPrimaryContainer,
    // ===== 关键：显式指定，避免被 Material3 默认浅色值覆盖 =====
    surfaceContainerLowest = PhonePalette.LightSurfaceContainerLowest,
    surfaceContainerLow = PhonePalette.LightSurfaceContainerLow,
    surfaceContainer = PhonePalette.LightSurfaceContainer,
    surfaceContainerHigh = PhonePalette.LightSurfaceContainerHigh,
    surfaceContainerHighest = PhonePalette.LightSurfaceContainerHighest,
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFDDDDDF),
    scrim = Color(0xFF000000)
)

// Dark 色板
private val DarkColors = darkColorScheme(
    primary = PhonePalette.DarkPrimary,
    onPrimary = PhonePalette.DarkOnPrimary,
    primaryContainer = PhonePalette.DarkPrimaryContainer,
    onPrimaryContainer = PhonePalette.DarkOnPrimaryContainer,
    background = PhonePalette.DarkBackground,
    onBackground = PhonePalette.DarkOnSurface,
    surface = PhonePalette.DarkSurface,
    onSurface = PhonePalette.DarkOnSurface,
    surfaceVariant = PhonePalette.DarkSurfaceVariant,
    onSurfaceVariant = PhonePalette.DarkOnSurfaceVariant,
    outline = PhonePalette.DarkOutline,
    outlineVariant = PhonePalette.DarkOutlineVariant,
    error = PhonePalette.DarkError,
    onError = Color(0xFF000000),
    errorContainer = PhonePalette.DarkError.copy(alpha = 0.28f),
    onErrorContainer = Color(0xFFFFB4AB),
    secondary = PhonePalette.DarkOnSurfaceVariant,
    onSecondary = PhonePalette.DarkSurface,
    secondaryContainer = PhonePalette.DarkSurfaceVariant,
    onSecondaryContainer = PhonePalette.DarkOnSurface,
    tertiary = PhonePalette.DarkPrimary,
    onTertiary = PhonePalette.DarkOnPrimary,
    tertiaryContainer = PhonePalette.DarkPrimaryContainer,
    onTertiaryContainer = PhonePalette.DarkOnPrimaryContainer,
    // ===== 关键：显式指定，避免被 Material3 默认浅色值覆盖 =====
    surfaceContainerLowest = PhonePalette.DarkSurfaceContainerLowest,
    surfaceContainerLow = PhonePalette.DarkSurfaceContainerLow,
    surfaceContainer = PhonePalette.DarkSurfaceContainer,
    surfaceContainerHigh = PhonePalette.DarkSurfaceContainerHigh,
    surfaceContainerHighest = PhonePalette.DarkSurfaceContainerHighest,
    surfaceBright = Color(0xFF38383C),
    surfaceDim = Color(0xFF0A0A0C),
    scrim = Color(0xFF000000)
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(Radius.XS),
    small = RoundedCornerShape(Radius.SM),
    medium = RoundedCornerShape(Radius.MD),
    large = RoundedCornerShape(Radius.LG),
    extraLarge = RoundedCornerShape(Radius.XL)
)

// 颜色插值
private fun lerpColor(a: Color, b: Color, t: Float): Color {
    val tt = t.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * tt,
        green = a.green + (b.green - a.green) * tt,
        blue = a.blue + (b.blue - a.blue) * tt,
        alpha = a.alpha + (b.alpha - a.alpha) * tt
    )
}

private fun lerpColorScheme(light: ColorScheme, dark: ColorScheme, t: Float): ColorScheme {
    return lightColorScheme(
        primary = lerpColor(light.primary, dark.primary, t),
        onPrimary = lerpColor(light.onPrimary, dark.onPrimary, t),
        primaryContainer = lerpColor(light.primaryContainer, dark.primaryContainer, t),
        onPrimaryContainer = lerpColor(light.onPrimaryContainer, dark.onPrimaryContainer, t),
        inversePrimary = lerpColor(light.inversePrimary, dark.inversePrimary, t),
        background = lerpColor(light.background, dark.background, t),
        onBackground = lerpColor(light.onBackground, dark.onBackground, t),
        surface = lerpColor(light.surface, dark.surface, t),
        onSurface = lerpColor(light.onSurface, dark.onSurface, t),
        surfaceVariant = lerpColor(light.surfaceVariant, dark.surfaceVariant, t),
        onSurfaceVariant = lerpColor(light.onSurfaceVariant, dark.onSurfaceVariant, t),
        surfaceTint = lerpColor(light.surfaceTint, dark.surfaceTint, t),
        inverseSurface = lerpColor(light.inverseSurface, dark.inverseSurface, t),
        inverseOnSurface = lerpColor(light.inverseOnSurface, dark.inverseOnSurface, t),
        outline = lerpColor(light.outline, dark.outline, t),
        outlineVariant = lerpColor(light.outlineVariant, dark.outlineVariant, t),
        error = lerpColor(light.error, dark.error, t),
        onError = lerpColor(light.onError, dark.onError, t),
        errorContainer = lerpColor(light.errorContainer, dark.errorContainer, t),
        onErrorContainer = lerpColor(light.onErrorContainer, dark.onErrorContainer, t),
        secondary = lerpColor(light.secondary, dark.secondary, t),
        onSecondary = lerpColor(light.onSecondary, dark.onSecondary, t),
        secondaryContainer = lerpColor(light.secondaryContainer, dark.secondaryContainer, t),
        onSecondaryContainer = lerpColor(light.onSecondaryContainer, dark.onSecondaryContainer, t),
        tertiary = lerpColor(light.tertiary, dark.tertiary, t),
        onTertiary = lerpColor(light.onTertiary, dark.onTertiary, t),
        tertiaryContainer = lerpColor(light.tertiaryContainer, dark.tertiaryContainer, t),
        onTertiaryContainer = lerpColor(light.onTertiaryContainer, dark.onTertiaryContainer, t),
        // 关键：这五个字段也要 lerp
        surfaceContainerLowest = lerpColor(light.surfaceContainerLowest, dark.surfaceContainerLowest, t),
        surfaceContainerLow = lerpColor(light.surfaceContainerLow, dark.surfaceContainerLow, t),
        surfaceContainer = lerpColor(light.surfaceContainer, dark.surfaceContainer, t),
        surfaceContainerHigh = lerpColor(light.surfaceContainerHigh, dark.surfaceContainerHigh, t),
        surfaceContainerHighest = lerpColor(light.surfaceContainerHighest, dark.surfaceContainerHighest, t),
        surfaceBright = lerpColor(light.surfaceBright, dark.surfaceBright, t),
        surfaceDim = lerpColor(light.surfaceDim, dark.surfaceDim, t),
        scrim = lerpColor(light.scrim, dark.scrim, t)
    )
}

/** 当前是否深色：让滑块/渐变等跟随实际主题（含手动指定），而不是猜系统主题。 */
val LocalFurDark = staticCompositionLocalOf { false }

// 主题
@Composable
fun FurAgentTheme(
    themeMode: String = "system",
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }

    val darkFactor by animateFloatAsState(
        targetValue = if (darkTheme) 1f else 0f,
        animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
        label = "darkFactor"
    )

    // 480ms 主题动画期间 darkFactor 每帧都变，旧实现每帧重建整套 ColorScheme
    //（30+ Color 对象）并触发下游全量重组。量化到 20 档后色阶仍平滑，
    // 但整段动画最多重建 21 次而不是每帧一次。
    val darkStep = (darkFactor * 20f).toInt().coerceIn(0, 20)
    val colorScheme = remember(darkStep) {
        lerpColorScheme(LightColors, DarkColors, darkStep / 20f)
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = darkFactor < 0.5f
            controller.isAppearanceLightNavigationBars = darkFactor < 0.5f
        }
    }

    // 减弱动效：读系统「动画时长缩放」，0 表示用户开启了「移除动画」。
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        } catch (e: Exception) {
            false
        }
    }

    // 同时 provide：本文件本地 LocalFurDark（FluidGradient 等既有引用）与 shared 的那份
    //（GlassColors/LogUiAtoms 等 shared UI 读取），两者都跟随 darkTheme，避免主题判定分裂。
    CompositionLocalProvider(
        LocalFurDark provides darkTheme,
        net.xinkong.furagent.shared.ui.LocalFurDark provides darkTheme,
        LocalReducedMotion provides reduceMotion
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = AppShapes,
            typography = rememberMiSansTypography(),
            content = content
        )
    }
}