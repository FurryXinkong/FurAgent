package net.xinkong.furagent.shared.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.DurationBasedAnimationSpec
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset

/**
 * FurAgent 动画封装：把 Motion 的时长/缓动与 LocalReducedMotion 收敛到调用点外。
 *
 * 组件内容仍由调用方决定，这里只负责统一过渡曲线，避免各页面重复手写
 * `fadeIn(tween(...)) togetherWith fadeOut(tween(...))` 且忘记减弱动效。
 */

/** 状态/内容切换：220ms 交叉淡入淡出。 */
@Composable
fun <S> FurFadeContent(
    targetState: S,
    modifier: Modifier = Modifier,
    label: String = "FurFadeContent",
    content: @Composable AnimatedContentScope.(S) -> Unit
) {
    val ms = Motion.duration(Motion.NORMAL_MS, LocalReducedMotion.current)
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = { fadeIn(tween(ms)) togetherWith fadeOut(tween(ms)) },
        label = label,
        content = content
    )
}

/** 右侧面板等横向区域：淡入 + 轻量侧滑，退出略快。 */
@Composable
fun FurPaneTransition(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable AnimatedVisibilityScope.() -> Unit
) {
    val ms = Motion.duration(Motion.NORMAL_MS, LocalReducedMotion.current)
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(ms)) + slideInHorizontally(tween(ms)) { it / 10 },
        exit = fadeOut(tween(Motion.duration(Motion.QUICK_MS, LocalReducedMotion.current))) +
            slideOutHorizontally(tween(Motion.duration(Motion.QUICK_MS, LocalReducedMotion.current))) { it / 12 },
        content = content
    )
}

/** 通用动画 spec：把硬编码时长替换为 Motion 档位，并自动接入减弱动效。 */
@Composable
fun <T> furSpec(ms: Int = Motion.QUICK_MS): FiniteAnimationSpec<T> =
    Motion.timed(ms, LocalReducedMotion.current)

/** `infiniteRepeatable` 专用：它需要 DurationBasedAnimationSpec，而不是更宽的 FiniteAnimationSpec。 */
@Composable
fun <T> furDurationSpec(
    ms: Int = Motion.QUICK_MS,
    delayMillis: Int = 0,
    easing: Easing = Motion.Easing
): DurationBasedAnimationSpec<T> = tween(
    durationMillis = Motion.duration(ms, LocalReducedMotion.current),
    delayMillis = if (LocalReducedMotion.current) 0 else delayMillis,
    easing = easing
)

/** LazyColumn/LazyRow 列表项统一进退场。 */
@Composable
fun LazyItemScope.furAnimateItem(): Modifier = Modifier.animateItem(
    fadeInSpec = furSpec<Float>(Motion.NORMAL_MS),
    placementSpec = furSpec<IntOffset>(Motion.SLOW_MS),
    fadeOutSpec = furSpec<Float>(Motion.QUICK_MS)
)
