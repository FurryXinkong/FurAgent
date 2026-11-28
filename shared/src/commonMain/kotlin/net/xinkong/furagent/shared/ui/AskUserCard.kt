package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
/**
 * 结构化问答卡片（双端共用），样式对齐 WorkBuddy：
 * 顶部问题 + 编号选项（当前项高亮带右箭头）+ 「✎ 其他补充」自由输入 + 发送按钮。
 * 以对话流内联卡片呈现（非模态），不遮挡背后 UI；两端挂在消息列表末尾。
 *
 * @param request 当前问答请求；null 时不显示。
 * @param onAnswer 用户选定答案（点选项或输入后发送）。
 * @param onSkip 用户跳过此问题（回灌「用户未回答」让 AI 继续）；为空时不显示跳过按钮。
 */
@Composable
fun AskUserCard(
    header: String?,
    question: String?,
    options: List<String>,
    onAnswer: (String) -> Unit,
    onSkip: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val request = if (header != null && question != null && options.size >= 2) {
        RequestView(header, question, options)
    } else null
    if (request == null) return
    var selected by remember(request) { mutableStateOf(-1) }
    var other by remember(request) { mutableStateOf("") }
    var useOther by remember(request) { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp)) {
                // 顶部：短标签 + 问题正文
                Text(
                    request.header,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                // 问题正文 + 选项 + 补充输入：整体可滚动，最大高度受限，
                // 保证底部「发送 / 跳过」永远在屏幕内可点（选项多时不会被挤出屏幕）。
                Column(
                    Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                Text(
                    request.question,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(14.dp))

                // 编号选项：点选即选中，高亮 + 右箭头
                request.options.forEachIndexed { idx, opt ->
                    val isSelected = selected == idx && !useOther
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            )
                            .clickable { selected = idx; useOther = false }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${idx + 1}",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(20.dp)
                        )
                        Text(
                            opt,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (isSelected) {
                            Text("→", fontSize = 16.sp, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }

                // 其他补充：点选后输入框获焦（简化为直接显示输入框）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { useOther = true }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("✎", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.additional_notes"),
                        fontSize = 13.sp,
                        color = if (useOther) MaterialTheme.colorScheme.primary
                               else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (useOther) {
                    OutlinedTextField(
                        value = other,
                        onValueChange = { other = it; selected = -1 },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.enter_your_reply")) },
                        minLines = 2,
                        maxLines = 4
                    )
                }
                } // 可滚动区结束
                Spacer(Modifier.height(12.dp))

                // 发送按钮（整行，避免依赖图标资源）
                val canSend = (selected in request.options.indices && !useOther) ||
                        (useOther && other.isNotBlank())
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (canSend) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .clickable(enabled = canSend) {
                            val answer = if (useOther) other.trim() else request.options[selected]
                            onAnswer(answer)
                        }
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.send"),
                        fontSize = 14.sp,
                        color = if (canSend) MaterialTheme.colorScheme.onPrimary
                               else MaterialTheme.colorScheme.onSurfaceVariant
                    )
            }
                Spacer(Modifier.height(8.dp))
                if (onSkip != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            .clickable { onSkip() }
                            .padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Text(
                            "跳过此问题，让 AI 自行决定继续",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
        }
    }
}

/** commonMain 内部的轻量视图数据（避免依赖 jvmCommonMain 的 AskUserContract）。 */
private data class RequestView(
val header: String,
val question: String,
val options: List<String>
)
