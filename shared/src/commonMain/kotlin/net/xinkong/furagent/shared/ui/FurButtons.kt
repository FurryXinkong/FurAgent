package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * 双端共用的中性按钮外观：卡片底、1dp 中性描边、ControlRadius 圆角、正文色文字。
 *
 * 桌面与移动端各自保留一个同包同名的 `Button` / `OutlinedButton` 薄壳来覆盖
 * Material3 同名函数（调用方 `import androidx.compose.material3.*` 无需改写），
 * 真正的实现只在这里，避免两端各维护一份、改一处忘另一处。
 */
@Composable
fun FurNeutralButtonColors(): ButtonColors = ButtonDefaults.outlinedButtonColors(
    containerColor = MaterialTheme.colorScheme.surface,
    contentColor = MaterialTheme.colorScheme.onSurface,
    disabledContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
    disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
)

@Composable
fun FurNeutralButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(FurUi.ControlRadius),
    colors: ButtonColors = FurNeutralButtonColors(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit
) {
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        border = border ?: BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = colors,
        contentPadding = contentPadding,
        content = content
    )
}

@Composable
fun FurNeutralOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(FurUi.ControlRadius),
    colors: ButtonColors = FurNeutralButtonColors(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit
) {
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        border = border ?: BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = colors,
        contentPadding = contentPadding,
        content = content
    )
}
