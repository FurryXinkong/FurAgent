package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 阅读与编辑共用的代码阅读器：左侧行号 + 右侧文本，永远同一个组件。
 *
 * 点击只读文本即可聚焦并把光标落在点击处，[onBeginEdit] 只负责解除只读，
 * 不替换组件、不重建 TextFieldState，因此不会闪烁、不会重置点击位置。
 */
@Composable
internal fun CodeEditor(
    state: TextFieldState,
    readOnly: Boolean,
    error: String?,
    onBeginEdit: () -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    val text by remember { derivedStateOf { state.text.toString() } }
    val lineCount = text.count { it == '\n' } + 1
    val digits = lineCount.toString().length.coerceAtLeast(2)
    val gutterWidth = (16 + digits * 9).dp
    val lineNumberColor = TextMuted()
    val bodyColor = TextPrimary()

    Row(modifier.background(CardColor())) {
        Box(
            Modifier
                .width(gutterWidth)
                .fillMaxHeight()
                .clipToBounds()
                .background(CardStrongColor().copy(alpha = 0.35f))
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer { translationY = -scrollState.value.toFloat() }
            ) {
                for (line in 1..lineCount) {
                    Text(
                        line.toString(),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = lineNumberColor,
                        textAlign = TextAlign.End,
                        modifier = Modifier.fillMaxWidth().padding(end = 6.dp)
                    )
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f).fillMaxHeight()) {
            BasicTextField(
                state = state,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .onFocusChanged { focus -> if (focus.isFocused) onBeginEdit() }
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) false
                        else when {
                            event.isCtrlPressed && event.key == Key.S -> { onSave(); true }
                            event.key == Key.Escape -> { onCancel(); true }
                            else -> false
                        }
                    },
                readOnly = readOnly,
                scrollState = scrollState,
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = bodyColor
                ),
                cursorBrush = SolidColor(AccentColor())
            )
            if (error != null) {
                Text(
                    error,
                    fontSize = 11.sp,
                    color = ErrorColor(),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }
    }
}
