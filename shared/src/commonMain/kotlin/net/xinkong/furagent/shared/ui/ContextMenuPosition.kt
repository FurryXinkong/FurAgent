package net.xinkong.furagent.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp

/**
 * 右键菜单定位状态。
 *
 * 关键：DropdownMenu 的 offset 是相对「菜单锚点组件的左下角」，而右键事件的
 * position 是相对「pointerInput 所在组件」。两者常常不是同一个组件（例如右键
 * 整张卡片、菜单却挂在右上角三点按钮上），直接把局部坐标塞进 offset 必然错位。
 *
 * 这里分别记录 pointerInput 节点与菜单锚点节点在窗口中的坐标，最终换算为
 * 相对锚点左下角的偏移，从而让菜单精确出现在鼠标位置。三点按钮打开时调用
 * [reset] 回到锚点默认位置。
 */
class ContextMenuPosition internal constructor() {
    private val _offset = mutableStateOf(DpOffset.Zero)
    val offset: DpOffset get() = _offset.value

    private var density = 1f
    private var localPointer = Offset.Zero
    private var sourceWindow = Offset.Zero
    private var sourceKnown = false
    private var anchorWindow = Offset.Zero
    private var anchorHeightPx = 0f
    private var anchorKnown = false
    private var pointerKnown = false
    private var pointerRoot = Offset.Zero

    /** 右键事件：记录 pointerInput 局部像素坐标。 */
    fun update(xPx: Float, yPx: Float, density: Float) {
        if (density > 0f) this.density = density
        localPointer = Offset(xPx, yPx)
        pointerKnown = true
        pointerRoot = sourceWindow + localPointer
        recompute()
    }

    /** pointerInput 所在节点在窗口中的位置，由 Modifier 自动写入。 */
    fun setSourceWindow(position: Offset) {
        sourceWindow = position
        sourceKnown = true
        if (pointerKnown) pointerRoot = sourceWindow + localPointer
        recompute()
    }

    /** 菜单锚点节点在窗口中的位置与高度，由 [contextMenuAnchor] 自动写入。 */
    fun setAnchor(position: Offset, heightPx: Float) {
        anchorWindow = position
        anchorHeightPx = heightPx
        anchorKnown = true
        recompute()
    }

    /** 三点按钮打开：菜单贴回锚点，忽略上一次右键坐标。 */
    fun reset() {
        pointerKnown = false
        localPointer = Offset.Zero
        _offset.value = DpOffset.Zero
    }

    private fun recompute() {
        if (!pointerKnown || !sourceKnown) return
        // 右键与菜单挂在同一组件时，某些 Compose 版本不会回调 anchor；
        // 此时以右键组件自身为锚点，保证菜单仍落在鼠标位置。
        val ax = if (anchorKnown) anchorWindow.x else sourceWindow.x
        val ay = if (anchorKnown) anchorWindow.y else sourceWindow.y
        val ah = if (anchorKnown) anchorHeightPx else 0f
        val d = if (density > 0f) density else 1f
        _offset.value = DpOffset(
            ((pointerRoot.x - ax) / d).dp,
            ((pointerRoot.y - ay - ah) / d).dp
        )
    }
}

/** 标记承载弹出菜单的组件，让右键 offset 能换算到它的左下角。 */
fun Modifier.contextMenuAnchor(pos: ContextMenuPosition): Modifier =
    this.onGloballyPositioned { coords ->
        pos.setAnchor(coords.positionInWindow(), coords.size.height.toFloat())
    }

@Composable
fun rememberContextMenuPosition(): ContextMenuPosition = remember { ContextMenuPosition() }
