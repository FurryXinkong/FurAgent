package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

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
import net.xinkong.furagent.shared.data.ChatMessage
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
    msg: ChatMessage,
    onCopy: (ChatMessage) -> Unit,
    content: @Composable () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    var menuOffset by remember { mutableStateOf(Offset.Zero) }
    Box {
        Box(
            Modifier.pointerInput(msg.id) {
                awaitPointerEventScope {
                    while (true) {
                        // Initial: open our menu before children see the right-click.
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            menuOffset = event.changes.firstOrNull()?.position ?: Offset.Zero
                            menuOpen = true
                            event.changes.forEach { it.consume() }
                        }
                        // Main: consume again so SelectionContainer's native text menu
                        // (white "Copy" popup) never receives the same right-click.
                        val main = awaitPointerEvent(PointerEventPass.Main)
                        if (main.type == PointerEventType.Press && main.buttons.isSecondaryPressed) {
                            main.changes.forEach { it.consume() }
                        }
                    }
                }
            }
        ) { content() }
        if (menuOpen) {
        Box(Modifier.offset { IntOffset(menuOffset.x.toInt(), menuOffset.y.toInt()) }.size(1.dp)) {
            CompactDropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                containerColor = CardColor()
            ) {
                CompactDropdownMenuItem(
                    text = { Text(Localization.t("common.copy"), fontSize = 12.sp, color = TextPrimary()) },
                    onClick = { menuOpen = false; onCopy(msg) }
                )
            }
        }
        }
    }
}
