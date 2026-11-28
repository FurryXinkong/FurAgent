package net.xinkong.furagent.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import net.xinkong.furagent.shared.ui.ContextMenuPosition
import net.xinkong.furagent.shared.ui.contextMenuAnchor
import net.xinkong.furagent.shared.ui.rememberContextMenuPosition

/**
 * 右键菜单的单一状态机。
 *
 * 把「是否展开」「鼠标坐标换算」「锚点标记」「右键 / 三点两种打开方式」收在一处，
 * 避免每个页面各写一份 menuOpen + menuPos + density + reset()，再次出现菜单错位。
 *
 * - [rightClick]：整行/整卡右键，菜单落在鼠标位置。
 * - [openAtAnchor]：三点按钮或行点击，菜单贴回锚点左下角。
 * - [dismiss]：只关闭，不清除坐标；下次三点打开会由 [openAtAnchor] 显式复位。
 */
class ContextMenuState internal constructor(
    val position: ContextMenuPosition,
    private val density: Float
) {
    private val _expanded = mutableStateOf(false)
    val expanded: Boolean get() = _expanded.value

    /** 绑定到右键命中的组件；同时记录该组件在窗口中的位置。 */
    fun rightClick(key: Any): Modifier =
        Modifier.onContextMenuRightClick(key, density, position) { _expanded.value = true }

    /** 绑定到承载菜单的组件（通常是三点按钮的小 Box）。 */
    fun anchor(): Modifier = Modifier.contextMenuAnchor(position)

    /** 自定义 pointerInput 场景：直接写入局部坐标并展开。 */
    fun onPointer(xPx: Float, yPx: Float) {
        position.update(xPx, yPx, density)
        _expanded.value = true
    }

    /** 自定义 pointerInput 场景：同步组件在窗口中的位置。 */
    fun sourceModifier(): Modifier = Modifier.onGloballyPositioned { coords ->
        position.setSourceWindow(coords.positionInRoot())
    }

    /** 三点按钮 / 非右键点击：复位坐标后贴锚点展开。 */
    fun openAtAnchor() {
        position.reset()
        _expanded.value = true
    }

    fun dismiss() {
        _expanded.value = false
    }
}

@Composable
fun rememberContextMenuState(): ContextMenuState {
    val density = LocalDensity.current.density
    val position = rememberContextMenuPosition()
    return remember(density, position) { ContextMenuState(position, density) }
}
