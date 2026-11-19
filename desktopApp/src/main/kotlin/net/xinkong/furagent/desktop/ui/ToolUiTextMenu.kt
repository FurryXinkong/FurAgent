@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.data.DesktopMessage
import net.xinkong.furagent.shared.i18n.Localization

/**
 * Compose's native text context menu (the white "Copy" popup) does not follow the
 * app theme and ignores our own right-click menu. Provide a no-op provider so it
 * never appears. Scoped to the chat message list only, so input fields keep their
 * native cut/copy/paste menu.
 */
private object NoOpTextContextMenuProvider : TextContextMenuProvider {
    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) = Unit
}

@Composable
internal fun NoNativeTextMenu(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalTextContextMenuDropdownProvider provides NoOpTextContextMenuProvider,
        LocalTextContextMenuToolbarProvider provides NoOpTextContextMenuProvider,
        content = content
    )
}

/**
 * A compact row that carries the app's own right-click "Copy" menu. Used for
 * work-process rows that have no full [MessageItemWithMenu], so every message
 * can be copied individually instead of always copying the newest one.
 */
@Composable
internal fun CopyableWorkItem(
    msg: DesktopMessage,
    onCopy: (DesktopMessage) -> Unit,
    content: @Composable () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    var menuOffset by remember { mutableStateOf(Offset.Zero) }
    Box {
        Box(
            Modifier.pointerInput(msg.id) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            menuOffset = event.changes.firstOrNull()?.position ?: Offset.Zero
                            menuOpen = true
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            }
        ) { content() }
        Box(Modifier.offset { IntOffset(menuOffset.x.toInt(), menuOffset.y.toInt()) }.size(1.dp)) {
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                containerColor = CardColor()
            ) {
                DropdownMenuItem(
                    text = { Text(Localization.t("ui.copy"), fontSize = 12.sp, color = TextPrimary()) },
                    onClick = { menuOpen = false; onCopy(msg) }
                )
            }
        }
    }
}
