package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.MemoryStore
import net.xinkong.furagent.shared.data.ConversationGroup
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.ui.FurFadeContent
import net.xinkong.furagent.shared.ui.FurPaneTransition
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.ui.furAnimateItem
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.knowledge.KnowledgeIndex

/**
 * 分组资料/记忆配置页：占据主内容区，不盖弹窗、不阻塞其它操作。
 * 返回按钮即可回到原页面，勾选立即生效。
 */
@Composable
fun GroupConfigPanel(
    group: ConversationGroup,
    groups: List<ConversationGroup>,
    initialTab: Int = 0,
    onClose: () -> Unit
) {
    var tab by remember(group.id) { mutableIntStateOf(initialTab) }
    var refresh by remember { mutableIntStateOf(0) }
    var entered by remember(group.id) { mutableStateOf(false) }
    LaunchedEffect(group.id) { entered = true }
    val root = DesktopPaths.dataDir()
    val docs = remember(group.id, refresh) { KnowledgeIndex.readDocs(root) }
    val memories = remember(refresh) { MemoryStore.list() }

    FurPaneTransition(visible = entered, modifier = Modifier.fillMaxSize()) {
    ContentPageScaffold(
        title = group.name,
        subtitle = Localization.t(if (tab == 0) "ui.group.knowledge_desc" else "ui.group.memory_desc"),
        onBack = onClose
    ) {
        Row(Modifier.fillMaxWidth()) {
            ConfigTab(Localization.t("ui.knowledge_base"), tab == 0) { tab = 0 }
            Spacer(Modifier.width(8.dp))
            ConfigTab(Localization.t("ui.long_term_memory"), tab == 1) { tab = 1 }
        }
        Spacer(Modifier.height(10.dp))

        FurFadeContent(
            targetState = tab,
            modifier = Modifier.fillMaxWidth().weight(1f),
            label = "groupConfigTab"
        ) { currentTab ->
        ScrollableLazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = Spacing.PAGE_V),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (currentTab == 0) {
                if (docs.isEmpty()) {
                    item { Text(Localization.t("ui.group.no_knowledge"), fontSize = 12.sp, color = TextMuted()) }
                }
                docs.forEach { doc ->
                    item(key = "doc_${doc.id}") {
                        Box(Modifier.fillMaxWidth().then(furAnimateItem())) {
                        GlassCard(padding = PaddingValues(12.dp)) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val target = if (doc.groupId == group.id) "" else group.id
                                        if (KnowledgeIndex.setDocGroup(root, doc.id, target)) refresh++
                                    },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = doc.groupId == group.id,
                                    onCheckedChange = { checked ->
                                        val target = if (checked) group.id else ""
                                        if (KnowledgeIndex.setDocGroup(root, doc.id, target)) refresh++
                                    }
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(doc.title, fontSize = 13.sp, color = TextPrimary(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        Localization.t("ui.group.owner_prefix", ownerName(doc.groupId, groups)),
                                        fontSize = 10.sp, color = TextMuted()
                                    )
                                }
                            }
                        }
                        }
                    }
                }
            } else {
                if (memories.isEmpty()) {
                    item { Text(Localization.t("ui.group.no_memory"), fontSize = 12.sp, color = TextMuted()) }
                }
                memories.forEach { m ->
                    item(key = "mem_${m.id}") {
                        Box(Modifier.fillMaxWidth().then(furAnimateItem())) {
                        GlassCard(padding = PaddingValues(12.dp)) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        MemoryStore.setGroup(m.id, if (m.groupId == group.id) "" else group.id)
                                        refresh++
                                    },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = m.groupId == group.id,
                                    onCheckedChange = { checked ->
                                        MemoryStore.setGroup(m.id, if (checked) group.id else "")
                                        refresh++
                                    }
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(m.content, fontSize = 12.sp, color = TextPrimary(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        Localization.t("ui.group.owner_prefix", ownerName(m.groupId, groups)),
                                        fontSize = 10.sp, color = TextMuted()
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
    }
}

@Composable
private fun ConfigTab(label: String, selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            selected -> AccentSoft()
            hovered -> CardHoverColor()
            else -> CardStrongColor()
        },
        animationSpec = furSpec<Color>(Motion.QUICK_MS),
        label = "groupConfigTabBg"
    )
    Text(
        label,
        fontSize = 12.sp,
        color = if (selected) AccentColor() else TextSecondary(),
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.XS))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    )
}

private fun ownerName(groupId: String, groups: List<ConversationGroup>): String =
    if (groupId.isEmpty()) Localization.t("ui.group.owner_global")
    else groups.firstOrNull { it.id == groupId }?.name ?: groupId
