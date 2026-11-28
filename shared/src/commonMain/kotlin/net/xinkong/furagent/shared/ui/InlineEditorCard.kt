package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 当前获得焦点的行内编辑框：桌面全局 Ctrl+V 把图片路径投到这里，而不是永远灌进底部主输入框。
 * 编辑已发送消息时粘贴图片，应改写成该消息的草稿内容。无编辑器聚焦时为 null。
 */
object InlineEditorPasteTarget {
    var focused: ((String) -> Unit)? = null
}

/**
 * 双端统一的「行内编辑输入框」——极简就地编辑，没有卡片外壳、没有取消/保存按钮。
 *
 * 交互约定（用户明确要求）：
 * - 就是一个输入框，进入即全选，直接改写
 * - Enter / 键盘完成键 = 提交；点击别处（失焦）也 = 提交
 * - Esc = 取消，恢复原内容
 * - 内容清空 = 不合法：不改原值，直接退出编辑（等价于取消）
 *
 * 历史版本的「外层卡片 + 取消/保存按钮」已废弃：那种编辑 UI 太重，被用户否决。
 * title / saveLabel 参数仅保留源码兼容，不再渲染任何按钮或标题。
 */
data class InlineEditorColors(
    val container: Color,
    val field: Color,
    val text: Color,
    val placeholder: Color,
    val accent: Color,
    val muted: Color,
    val border: Color
)

@Composable
fun InlineEditorCard(
    value: String,
    onSave: (String) -> Unit,
    onCancel: () -> Unit,
    colors: InlineEditorColors,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = true,
    minHeight: Dp = if (singleLine) 40.dp else 104.dp,
    /** 源码兼容：极简模式不再渲染标题与按钮。 */
    title: String? = null,
    saveLabel: String? = null,
    /** 草稿按消息 id 隔离，切换消息时重新全选。 */
    draftKey: Any? = null
) {
    var draft by remember(value, draftKey) {
        mutableStateOf(TextFieldValue(value, TextRange(0, value.length)))
    }
    val focusRequester = remember { FocusRequester() }
    // 提交只允许发生一次：Enter 提交后失焦不能再触发第二次。
    var committed by remember(value, draftKey) { mutableStateOf(false) }
    // 首次聚焦前失焦不算「点击别处」，避免刚进入就误提交。
    var everFocused by remember(value, draftKey) { mutableStateOf(false) }
    LaunchedEffect(draftKey) { focusRequester.requestFocus() }
    val pasteSinkForThis: (String) -> Unit = { path ->
        if (!committed) {
            val insert = if (draft.text.isBlank()) path else "\n$path"
            draft = TextFieldValue(
                draft.text + insert,
                TextRange((draft.text + insert).length)
            )
        }
    }
    // 聚焦期间注册图片粘贴目标；失焦/销毁注销，避免旧编辑器抢走主输入框的图片。
    DisposableEffect(draftKey) {
        onDispose {
            if (InlineEditorPasteTarget.focused?.let { it === pasteSinkForThis } == true) {
                InlineEditorPasteTarget.focused = null
            }
        }
    }

    val commit: () -> Unit = {
        if (!committed) {
            committed = true
            val text = draft.text.trim()
            // 清空 = 不合法：恢复原内容（不调用 onSave，调用方保持原值）。
            if (text.isNotBlank()) onSave(text) else onCancel()
        }
    }
    val cancel: () -> Unit = {
        if (!committed) {
            committed = true
            onCancel()
        }
    }

    BasicTextField(
        value = draft,
        onValueChange = { draft = it },
        singleLine = singleLine,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .background(colors.field, RoundedCornerShape(FurUi.ControlRadius))
            .border(FurUi.BorderWidth, colors.border, RoundedCornerShape(FurUi.ControlRadius))
            .focusRequester(focusRequester)
            .onFocusChanged { focusState ->
                if (focusState.isFocused) {
                    everFocused = true
                    InlineEditorPasteTarget.focused = pasteSinkForThis
                    // 再次聚焦时也全选：符合 Finder / Notion 行内重命名的肌肉记忆。
                    draft = TextFieldValue(draft.text, TextRange(0, draft.text.length))
                } else if (everFocused) {
                    if (InlineEditorPasteTarget.focused?.let { it === pasteSinkForThis } == true) {
                        InlineEditorPasteTarget.focused = null
                    }
                    // 点击别处（失焦）= 提交。
                    commit()
                }
            }
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown) false
                else when (keyEvent.key) {
                    Key.Escape -> { cancel(); true }
                    Key.Enter -> {
                        // 与聊天输入框一致：多行编辑时 Shift+Enter 换行，不提交。
                        if (!singleLine && keyEvent.isShiftPressed) false
                        else { commit(); true }
                    }
                    else -> false
                }
            }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        textStyle = TextStyle(fontSize = FurUi.BodyText, color = colors.text),
        cursorBrush = SolidColor(colors.accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { commit() }),
        decorationBox = { inner ->
            if (draft.text.isEmpty() && placeholder.isNotBlank()) {
                Text(placeholder, fontSize = FurUi.BodyText, color = colors.placeholder)
            }
            inner()
        }
    )
}
