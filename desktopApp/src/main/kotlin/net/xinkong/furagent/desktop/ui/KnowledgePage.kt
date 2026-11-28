package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import net.xinkong.furagent.desktop.core.UiRefreshBus
import androidx.compose.ui.Alignment
import net.xinkong.furagent.shared.ui.contextMenuAnchor
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSettings
import net.xinkong.furagent.shared.config.ConfigBundle
import net.xinkong.furagent.shared.knowledge.EmbeddingConfig
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.memory.MemoryConsolidator
import net.xinkong.furagent.shared.memory.IntegrationRunner
import net.xinkong.furagent.shared.memory.IntegrationStore
import net.xinkong.furagent.shared.ui.FeatureTab
import net.xinkong.furagent.shared.ui.KnowledgeNavGroupTitle
import net.xinkong.furagent.shared.ui.KnowledgeNavItem
import net.xinkong.furagent.shared.ui.KnowledgeSection
import net.xinkong.furagent.shared.ui.FurDivider
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.OneShotConfig
import java.io.File

/**
 * 知识库 / 画像 / 配置同步管理页（Desktop）。
 *
 * 与手机端共用 [KnowledgeAdmin] 的业务逻辑，只在外层骨架与尺寸上适配桌面。
 * 五个分区：资料、检索、向量、画像、同步 —— 与手机端完全一致，
 * 用户在两端看到的统计数字和操作结果也一致。
 */
