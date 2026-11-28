package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Motion

/**
 * 带可见垂直滚动条的 LazyColumn（桌面端统一入口）。
 *
 * Foundation 的滚动条只有在内容溢出时才绘制 thumb，平时不占位、不挡内容；
 * 之前除了聊天页，其余列表都是纯 LazyColumn，用户只能盲划，根本不知道还能滚。
 *
 * 参数与 LazyColumn 对齐，调用方只需把 `LazyColumn(` 换成 `ScrollableLazyColumn(`。
 */
@Composable
fun ScrollableLazyColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(),
    reverseLayout: Boolean = false,
    verticalArrangement: Arrangement.Vertical = if (!reverseLayout) Arrangement.Top else Arrangement.Bottom,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    userScrollEnabled: Boolean = true,
    /** false = 按内容高度测量（侧栏分区用），不强制填满父容器。 */
    fillHeight: Boolean = true,
    content: LazyListScope.() -> Unit
) {
    // fillMaxWidth 不能省：外层 Box 是 wrap-content，如果只让滚动条参与测量，
    // Box 宽度就只剩滚动条的 8dp，列表被压成一字一行（知识库画像页整段竖排就是这个原因）。
    Box(modifier.fillMaxWidth()) {
        LazyColumn(
            modifier = if (fillHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
            state = state,
            contentPadding = contentPadding,
            reverseLayout = reverseLayout,
            verticalArrangement = verticalArrangement,
            horizontalAlignment = horizontalAlignment,
            userScrollEnabled = userScrollEnabled,
            content = content
        )
        Box(Modifier.matchParentSize()) {
            VisibleVerticalScrollbar(
                rememberScrollbarAdapter(state),
                canScroll = state.canScrollForward || state.canScrollBackward,
                scrolling = state.isScrollInProgress
            )
        }
    }
}

/**
 * 带可见垂直滚动条的 Column（用于 `Modifier.verticalScroll(state)` 的场景）。
 */
@Composable
fun ScrollableColumn(
    modifier: Modifier = Modifier,
    state: ScrollState = rememberScrollState(),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit
) {
    Box(modifier) {
        // 不能用 matchParentSize()：弹窗里外层 Box 是 heightIn(max=...) 的 wrap-content
        // 高度，matchParentSize 在尺寸不固定的 Box 里会把 Column 测量成极窄宽度，
        // 文字逐字竖排（编辑模型弹窗曾经整列竖排）。用 fillMaxWidth + wrap height 才对。
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(state),
            verticalArrangement = verticalArrangement,
            horizontalAlignment = horizontalAlignment,
            content = content
        )
        // 滚动条必须用 matchParentSize 的内层 Box 包裹：
        // 直接给滚动条 fillMaxHeight() 会以 heightIn(max=600) 的 max 参与测量，
        // 把外层 wrap-content Box 撑到 600dp → 内容只有半屏时底部一大片空白（所有弹窗都中招）。
        // matchParentSize 的 child 不参与父尺寸测量，只匹配最终尺寸 → 高度由内容 Column 决定。
        Box(Modifier.matchParentSize()) {
            VisibleVerticalScrollbar(
                rememberScrollbarAdapter(state),
                canScroll = state.maxValue > 0,
                scrolling = state.isScrollInProgress
            )
        }
    }
}

/**
 * 侧边滚动条：仅在用户**正在滚动**时显示，停止滚动约 1 秒后淡出。
 *
 * P2 #4：以前只要能滚就常显（canScrollForward/Backward 一为真就画），
 * 长列表右侧永远挂一根条。现在用 isScrollInProgress 触发，LaunchedEffect
 * 在停止滚动后延迟收起，AnimatedVisibility 负责淡入淡出；减弱动效下 0ms。
 */
@Composable
private fun BoxScope.VisibleVerticalScrollbar(
    adapter: androidx.compose.foundation.v2.ScrollbarAdapter,
    canScroll: Boolean,
    scrolling: Boolean
) {
    // 内容没溢出时不画：Foundation 的 thumb 在不可滚动时会拉满整条，看着就是一根空的滚动条。
    if (!canScroll) return
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(scrolling) {
        if (scrolling) {
            show = true
        } else {
            delay(SCROLLBAR_HIDE_DELAY_MS)
            show = false
        }
    }
    val reduceMotion = LocalReducedMotion.current
    val fadeMs = Motion.duration(Motion.QUICK_MS, reduceMotion)
    Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
        AnimatedVisibility(
            visible = show,
            enter = fadeIn(tween(fadeMs)),
            exit = fadeOut(tween(fadeMs))
        ) {
            VerticalScrollbar(
                adapter = adapter,
                modifier = Modifier.fillMaxHeight().width(8.dp),
                style = LocalScrollbarStyle.current.copy(
                    thickness = 8.dp,
                    unhoverColor = BorderSubtle().copy(alpha = 0.65f),
                    hoverColor = AccentColor().copy(alpha = 0.9f)
                )
            )
        }
    }
}

private const val SCROLLBAR_HIDE_DELAY_MS = 1000L
