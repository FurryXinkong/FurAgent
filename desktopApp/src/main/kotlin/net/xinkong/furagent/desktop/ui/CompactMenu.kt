package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.ContextMenuPosition
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.furSpec

/**
 * 紧凑上下文菜单：左侧操作 + 右侧抽屉式子菜单。
 *
 * 设计目标对齐 WorkBuddy：分组操作不再用一组平铺的菜单项占满屏幕，
 * 而是把同组操作收进一个可悬停展开的二级面板里。
 */
@Composable
fun CompactContextMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    /** 菜单相对锚点的偏移；右键场景传鼠标坐标，让菜单出现在鼠标位置。 */
    offset: androidx.compose.ui.unit.DpOffset = androidx.compose.ui.unit.DpOffset.Zero,
    content: @Composable CompactMenuScope.() -> Unit
) {
    // 菜单浮在正文之上，容器必须完全不透明且比卡片高一级；
    // 半透明会让底下文字透上来，看起来像菜单“覆盖错误”。
    CompactDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        offset = offset,
        containerColor = CardStrongColor()
    ) {
        val scope = remember(this) { CompactMenuScope(this) }
        content(scope)
    }
}

class CompactMenuScope(private val columnScope: androidx.compose.foundation.layout.ColumnScope) {
    @Composable
    fun Item(
        label: String,
        icon: ImageVector? = null,
        danger: Boolean = false,
        selected: Boolean = false,
        submenuOpen: Boolean = false,
        onClick: () -> Unit
    ) {
        columnScope.run {
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            val animSpec = furSpec<androidx.compose.ui.graphics.Color>()
            val tint by animateColorAsState(
                targetValue = when {
                    danger -> ErrorColor()
                    selected || hovered || submenuOpen -> AccentColor()
                    else -> TextSecondary()
                },
                animationSpec = animSpec,
                label = "compactContextTint"
            )
            val bg by animateColorAsState(
                targetValue = when {
                    hovered || submenuOpen -> CardHoverColor()
                    else -> Color.Transparent
                },
                animationSpec = animSpec,
                label = "compactContextBg"
            )
            val labelColor by animateColorAsState(
                targetValue = if (danger) ErrorColor()
                else if (selected || hovered || submenuOpen) AccentColor()
                else TextPrimary(),
                animationSpec = animSpec,
                label = "compactContextText"
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .padding(horizontal = 4.dp)
                    .clip(RoundedCornerShape(Radius.XS))
                    .background(bg)
                    .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = tint)
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    label,
                    modifier = Modifier.weight(1f),
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    color = labelColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    @Composable
    fun SubmenuItem(
        label: String,
        icon: ImageVector,
        expanded: Boolean,
        onHoverChanged: (Boolean) -> Unit,
        onClick: () -> Unit = {}
    ) {
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        androidx.compose.runtime.LaunchedEffect(hovered) { onHoverChanged(hovered) }
        // 菜单关闭/组合销毁时归还子面板状态，否则下次打开仍停在上次的二级抽屉。
        androidx.compose.runtime.DisposableEffect(Unit) {
            onDispose { onHoverChanged(false) }
        }
        Item(
            label = label,
            icon = icon,
            selected = expanded,
            submenuOpen = expanded,
            onClick = onClick
        )
    }

    @Composable
    fun Section() {
        columnScope.run {
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp, horizontal = 6.dp)
                    .height(1.dp)
                    .background(BorderColor())
            )
        }
    }

    @Composable
    fun SideBySide(
        mainWidth: androidx.compose.ui.unit.Dp = 190.dp,
        panelWidth: androidx.compose.ui.unit.Dp = 178.dp,
        main: @Composable ColumnScope.() -> Unit,
        panel: (@Composable ColumnScope.() -> Unit)? = null
    ) {
        columnScope.run {
            Row(Modifier.width(if (panel == null) mainWidth else mainWidth + panelWidth)) {
                Column(Modifier.width(mainWidth)) { main() }
                if (panel != null) {
                    Box(
                        Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(BorderColor())
                    )
                    Column(Modifier.width(panelWidth)) { panel() }
                }
            }
        }
    }
}

/** 二级面板标题，用极小的弱化文字标识抽屉归属。 */
@Composable
fun ColumnScope.MenuPanelTitle(text: String) {
    Text(
        text,
        modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 3.dp),
        fontSize = 11.sp,
        color = TextMuted(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

/**
 * 右键打开上下文菜单：捕获指针局部坐标并写入 [ContextMenuPosition]，
 * 让菜单出现在鼠标位置而不是组件锚点下方。
 *
 * @param key 重组合 key（一般用条目 id）
 * @param density 从 LocalDensity.current.density 传入，用于 px -> dp
 * @param onRightClick 右键命中回调（通常设置 menuOpen = true）
 */
fun Modifier.onContextMenuRightClick(
    key: Any,
    density: Float,
    pos: net.xinkong.furagent.shared.ui.ContextMenuPosition,
    onRightClick: () -> Unit
): Modifier = this
    .onGloballyPositioned { coords -> pos.setSourceWindow(coords.positionInWindow()) }
    .pointerInput(key) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            if (event.type == androidx.compose.ui.input.pointer.PointerEventType.Press &&
                event.buttons.isSecondaryPressed) {
                val change = event.changes.firstOrNull()
                if (change != null) {
                    pos.update(change.position.x, change.position.y, density)
                    event.changes.forEach { it.consume() }
                    onRightClick()
                }
            }
        }
    }
}

