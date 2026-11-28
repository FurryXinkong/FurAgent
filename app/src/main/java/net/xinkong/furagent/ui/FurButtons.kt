package net.xinkong.furagent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.ui.FurNeutralButton
import net.xinkong.furagent.shared.ui.FurNeutralButtonColors
import net.xinkong.furagent.shared.ui.FurNeutralOutlinedButton

/**
 * 移动端按钮统一外观。实现在 shared 的 [FurNeutralButton] / [FurNeutralOutlinedButton]，
 * 这里只保留同包同名薄壳以覆盖 Material3 的 Button/OutlinedButton。
 */
@Composable
fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius),
    colors: ButtonColors = FurNeutralButtonColors(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit
) = FurNeutralButton(onClick, modifier, enabled, shape, colors, border, contentPadding, content)

@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius),
    colors: ButtonColors = FurNeutralButtonColors(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit
) = FurNeutralOutlinedButton(onClick, modifier, enabled, shape, colors, border, contentPadding, content)

/**
 * 等宽分段选择行：手机端窄屏上多个选项按钮必须等宽 + 单行文字。
 * 裸 Row + 无固定宽度的 OutlinedButton 会把 "Custom" 挤成竖排单字。
 * 全项目「多选一」按钮组统一走这里，避免每个调用点重复这段布局。
 */
@Composable
fun <T> SegmentedChoiceRow(
    options: List<Pair<T, String>>,
    selected: T,
    enabled: Boolean = true,
    onPick: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            OutlinedButton(
                modifier = Modifier.weight(1f),
                onClick = { if (enabled) onPick(value) },
                enabled = enabled,
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = if (isSelected)
                        MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface
                ),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
            ) {
                Text(
                    label,
                    fontSize = 12.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                )
            }
        }
    }
}

