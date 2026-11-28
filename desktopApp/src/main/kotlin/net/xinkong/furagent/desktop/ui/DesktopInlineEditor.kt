package net.xinkong.furagent.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import net.xinkong.furagent.shared.ui.InlineEditorCard
import net.xinkong.furagent.shared.ui.InlineEditorColors

/** 桌面端统一编辑卡：与移动端共用交互骨架，颜色跟随桌面主题。 */
@Composable
fun DesktopInlineEditor(
    value: String,
    onSave: (String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = true,
    title: String? = null,
    saveLabel: String? = null,
    draftKey: Any? = null
) {
    InlineEditorCard(
        value = value,
        onSave = onSave,
        onCancel = onCancel,
        modifier = modifier,
        placeholder = placeholder,
        singleLine = singleLine,
        title = title,
        saveLabel = saveLabel,
        draftKey = draftKey,
        colors = InlineEditorColors(
            container = CardColor(),
            field = CardHoverColor(),
            text = TextPrimary(),
            placeholder = TextMuted(),
            accent = AccentColor(),
            muted = TextSecondary(),
            border = BorderColor()
        )
    )
}
