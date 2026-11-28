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
                    members.firstOrNull()?.initial ?: "E",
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
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    members.forEach { m ->
                        var detailOpen by remember(m.id) { mutableStateOf(false) }
                        val doneCount = m.steps.count { it.done }
                        val hasSteps = m.steps.isNotEmpty()
                        Column {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = onMemberClick != null || hasSteps) {
                                        if (hasSteps) detailOpen = !detailOpen
                                        onMemberClick?.invoke(m)
                                    }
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
                                    Text(m.name, fontSize = 13.sp, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (m.detail.isNotBlank()) {
                                        Text(m.detail, fontSize = 11.sp, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (hasSteps) {
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            "$doneCount/${m.steps.size}",
                                            fontSize = 10.sp,
                                            color = if (doneCount == m.steps.size) scheme.primary else scheme.onSurfaceVariant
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
                                if (hasSteps) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (detailOpen) "⌄" else "⌃", fontSize = 13.sp, color = scheme.onSurfaceVariant)
                                }
                            }
                            // 步骤详情：截图任务面板那种「列表 + 勾选 + 过程文字」。
                            AnimatedVisibility(visible = detailOpen && hasSteps) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 34.dp, end = 4.dp, bottom = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    m.steps.forEach { step ->
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                if (step.done) "✓" else "○",
                                                fontSize = 12.sp,
                                                color = if (step.done) scheme.primary else scheme.onSurfaceVariant,
                                                modifier = Modifier.width(16.dp)
                                            )
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    step.title,
                                                    fontSize = 11.sp,
                                                    color = if (step.done) scheme.onSurfaceVariant else scheme.onSurface,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (step.detail.isNotBlank()) {
                                                    Text(step.detail, fontSize = 10.sp, color = scheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                    }
                                    if (m.fullDetail.isNotBlank()) {
                                        Text(
                                            m.fullDetail,
                                            fontSize = 10.sp,
                                            color = scheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 4.dp),
                                            maxLines = 6,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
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
    val initial: String = name.take(1).uppercase(),
    /** 子代理的步骤列表（对应截图任务面板里的可展开步骤）。 */
    val steps: List<MemberStep> = emptyList(),
    /** 完整输出/详情，展开步骤时展示。 */
    val fullDetail: String = ""
)

/** 子代理任务的一个步骤。 */
data class MemberStep(
    val title: String,
    val done: Boolean = false,
    val detail: String = ""
)

enum class MemberStatus { RUNNING, DONE, FAILED, IDLE }
