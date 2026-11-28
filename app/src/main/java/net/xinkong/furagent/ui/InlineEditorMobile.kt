package net.xinkong.furagent.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import net.xinkong.furagent.shared.ui.InlineEditorCard
import net.xinkong.furagent.shared.ui.InlineEditorColors

/** 移动端统一编辑卡：与桌面端共用交互骨架，颜色跟随 Material 主题。 */
@Composable
fun MobileInlineEditor(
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
    val scheme = MaterialTheme.colorScheme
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
            container = scheme.surfaceVariant.copy(alpha = 0.45f),
            field = scheme.surface,
            text = scheme.onSurface,
            placeholder = scheme.onSurfaceVariant,
            accent = scheme.primary,
            muted = scheme.onSurfaceVariant,
            border = scheme.outlineVariant
        )
    )
}