@Composable
fun KnowledgePage(
    onOpenSession: (String) -> Unit = {},
    initialSection: KnowledgeSection = KnowledgeSection.DOCS
) {
    val root = remember { DesktopPaths.dataDir() }
    val scope = rememberCoroutineScope()

    // 信息架构：内容（资料/记忆/日记）是日常任务，管理（画像/向量/治理/同步）是低频运维。
    // 原 7 项平级 tab 把管理面板摆到第一屏，是「像 AI 生成的」主要来源；改为分组导航后
    // 默认落在「资料」，管理项收进侧栏下半区，用户进页面第一眼就是内容与搜索。
    var tab by rememberSaveable(inputs = arrayOf(initialSection)) {
        mutableIntStateOf(initialSection.ordinal)
    }
    var refreshKey by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var manageExpanded by rememberSaveable { mutableStateOf(!initialSection.isContent) }
    // MCP 改知识库后即时刷新
    LaunchedEffect(Unit) {
        UiRefreshBus.events.collect { if (it is UiRefreshBus.RefreshEvent.Knowledge) refreshKey++ }
    }

    // overview() 首次会全量建索引（memory.json + 最多 120 篇日记 + kb/docs），
    // 放 remember 会在 composition / UI 线程同步跑，直接卡住开页。改后台加载。
    var overview by remember { mutableStateOf(KnowledgeAdmin.EMPTY_OVERVIEW) }
    LaunchedEffect(refreshKey, root) {
        overview = withContext(Dispatchers.IO) { KnowledgeAdmin.overview(root) }
    }
    // 画像归纳沿用「压缩模型 → 摘要模型 → 主模型」的回退顺序。
    val profileCfg = remember {
        try {
            val s = DesktopSettings.load()
            val main = s.currentProfile()
            // DesktopSettings 没有 compact/summary 的扩展函数，这里按同样的回退顺序内联。
            val cp = s.profiles.firstOrNull { it.id == s.compactProfileId && it.kind != "image" }
                ?: s.profiles.firstOrNull { it.id == s.summaryProfileId && it.kind != "image" }
                ?: main
            cp?.let {
                OneShotConfig(
                    baseUrl = it.baseUrl,
                    apiKey = it.apiKey.ifBlank { main?.apiKey.orEmpty() },
                    model = it.model,
                    protocol = it.protocol,
                    maxTokens = 1600,
                    temperature = 0.2,
                    timeoutSeconds = 60
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    Row(Modifier.fillMaxSize()) {
        // 左侧导航：常驻可见的分组结构，替代原先 7 项平铺 tab。
        Column(
            Modifier
                .width(196.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .padding(horizontal = 8.dp, vertical = 12.dp)
        ) {
            KnowledgeNavGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_section_base"))
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.documents"),
                icon = Icons.Default.Description,
                selected = tab == KnowledgeSection.DOCS.ordinal,
                onClick = { tab = KnowledgeSection.DOCS.ordinal }
            )
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_section_memory"),
                icon = Icons.Default.Psychology,
                selected = tab == KnowledgeSection.MEMORY.ordinal,
                onClick = { tab = KnowledgeSection.MEMORY.ordinal }
            )
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_section_diary"),
                icon = Icons.Default.Edit,
                selected = tab == KnowledgeSection.DIARY.ordinal,
                onClick = { tab = KnowledgeSection.DIARY.ordinal }
            )

            Spacer(Modifier.height(12.dp))
            FurDivider()
            // 管理项是低频运维，默认折叠，避免与内容抢注意力。
            KnowledgeNavItem(
                label = net.xinkong.furagent.shared.i18n.Localization.t("common.settings"),
                icon = Icons.Default.Settings,
                selected = !KnowledgeSection.of(tab).isContent,
                onClick = { manageExpanded = !manageExpanded },
                trailing = {
                    Icon(
                        if (manageExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            if (manageExpanded) {
                KnowledgeNavItem(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.profile"),
                    icon = Icons.Default.Memory,
                    selected = tab == KnowledgeSection.PROFILE.ordinal,
                    onClick = { tab = KnowledgeSection.PROFILE.ordinal }
                )
                KnowledgeNavItem(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.vector"),
                    icon = Icons.Default.Storage,
                    selected = tab == KnowledgeSection.VECTOR.ordinal,
                    onClick = { tab = KnowledgeSection.VECTOR.ordinal }
                )
                KnowledgeNavItem(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.governance"),
                    icon = Icons.Default.Build,
                    selected = tab == KnowledgeSection.GOVERNANCE.ordinal,
                    onClick = { tab = KnowledgeSection.GOVERNANCE.ordinal }
                )
                KnowledgeNavItem(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.sync"),
                    icon = Icons.Default.Loop,
                    selected = tab == KnowledgeSection.SYNC.ordinal,
                    onClick = { tab = KnowledgeSection.SYNC.ordinal }
                )
            }

            Spacer(Modifier.weight(1f))
            // 概览收敛为一行弱信息，不再占标题下方的黄金位置。
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.n_chunks_mem_diary_kb_vec_dims_mode",
                    overview.chunks, overview.memory, overview.diary, overview.kb, overview.vectors,
                    if (overview.dims > 0) net.xinkong.furagent.shared.i18n.Localization.t("ui.dims_suffix", overview.dims) else "",
                    if (overview.mode == "hybrid") net.xinkong.furagent.shared.i18n.Localization.t("ui.mode_hybrid") else "BM25"),
                fontSize = 10.sp,
                lineHeight = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }

        Column(Modifier.weight(1f).fillMaxHeight()) {
            // 记忆/日记页自带标题栏；其余分区共用知识库标题。
            if (KnowledgeSection.of(tab).isContent && tab != KnowledgeSection.MEMORY.ordinal && tab != KnowledgeSection.DIARY.ordinal) {
                PageTitleBar(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.knowledge_base"),
                    subtitle = status.ifBlank { overview.embeddingDesc }
                )
            }
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(
                        horizontal = net.xinkong.furagent.shared.ui.Spacing.PAGE_H,
                        vertical = net.xinkong.furagent.shared.ui.Spacing.PAGE_V
                    )
            ) {
                val reduceMotion = net.xinkong.furagent.shared.ui.LocalReducedMotion.current
                val tabFadeMs = net.xinkong.furagent.shared.ui.Motion.duration(
                    net.xinkong.furagent.shared.ui.Motion.NORMAL_MS, reduceMotion
                )
                AnimatedContent(
                    targetState = tab,
                    transitionSpec = { fadeIn(tween(tabFadeMs)) togetherWith fadeOut(tween(tabFadeMs)) },
                    label = "knowledgeSection"
                ) { activeTab ->
                    when (activeTab) {
                        KnowledgeSection.DOCS.ordinal -> DocsTab(root, refreshKey, { status = it }) { refreshKey++ }
                        KnowledgeSection.MEMORY.ordinal -> MemoryPage(onOpenSession = onOpenSession)
                        KnowledgeSection.DIARY.ordinal -> DiaryPage()
                        KnowledgeSection.PROFILE.ordinal -> ProfileTab(root, scope, profileCfg, { status = it }) { refreshKey++ }
                        KnowledgeSection.VECTOR.ordinal -> VectorTab(root, overview, scope, { status = it }) { refreshKey++ }
                        KnowledgeSection.GOVERNANCE.ordinal -> GovernanceTab(root, profileCfg, refreshKey, { status = it }) { refreshKey++ }
                        else -> SyncTab(root, scope, { status = it }) { refreshKey++ }
                    }
                }
            }
        }
    }
}

/** 记忆治理：AI 一键整合 / 地图 / 可逆合并 / 矛盾报告。 */
@Composable
private fun GovernanceTab(
    root: File,
    profileCfg: OneShotConfig?,
    refreshKey: Int,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val consolidation by net.xinkong.furagent.shared.memory.IntegrationStore.state.collectAsState()
    val consolidating = consolidation.running
    val consolidateReport = consolidation.report
    val lastRevision = remember { mutableLongStateOf(consolidation.revision) }
    LaunchedEffect(consolidation.revision) {
        if (consolidation.revision > lastRevision.longValue) {
            lastRevision.longValue = consolidation.revision
            onRefresh()
        }
    }

    // 治理 6 项各自全量解析 memory.json，且位于 AnimatedContent 内——切走再切回
    // remember 全部重算。改为 state + 单个后台 LaunchedEffect：UI 线程零阻塞、切 tab 不重算。
    var digest by remember { mutableStateOf("") }
    var digestMeta by remember { mutableStateOf("") }
    var dups by remember { mutableStateOf(emptyList<net.xinkong.furagent.shared.memory.MemoryHub.DuplicateGroup>()) }
    var conflicts by remember { mutableStateOf(emptyList<net.xinkong.furagent.shared.memory.MemoryHub.Conflict>()) }
    var merged by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var audit by remember { mutableStateOf("") }
    LaunchedEffect(refreshKey, root) {
        withContext(Dispatchers.IO) {
            digest = KnowledgeAdmin.memoryDigestText(root)
            digestMeta = KnowledgeAdmin.memoryDigestMeta(root)
            dups = KnowledgeAdmin.duplicateGroups(root)
            conflicts = KnowledgeAdmin.conflictGroups(root)
            merged = KnowledgeAdmin.mergedEntries(root)
            audit = KnowledgeAdmin.governanceAudit(root)
        }
    }

    ScrollableColumn(Modifier.fillMaxSize()) {
        // ===== AI 智能整合：范围 / 进度 / 逐条 diff / 回档（固定激进档） =====
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_one_click_integration"), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_reviews_all_memories_one_by_one_removes_invalid_outdated"),
            fontSize = 10.sp, color = TextSecondary()
        )
        Spacer(Modifier.height(4.dp))

        var optMemory by remember { mutableStateOf(true) }
        var optKnowledge by remember { mutableStateOf(true) }
        var optProfile by remember { mutableStateOf(true) }

        // 范围复选
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = optMemory, onCheckedChange = { optMemory = it }, enabled = !consolidating)
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.memory"), fontSize = 11.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = optKnowledge, onCheckedChange = { optKnowledge = it }, enabled = !consolidating)
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.knowledge"), fontSize = 11.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = optProfile, onCheckedChange = { optProfile = it }, enabled = !consolidating)
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.profile"), fontSize = 11.sp)
            }
        }
        Spacer(Modifier.height(4.dp))

        fun launch() {
            val opts = IntegrationRunner.Options(
                memory = optMemory, knowledge = optKnowledge, profile = optProfile,
            )
            IntegrationStore.start { phaseCb, progressCb ->
                IntegrationRunner.run(root, profileCfg, opts, phaseCb, progressCb)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { launch() }, enabled = !consolidating) {
                Text(if (consolidating) net.xinkong.furagent.shared.i18n.Localization.t("ui.consolidating") else if (consolidateReport.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.start_consolidation") else net.xinkong.furagent.shared.i18n.Localization.t("ui.reconsolidate"), fontSize = 11.sp)
            }
            if (consolidation.backupPath.isNotBlank() && !consolidating) {
                TextButton(onClick = { onStatus(IntegrationStore.undoLastBackup(root)); onRefresh() }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.one_click_rollback"), fontSize = 11.sp)
                }
            }
            if (consolidateReport.isNotBlank() && !consolidating) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.done"), fontSize = 11.sp, color = AccentColor())
            }
        }
        // 进度条
        if (consolidating && consolidation.total > 0) {
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(progress = { consolidation.progress }, modifier = Modifier.fillMaxWidth())
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.stage", consolidation.phase, consolidation.done, consolidation.total),
                fontSize = 10.sp, color = TextSecondary())
        }
        // 报告 + 逐条 diff
        if (consolidateReport.isNotBlank()) {
            Card(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                ScrollableColumn(Modifier.padding(10.dp)) {
                    Text(consolidateReport, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    if (consolidation.decisions.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.memory_diff_title"), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        consolidation.decisions.filter { it.action != MemoryConsolidator.Action.KEEP }.forEach { d ->
                            val tag = if (d.action == MemoryConsolidator.Action.DISCARD) net.xinkong.furagent.shared.i18n.Localization.t("ui.discard") else net.xinkong.furagent.shared.i18n.Localization.t("ui.rewrite")
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.diff_line", tag, d.original.take(70)), fontSize = 10.sp, color = TextSecondary())
                            if (d.rewritten.isNotBlank()) Text("    → ${d.rewritten.take(70)}", fontSize = 10.sp)
                            if (d.reason.isNotBlank()) Text("    理由：${d.reason.take(50)}", fontSize = 10.sp, color = TextSecondary())
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.memory_map"), fontSize = 14.sp)
        Text(digestMeta, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Card(Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
            ScrollableColumn(Modifier.padding(12.dp)) {
                Text(
                    digest.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.none_yet_the_system_rebuilds_automatically_after_5_new_memor") },
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
            onStatus(KnowledgeAdmin.rebuildDigest(root)); onRefresh()
        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.rebuild_now"), fontSize = 11.sp) }

        Spacer(Modifier.height(14.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.duplicate_memories_p_groups_p1", dups.size), fontSize = 14.sp)
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.merging_only_disables_old_entries_and_tags_the_source_origin"),
            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (dups.isEmpty()) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_highly_overlapping_memories_detected"), fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            dups.forEach { g ->
                Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(g.preview, fontSize = 11.sp)
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_dup_merge_hint", (g.similarity * 100).toInt(), g.dropIds.size),
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = {
                            onStatus(KnowledgeAdmin.mergeDuplicates(root, g.keepId, g.dropIds)); onRefresh()
                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.merge_this_group"), fontSize = 11.sp) }
                    }
                }
            }
        }

        if (merged.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.merged_can_undo"), fontSize = 13.sp)
            merged.forEach { (id, preview) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(preview, fontSize = 10.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        onStatus(KnowledgeAdmin.unmerge(root, id)); onRefresh()
                    }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.undo"), fontSize = 11.sp) }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.potential_conflicts_p_groups_p1", conflicts.size), fontSize = 14.sp)
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.report_only_no_action_please_verify_yourself_the_system_will"),
            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (conflicts.isEmpty()) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_potential_conflicts_detected"), fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            conflicts.forEach { c ->
                Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.older") + c.aText, fontSize = 10.sp)
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.newer") + c.bText, fontSize = 10.sp)
                        Text(c.reason, fontSize = 9.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.health_report"), fontSize = 14.sp)
        Text(audit, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun DocsTab(
    root: File,
    refreshKey: Int,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val docs = remember(refreshKey) { KnowledgeAdmin.docs(root) }
    var query by remember { mutableStateOf("") }
    var composing by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var openingDocId by remember { mutableStateOf<String?>(null) }

    // 知识库的主任务是「找到并管理资料」，不是填表。新建收进按需展开的行内卡片，
    // 顶部常驻搜索 + 新建入口；删除收敛到右键菜单，列表行保持干净。
    val visible = remember(docs, query) {
        if (query.isBlank()) docs else docs.filter {
            it.title.contains(query, true) || it.tags.contains(query, true) || it.origin.contains(query, true)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.search"), fontSize = 12.sp) },
                leadingIcon = { Icon(Icons.Default.Search, null, modifier = Modifier.size(16.dp)) },
                modifier = Modifier.weight(1f), singleLine = true
            )
            Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { composing = !composing }) {
                Icon(if (composing) Icons.Default.Close else Icons.Default.Add, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_text"), fontSize = 12.sp)
            }
        }

        if (composing) {
            Spacer(Modifier.height(10.dp))
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ContainerRadius)
            ) {
                Column(Modifier.padding(12.dp)) {
                    OutlinedTextField(
                        value = title, onValueChange = { title = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.document_title"), fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth(), singleLine = true
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = content, onValueChange = { content = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.body"), fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth().height(120.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = path, onValueChange = { path = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.local_text_file_path"), fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth(), singleLine = true
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), 
                            onClick = {
                                val msg = if (path.isNotBlank()) KnowledgeAdmin.addFile(root, path, title)
                                else KnowledgeAdmin.addText(root, title, content, "")
                                onStatus(msg)
                                title = ""; content = ""; path = ""
                                composing = false
                                onRefresh()
                            },
                            enabled = content.isNotBlank() || path.isNotBlank()
                        ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_text"), fontSize = 12.sp) }
                        OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { composing = false }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        if (visible.isEmpty()) {
            net.xinkong.furagent.shared.ui.FurEmptyState(
                icon = Icons.Default.Description,
                title = if (query.isBlank())
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_documents_imported_yet")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.no_matches_2"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.long_term_memory_and_diary_are_indexed_automatically_add_onl"),
                modifier = Modifier.weight(1f)
            )
        } else {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_search_result_n", visible.size),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            ScrollableLazyColumn(Modifier.fillMaxSize()) {
                items(visible, key = { it.id }) { d ->
                    val menu = rememberContextMenuState()
                    Box {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .clip(RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ItemRadius))
                                .then(menu.rightClick(d.id)),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Description, null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(d.title, fontSize = 13.sp, maxLines = 1)
                                Text(
                                    "${d.chars}${net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.unit_char")}" +
                                            (if (d.tags.isNotBlank()) " · ${d.tags}" else "") +
                                            (if (d.origin.isNotBlank()) " · ${d.origin}" else ""),
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                            Box(menu.anchor()) {
                                IconButton(onClick = { menu.openAtAnchor() }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Default.MoreVert, null, modifier = Modifier.size(16.dp))
                                }
                                CompactContextMenu(expanded = menu.expanded, onDismiss = { menu.dismiss() }, offset = menu.position.offset) {
                                    Item(
                                        label = net.xinkong.furagent.shared.i18n.Localization.t("ui.open"),
                                        icon = Icons.Default.Description,
                                        onClick = {
                                            menu.dismiss()
                                            openingDocId = d.id
                                        }
                                    )
                                    Item(
                                        label = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                                        icon = Icons.Default.Delete,
                                        danger = true,
                                        onClick = {
                                            menu.dismiss()
                                            onStatus(KnowledgeAdmin.remove(root, d.id))
                                            onRefresh()
                                        }
                                    )
                                }
                            }
                        }
                    }
                    FurDivider()
                }
            }
        }

        // 资料详情查看器：查看器属于允许模态的四类之一，禁止点遮罩关闭避免误触。
        openingDocId?.let { id ->
            val full = remember(id) { KnowledgeIndex.readDocs(root).firstOrNull { it.id == id } }
            if (full != null) {
                GlassDialog(
                    title = full.title,
                    onDismiss = { openingDocId = null },
                    width = 640.dp,
                    dismissOnOutside = false,
                    content = {
                        ScrollableColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                            Text(
                                full.text,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    actions = {
                        OutlinedButton(shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { openingDocId = null }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("common.close"))
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun VectorTab(
    root: File,
    overview: KnowledgeAdmin.Overview,
    scope: CoroutineScope,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val cur = remember { KnowledgeAdmin.embeddingConfig(root) }
    var enabled by remember { mutableStateOf(cur.enabled) }
    var baseUrl by remember { mutableStateOf(cur.baseUrl) }
    var model by remember { mutableStateOf(cur.model) }
    var apiKey by remember { mutableStateOf(cur.apiKey) }
    var protocol by remember { mutableStateOf(cur.protocol) }

    ScrollableColumn(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = enabled, onCheckedChange = { enabled = it })
            Spacer(Modifier.width(8.dp))
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.enable_vector_search_semantic_recall"), fontSize = 13.sp)
        }
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.when_off_only_bm25_keyword_search_is_used_when_on_each_round") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.falls_back_to_bm25_if_the_service_is_unreachable_with_no_imp"),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = baseUrl, onValueChange = { baseUrl = it },
            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.endpoint_openai_v1_ollama_http_127_0_0_1_11434"), fontSize = 11.sp) },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = model, onValueChange = { model = it },
            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.model_id_text_embedding_3_small_bge_m3_nomic_embed_text"), fontSize = 11.sp) },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = apiKey, onValueChange = { apiKey = it },
            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.api_key_leave_blank_for_local_ollama_obfuscated_on_disk"), fontSize = 11.sp) },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("openai" to net.xinkong.furagent.shared.i18n.Localization.t("ui.openai_compatible"), "ollama" to "Ollama").forEach { (k, label) ->
                FeatureTab(
                    label = label,
                    selected = protocol == k,
                    accent = MaterialTheme.colorScheme.primary,
                    unselectedBorder = MaterialTheme.colorScheme.outline,
                    unselectedText = MaterialTheme.colorScheme.onSurfaceVariant
                ) { protocol = k }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                onStatus(
                    KnowledgeAdmin.saveEmbedding(
                        root,
                        EmbeddingConfig(
                            enabled = enabled, baseUrl = baseUrl, model = model,
                            apiKey = apiKey, protocol = protocol
                        )
                    )
                )
                onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save")) }
            OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                scope.launch { onStatus(KnowledgeAdmin.testEmbedding(root)) }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.test_connection")) }
            OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                onStatus(KnowledgeAdmin.rebuildVectors(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.rebuild_index")) }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_vector_cached", overview.embeddingDesc, overview.vectors,
                    if (overview.dims > 0) net.xinkong.furagent.shared.i18n.Localization.t("ui.dims_suffix", overview.dims) else ""),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ProfileTab(
    root: File,
    scope: CoroutineScope,
    cfg: OneShotConfig?,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val text = remember { KnowledgeAdmin.profileText(root) }
    val meta = remember { KnowledgeAdmin.profileMetaLine(root) }
    val sources = remember { KnowledgeAdmin.profileSources(root) }
    var showSources by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.about_you_injected_into_system_prompt_each_turn"), fontSize = 13.sp)
        Text(meta, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (sources.isNotEmpty()) {
            TextButton(
                onClick = { showSources = !showSources },
                contentPadding = PaddingValues(0.dp)
            ) {
                Text(
                    if (showSources) net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_sources_toggle", net.xinkong.furagent.shared.i18n.Localization.t("common.collapse"), sources.size)
                    else net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_sources_toggle", net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"), sources.size),
                    fontSize = 11.sp
                )
            }
        }
        if (showSources) {
            Card(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                ScrollableColumn(Modifier.padding(10.dp)) {
                    sources.forEach { line ->
                        Text(
                            "· $line",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        Spacer(Modifier.height(8.dp))
        if (text.isBlank()) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_profile_generated_yet_it_summarizes_automatically_once_en"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Card(Modifier.fillMaxWidth().weight(1f)) {
                ScrollableLazyColumn(Modifier.padding(14.dp)) {
                    item { Text(text, fontSize = 12.sp, fontFamily = FontFamily.Default) }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        ProjectProfileBlock(root)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                scope.launch {
                    onStatus(KnowledgeAdmin.refreshProfile(root, cfg, true))
                    onRefresh()
                }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.re_summarize_now")) }
            OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                onStatus(KnowledgeAdmin.clearProfile(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_profile")) }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.the_profile_keeps_only_long_term_stable_information_identity_2") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.one_off_task_details_remain_in_memories_and_diary_for_on_dem"),
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 当前项目上下文（工作记忆层），与「关于你」分开显示，便于分辨长期结论与临时上下文。 */
@Composable
private fun ProjectProfileBlock(root: File) {
    val text = remember { KnowledgeAdmin.projectProfileText(root) }
    val meta = remember { KnowledgeAdmin.projectProfileMetaLine(root) }
    var expanded by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.current_project_temporary_context"), fontSize = 13.sp, modifier = Modifier.weight(1f))
            TextButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(0.dp)
            ) { Text(if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"), fontSize = 11.sp) }
        }
        Text(meta, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            Card(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                ScrollableColumn(Modifier.padding(12.dp)) {
                    Text(
                        text.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.none_yet_write_a_few_memories_starting_with_project_or_log_y") },
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun SyncTab(
    root: File,
    scope: CoroutineScope,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val paths = remember {
        ConfigBundle.Paths(
            root = DesktopPaths.rootDir(),
            mcpFile = File(DesktopPaths.configDir(), "mcp.json"),
            scriptsDir = DesktopPaths.scriptsDir(),
            dataDir = DesktopPaths.dataDir()
        )
    }
    var refreshKey by remember { mutableIntStateOf(0) }
    val bundles = remember(refreshKey) { KnowledgeAdmin.bundles(DesktopPaths.rootDir()) }
    var preview by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize()) {
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.package_memories_diary_documents_scripts_mcp_config_into_a_j") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.the_bundle_may_contain_mcp_credentials_plaintext_transfer_on"),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                onStatus(KnowledgeAdmin.exportBundle(paths, "desktop", setOf("all")))
                refreshKey++
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_config_bundle")) }
            OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { refreshKey++ }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_list")) }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f)) {
                if (bundles.isEmpty()) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_config_bundle_on_this_device"), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    ScrollableLazyColumn(Modifier.fillMaxSize()) {
                        items(bundles, key = { it.path }) { b ->
                            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(b.name, fontSize = 12.sp)
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.p_bytes_p1", b.bytes), fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(Modifier.height(6.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        TextButton(onClick = {
                                            preview = KnowledgeAdmin.previewBundle(b.path)
                                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.preview"), fontSize = 12.sp) }
                                        TextButton(onClick = {
                                            preview = KnowledgeAdmin.importBundle(paths, b.path, false)
                                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.preview_import"), fontSize = 12.sp) }
                                        TextButton(onClick = {
                                            preview = KnowledgeAdmin.importBundle(paths, b.path, true)
                                            refreshKey++
                                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_import"), fontSize = 12.sp) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                if (preview.isNotBlank()) {
                    Card(Modifier.fillMaxWidth().fillMaxHeight()) {
                        ScrollableColumn(Modifier.padding(12.dp)) {
                            Text(preview, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}
