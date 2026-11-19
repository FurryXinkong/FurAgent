package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import net.xinkong.furagent.desktop.core.UiRefreshBus
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSettings
import net.xinkong.furagent.shared.config.ConfigBundle
import net.xinkong.furagent.shared.knowledge.EmbeddingConfig
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.shared.memory.MemoryConsolidator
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
fun KnowledgePage() {
    val root = remember { DesktopPaths.dataDir() }
    val scope = rememberCoroutineScope()

    var tab by remember { mutableIntStateOf(0) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    // MCP 改知识库后即时刷新
    LaunchedEffect(Unit) {
        UiRefreshBus.events.collect { if (it is UiRefreshBus.RefreshEvent.Knowledge) refreshKey++ }
    }

    val overview = remember(refreshKey) { KnowledgeAdmin.overview(root) }
    val tabs = listOf(net.xinkong.furagent.shared.i18n.Localization.t("ui.documents"), net.xinkong.furagent.shared.i18n.Localization.t("ui.retrieve"), net.xinkong.furagent.shared.i18n.Localization.t("ui.vector"), net.xinkong.furagent.shared.i18n.Localization.t("ui.profile"), net.xinkong.furagent.shared.i18n.Localization.t("ui.experience"), net.xinkong.furagent.shared.i18n.Localization.t("ui.governance"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sync"))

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
                net.xinkong.furagent.shared.util.OneShotConfig(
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

    Column(Modifier.fillMaxSize()) {
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.knowledge_base"),
            subtitle = if (status.isNotBlank()) status else overview.embeddingDesc
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 12.dp)) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.n_chunks_mem_diary_kb_vec_dims_mode",
                    overview.chunks, overview.memory, overview.diary, overview.kb, overview.vectors,
                    if (overview.dims > 0) net.xinkong.furagent.shared.i18n.Localization.t("ui.dims_suffix", overview.dims) else "",
                    if (overview.mode == "hybrid") net.xinkong.furagent.shared.i18n.Localization.t("ui.mode_hybrid") else "BM25"),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                tabs.forEachIndexed { i, label ->
                    FilterChip(
                        selected = tab == i,
                        onClick = { tab = i },
                        label = { Text(label, fontSize = 12.sp) }
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            when (tab) {
                0 -> DocsTab(root, refreshKey, { status = it }) { refreshKey++ }
                1 -> SearchTab(root) { status = it }
                2 -> VectorTab(root, overview, scope, { status = it }) { refreshKey++ }
                3 -> ProfileTab(root, scope, profileCfg, { status = it }) { refreshKey++ }
                4 -> PlaybookTab(root, refreshKey, { status = it }) { refreshKey++ }
                5 -> GovernanceTab(root, profileCfg, refreshKey, { status = it }) { refreshKey++ }
                else -> SyncTab(root, scope, { status = it }) { refreshKey++ }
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

    val digest = remember(refreshKey) { KnowledgeAdmin.memoryDigestText(root) }
    val digestMeta = remember(refreshKey) { KnowledgeAdmin.memoryDigestMeta(root) }
    val dups = remember(refreshKey) { KnowledgeAdmin.duplicateGroups(root) }
    val conflicts = remember(refreshKey) { KnowledgeAdmin.conflictGroups(root) }
    val merged = remember(refreshKey) { KnowledgeAdmin.mergedEntries(root) }
    val audit = remember(refreshKey) { KnowledgeAdmin.governanceAudit(root) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // ===== AI 一键整合：清理无效 + 去重 + 消歧 + 重建画像 =====
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_one_click_integration"), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_reviews_all_memories_one_by_one_removes_invalid_outdated"),
            fontSize = 10.sp, color = TextSecondary()
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    net.xinkong.furagent.shared.memory.IntegrationStore.start {
                        if (profileCfg == null || !profileCfg.usable) {
                            return@start net.xinkong.furagent.shared.i18n.Localization.t("ui.no_model_configured_please_set_an_api_key_in_settings_first")
                        }
                        val result = MemoryConsolidator.executeFull(root, profileCfg)
                        var text = result.detail
                        if (result.ok) {
                            val extra = KnowledgeAdmin.integrateDocsAndExperience(root)
                            text += "\n\n" + net.xinkong.furagent.shared.i18n.Localization.t(
                                "ui.integration_docs", extra.docsBefore, extra.docsMerged
                            )
                            text += "\n" + net.xinkong.furagent.shared.i18n.Localization.t(
                                "ui.integration_experience", extra.experienceBefore, extra.experiencesAdded
                            )
                            text += "\n\n" + net.xinkong.furagent.shared.i18n.Localization.t("ui.integration_rebuilding_profile") +
                                    "\n" + KnowledgeAdmin.refreshProfile(root, profileCfg, force = true)
                            if (extra.backupPath.isNotBlank()) {
                                text += "\n" + net.xinkong.furagent.shared.i18n.Localization.t(
                                    "ui.integration_backup", extra.backupPath
                                )
                            }
                        }
                        if (result.backupPath.isNotBlank()) text += "\n" +
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.integration_backup", result.backupPath)
                        text
                    }
                },
                enabled = !consolidating
            ) { Text(if (consolidating) net.xinkong.furagent.shared.i18n.Localization.t("ui.consolidating") else if (consolidateReport.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.start_consolidation") else net.xinkong.furagent.shared.i18n.Localization.t("ui.re_consolidate"), fontSize = 11.sp) }
            if (consolidateReport.isNotBlank() && !consolidating) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.done"), fontSize = 11.sp, color = AccentColor())
            }
        }
        if (consolidateReport.isNotBlank()) {
            Card(Modifier.fillMaxWidth().heightIn(max = 160.dp)) {
                Column(Modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
                    Text(consolidateReport, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.memory_map"), fontSize = 14.sp)
        Text(digestMeta, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Card(Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                Text(
                    if (digest.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.none_yet_the_system_rebuilds_automatically_after_5_new_memor")
                    else digest,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        OutlinedButton(onClick = {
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
                            "保留较新的一条 · 重合度 ${(g.similarity * 100).toInt()}% · 可合并 ${g.dropIds.size} 条",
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
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.width(340.dp)) {
            OutlinedTextField(
                value = title, onValueChange = { title = it },
                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.document_title"), fontSize = 11.sp) },
                modifier = Modifier.fillMaxWidth(), singleLine = true
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = content, onValueChange = { content = it },
                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.body"), fontSize = 11.sp) },
                modifier = Modifier.fillMaxWidth().height(160.dp)
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = path, onValueChange = { path = it },
                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.local_text_file_path"), fontSize = 11.sp) },
                modifier = Modifier.fillMaxWidth(), singleLine = true
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        onStatus(KnowledgeAdmin.addText(root, title, content, ""))
                        title = ""; content = ""; onRefresh()
                    },
                    enabled = content.isNotBlank()
                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_text")) }
                OutlinedButton(
                    onClick = {
                        onStatus(KnowledgeAdmin.addFile(root, path, title))
                        path = ""; onRefresh()
                    },
                    enabled = path.isNotBlank()
                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_file")) }
            }
        }
        Column(Modifier.weight(1f)) {
            if (docs.isEmpty()) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_documents_imported_yet_long_term_memory_and_diary_are_ind"),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(docs, key = { it.id }) { d ->
                        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(d.title, fontSize = 13.sp)
                                    Text(
                                        "${d.chars} 字" +
                                                (if (d.tags.isNotBlank()) " · ${d.tags}" else "") +
                                                (if (d.origin.isNotBlank()) " · ${d.origin}" else ""),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = {
                                    onStatus(KnowledgeAdmin.remove(root, d.id)); onRefresh()
                                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), fontSize = 12.sp) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchTab(root: File, onStatus: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var scopeKey by remember { mutableStateOf("all") }
    var rows by remember { mutableStateOf<List<KnowledgeAdmin.SearchRow>>(emptyList()) }
    var searched by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.retrieval_query"), fontSize = 11.sp) },
                modifier = Modifier.weight(1f), singleLine = true
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    rows = KnowledgeAdmin.search(root, query, 8, scopeKey)
                    searched = true
                    onStatus("检索到 ${rows.size} 条")
                },
                enabled = query.isNotBlank()
            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.retrieve")) }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("all" to net.xinkong.furagent.shared.i18n.Localization.t("ui.all"), "memory" to net.xinkong.furagent.shared.i18n.Localization.t("nav.memory"), "diary" to net.xinkong.furagent.shared.i18n.Localization.t("nav.diary"), "doc" to net.xinkong.furagent.shared.i18n.Localization.t("ui.documents"))
                .forEach { (k, label) ->
                    FilterChip(
                        selected = scopeKey == k,
                        onClick = { scopeKey = k },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
        }
        Spacer(Modifier.height(8.dp))
        if (searched && rows.isEmpty()) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_match_try_rephrasing_if_semantic_search_is_on_otherwise_t_2"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(rows) { r ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${r.title}  · ${r.scope}", fontSize = 13.sp)
                        Text(
                            "${when (r.source) {
                                "vector" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.semantic")
                                "hybrid" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.keyword_semantic")
                                else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.keyword")
                            }} ${"%.2f".format(r.score)}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(r.snippet, fontSize = 11.sp)
                    }
                }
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

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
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
                FilterChip(
                    selected = protocol == k,
                    onClick = { protocol = k },
                    label = { Text(label, fontSize = 11.sp) }
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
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
            OutlinedButton(onClick = {
                scope.launch { onStatus(KnowledgeAdmin.testEmbedding(root)) }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.test_connection")) }
            OutlinedButton(onClick = {
                onStatus(KnowledgeAdmin.rebuildVectors(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.rebuild_index")) }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            "当前：${overview.embeddingDesc}\n已缓存向量 ${overview.vectors} 条" +
                    (if (overview.dims > 0) "（${overview.dims} 维）" else ""),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ProfileTab(
    root: File,
    scope: CoroutineScope,
    cfg: net.xinkong.furagent.shared.util.OneShotConfig?,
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
                    if (showSources) "收起归纳依据（${sources.size} 项）"
                    else "查看归纳依据（${sources.size} 项）",
                    fontSize = 11.sp
                )
            }
        }
        if (showSources) {
            Card(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                Column(Modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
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
                LazyColumn(Modifier.padding(14.dp)) {
                    item { Text(text, fontSize = 12.sp, fontFamily = FontFamily.Default) }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        ProjectProfileBlock(root)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                scope.launch {
                    onStatus(KnowledgeAdmin.refreshProfile(root, cfg, true))
                    onRefresh()
                }
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.re_summarize_now")) }
            OutlinedButton(onClick = {
                onStatus(KnowledgeAdmin.clearProfile(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_profile")) }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.the_profile_keeps_only_long_term_stable_information_identity_2") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.one_off_task_details_remain_in_memories_and_diary_for_on_dem_2"),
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
                Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        if (text.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.none_yet_write_a_few_memories_starting_with_project_or_log_y")
                        else text,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybookTab(
    root: File,
    refreshKey: Int,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val rows = remember(refreshKey) { KnowledgeAdmin.playbookEntries(root) }
    var detail by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize()) {
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.after_each_task_the_agent_records_the_execution_sequence_inc") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.the_closest_one_is_injected_into_the_prompt_as_a_reference_t"),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onRefresh() }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.refresh")) }
            OutlinedButton(onClick = {
                onStatus(KnowledgeAdmin.promotePlaybook(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.save_as_workflow")) }
            OutlinedButton(onClick = {
                onStatus(KnowledgeAdmin.clearPlaybook(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.clear")) }
        }
        Spacer(Modifier.height(10.dp))
        if (rows.isEmpty()) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_records_yet_after_a_few_multi_step_tasks_reusable_executi"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(rows, key = { it.id }) { r ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.padding(14.dp)) {
                            Text(r.intent, fontSize = 13.sp)
                            Text(
                                "${r.steps} 步 · ${r.turns} 轮" +
                                        (if (r.failures > 0) " · 失败 ${r.failures} 次" else net.xinkong.furagent.shared.i18n.Localization.t("ui.passed_on_first_try")) +
                                        (if (r.successes > 1) " · 连续 ${r.successes} 次" else ""),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (r.stable) {
                                Text(
                                    if (r.promoted) net.xinkong.furagent.shared.i18n.Localization.t("ui.solidified_into_a_workflow") else net.xinkong.furagent.shared.i18n.Localization.t("ui.stable_enough_to_solidify_into_a_workflow"),
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TextButton(onClick = {
                                    detail = KnowledgeAdmin.playbookDetail(root, r.id)
                                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.view_steps"), fontSize = 12.sp) }
                                TextButton(onClick = {
                                    onStatus(KnowledgeAdmin.removePlaybook(root, r.id)); onRefresh()
                                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), fontSize = 12.sp) }
                            }
                        }
                    }
                }
            }
        }
        if (detail.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Card(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                    Text(detail, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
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
            Button(onClick = {
                onStatus(KnowledgeAdmin.exportBundle(paths, "desktop", setOf("all")))
                refreshKey++
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_config_bundle")) }
            OutlinedButton(onClick = { refreshKey++ }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_list")) }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f)) {
                if (bundles.isEmpty()) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_config_bundle_on_this_device"), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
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
                        Column(
                            Modifier.padding(12.dp).verticalScroll(rememberScrollState())
                        ) {
                            Text(preview, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}
