package net.xinkong.furagent.shared.ui

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween

/**
 * FurAgent 双端唯一动画真相源（诉求 #1/#6）。
 *
 * 三档对齐桌面既有 `theme/Animations.kt` 的 QUICK/NORMAL/SLOW，
 * 并新增 Android 缺失的等价物；两端页面切换、tab、展开/折叠统一读这里。
 *
 * 减弱动效由 [LocalReducedMotion] 在 theme root 提供：
 * 调用方用 [reducedMs] / [reduced] 把时长归零，实现「开关下瞬时完成」。
 */
object Motion {
    const val QUICK_MS = 140
    const val NORMAL_MS = 220
    const val SLOW_MS = 280
    /** 展开 / 折叠专用档（诉求 #6 验收：统一 0.24s）。 */
    const val EXPAND_MS = 240

    val Easing: Easing = FastOutSlowInEasing

    /** 页面进入：桌面 slide w/8、Android 全宽由调用方决定位移，这里只给时长 spec。 */
    fun <T> pageEnter(): FiniteAnimationSpec<T> = tween(SLOW_MS, easing = Easing)

    /** 页面退出：比进入略快，避免拖沓。 */
    fun <T> pageExit(): FiniteAnimationSpec<T> = tween(QUICK_MS, easing = Easing)

    /** tab 交叉淡入 220ms。 */
    fun <T> tabFade(): FiniteAnimationSpec<T> = tween(NORMAL_MS, easing = Easing)

    /** 展开 / 折叠 240ms。 */
    fun <T> expand(): FiniteAnimationSpec<T> = tween(EXPAND_MS, easing = Easing)

    /** 内容级 reveal（诉求 #1：DiaryPage 逐段淡入）。 */
    fun <T> contentReveal(): FiniteAnimationSpec<T> = tween(NORMAL_MS, easing = Easing)

    /** 减弱动效开关下返回 0ms，否则返回原时长。调用点在 transitionSpec 里读 LocalReducedMotion.current。 */
    fun duration(ms: Int, reducedMotion: Boolean): Int = if (reducedMotion) 0 else ms

    /** 交互反馈色过渡统一时长。 */
    fun <T> quick(): FiniteAnimationSpec<T> = tween(QUICK_MS, easing = Easing)

    /** 指定档位 + 减弱动效开关的 tween；调用方无需自己拼 tween(duration(...)). */
    fun <T> timed(ms: Int, reducedMotion: Boolean): FiniteAnimationSpec<T> =
        tween(duration(ms, reducedMotion), easing = Easing)
}
