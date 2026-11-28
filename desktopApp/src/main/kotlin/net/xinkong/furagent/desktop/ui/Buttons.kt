package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import net.xinkong.furagent.shared.ui.FurNeutralButton
import net.xinkong.furagent.shared.ui.FurNeutralButtonColors
import net.xinkong.furagent.shared.ui.FurNeutralOutlinedButton

/**
 * 桌面按钮统一外观。实现在 shared 的 [FurNeutralButton] / [FurNeutralOutlinedButton]，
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
