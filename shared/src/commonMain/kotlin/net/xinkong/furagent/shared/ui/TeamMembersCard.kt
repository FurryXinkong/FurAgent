package net.xinkong.furagent.shared.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.i18n.Localization

/**
 * 团队成员卡片（双端共用），样式对齐 WorkBuddy：
 * 折叠态一行「N 位团队成员 ⌃」，展开后每位成员一行：圆形头像字母 + 名字 + 状态。
 *
 * 数据来源：当前会话里 AI 派生的子会话（SUB_SESSION 消息），由调用方传入。
 * 组件只负责展示与折叠，不碰存储。
 */
@Composable
fun TeamMembersCard(
    members: List<TeamMember>,
    modifier: Modifier = Modifier,
    onMemberClick: ((TeamMember) -> Unit)? = null,
    initiallyExpanded: Boolean = false
) {
    if (members.isEmpty()) return
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    val scheme = MaterialTheme.colorScheme
    val running = members.count { it.status == MemberStatus.RUNNING }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = scheme.surfaceContainerHigh.copy(alpha = 0.5f)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            // 折叠头：人数 + 进行中状态 + 展开箭头
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${members.firstOrNull()?.initial ?: "E"}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onPrimary,
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(scheme.primary),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    Localization.t("team.member_count", members.size),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (running > 0) {
                    Text(
                        "$running ${Localization.t("team.running")}",
                        fontSize = 11.sp,
                        color = scheme.primary
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    if (expanded) "⌄" else "⌃",
                    fontSize = 14.sp,
                    color = scheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column {
                    members.forEach { m ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = onMemberClick != null) { onMemberClick?.invoke(m) }
                                .padding(horizontal = 4.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                m.initial,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = scheme.onPrimary,
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when (m.status) {
                                    MemberStatus.RUNNING -> scheme.primary
                                    MemberStatus.FAILED -> scheme.error
                                    else -> scheme.primary.copy(alpha = 0.55f)
                                }
                                    ),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    m.name,
                                    fontSize = 13.sp,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (m.detail.isNotBlank()) {
                                    Text(
                                        m.detail,
                                        fontSize = 11.sp,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            val statusText = when (m.status) {
                                MemberStatus.RUNNING -> Localization.t("team.running")
                                MemberStatus.DONE -> Localization.t("team.done")
                                MemberStatus.FAILED -> Localization.t("team.failed")
                                MemberStatus.IDLE -> Localization.t("team.idle")
                            }
                            Text(statusText, fontSize = 11.sp, color = scheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

data class TeamMember(
    val id: String,
    val name: String,
    val detail: String = "",
    val status: MemberStatus = MemberStatus.DONE,
    val initial: String = name.take(1).uppercase()
)

enum class MemberStatus { RUNNING, DONE, FAILED, IDLE }
