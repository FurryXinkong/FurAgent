package net.xinkong.furagent.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import net.xinkong.furagent.shared.ui.Radius

/**
 * 统一搜索框：放大镜 + 清除按钮 + 圆角 + 配色。
 *
 * （一处用 pocoFieldColors、一处内联 OutlinedTextFieldDefaults.colors）。
 */
@Composable
fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder) },
        leadingIcon = {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingIcon = {
            if (value.isNotEmpty()) {
                TextButton(onClick = { onValueChange("") }) { Text("×") }
            }
        },
        modifier = modifier,
        singleLine = singleLine,
        shape = RoundedCornerShape(Radius.SM),
        colors = pocoFieldColors()
    )
}
