package net.xinkong.furagent.shared.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * FurAgent 双端共享的 CompositionLocal（唯一真相源）。
 *
 * - [LocalFurDark]：当前是否深色主题。两端 theme root 必须 provide，
 *   所有需要判断明暗的 shared UI（GlassColors / LogUiAtoms /…
 *   一律读它，禁止再用 `colorScheme.background.luminance()` 猜测
 *   （背景被覆盖或 M3 scheme 不匹配时猜测会翻转，导致浅色变深/深色变浅）。
 * - [LocalReducedMotion]：是否减弱动效，统一驱动 Motion 的 0ms 退化。
 */
val LocalFurDark = staticCompositionLocalOf { false }

val LocalReducedMotion = staticCompositionLocalOf { false }
