package net.xinkong.furagent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.wake.WakeSchedule

/**
 * 主动唤醒表单的公共零件。
 *
 * 这些控件原先是 WakePage.kt 里的 @Composable private fun——只在页面内可见，
 * 别的设置页要用只能复制一份。收口到 ui 包后全项目共用同一套布局与配色：
 * 颜色走 MaterialTheme / pocoFieldColors，圆角走 Radius，不引入私有色值。
 */

/** 带标题的设置卡片：分组标题与内容同卡，配色随主题。 */
@Composable
fun WakePanel(title: String, content: @Composable ColumnScope.() -> Unit) {
    PocoCard {
        Column(Modifier.fillMaxWidth()) {
            Text(
                title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

/** 行内数字输入：标签 + 数字框，weight 平分交给调用方的 RowScope。 */
@Composable
fun RowScope.WakeNumber(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Column(Modifier.weight(1f)) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = text,
            onValueChange = { raw ->
                val digits = raw.filter { it.isDigit() }.take(6)
                text = digits
                digits.toIntOrNull()?.let { if (it in range) onChange(it) }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall,
            colors = pocoFieldColors()
        )
    }
}

/** 带标签的文本输入；multiLine=true 时给足高度。 */
@Composable
fun WakeText(
    label: String,
    value: String,
    multiLine: Boolean = false,
    onValue: (String) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onValue,
            modifier = Modifier.fillMaxWidth().heightIn(min = if (multiLine) 88.dp else 52.dp),
            singleLine = !multiLine,
            textStyle = MaterialTheme.typography.bodySmall,
            colors = pocoFieldColors()
        )
    }
}

/** 时间窗口列表（活跃时段 / 静默时段）：添加、起止时间、删除。 */
@Composable
fun WakeWindows(
    label: String,
    windows: List<WakeSchedule.QuietWindow>,
    onChange: (List<WakeSchedule.QuietWindow>) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { onChange(windows + WakeSchedule.QuietWindow("09:00", "18:00")) }) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.add"), fontSize = 11.sp)
        }
    }
    if (windows.isEmpty()) {
        Text(net.xinkong.furagent.shared.i18n.Localization.t("common.not_set"), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    windows.forEachIndexed { index, w ->
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            WakeTimeField(w.from) { v ->
                onChange(windows.toMutableList().also { it[index] = it[index].copy(from = v) })
            }
            Text(" — ", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            WakeTimeField(w.to) { v ->
                onChange(windows.toMutableList().also { it[index] = it[index].copy(to = v) })
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onChange(windows.toMutableList().also { it.removeAt(index) }) }) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/** HH:MM 时间输入，合法时提交。 */
@Composable
fun RowScope.WakeTimeField(value: String, onCommit: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            text = raw.take(5)
            if (Regex("^\\d{1,2}:\\d{2}$").matches(text)) onCommit(text)
        },
        modifier = Modifier.weight(1f, fill = false).widthIn(min = 72.dp, max = 110.dp),
        singleLine = true,
        placeholder = { Text("HH:MM", fontSize = 11.sp) },
        textStyle = MaterialTheme.typography.bodySmall,
        colors = pocoFieldColors()
    )
}

/** 逗号/顿号分隔的关键词解析。 */
fun splitWakeList(raw: String): List<String> =
    raw.split(',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() }
