package net.xinkong.furagent.ui.pages

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.xinkong.furagent.data.currentCompactProfile
import net.xinkong.furagent.data.currentProfile
import net.xinkong.furagent.data.currentSummaryProfile
import net.xinkong.furagent.shared.config.ConfigBundle
import net.xinkong.furagent.shared.knowledge.EmbeddingConfig
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.ui.PocoEmptyState
import net.xinkong.furagent.ui.PocoPageTopBar
import java.io.File

/**
 * 知识库 / 画像 / 配置同步管理页（Android）。
 *
 * 为什么要有这个页面：这些能力之前只能通过 AI 调工具使用，
 * 用户想看一眼「我到底沉淀了什么」「向量检索开没开」都做不到。
 * 业务逻辑全部在 shared 的 KnowledgeAdmin 里，本页只负责渲染与交互，
 * 保证手机与电脑行为一致。
 */
@Composable
fun KnowledgePage(onBack: () -> Unit) {
    val context = LocalContext.current
    val root = remember { context.filesDir }
    val scope = rememberCoroutineScope()

    var tab by remember { mutableIntStateOf(0) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }

    val overview = remember(refreshKey) { KnowledgeAdmin.overview(root) }
    val tabs = listOf(net.xinkong.furagent.shared.i18n.Localization.t("ui.documents"), net.xinkong.furagent.shared.i18n.Localization.t("ui.retrieve"), net.xinkong.furagent.shared.i18n.Localization.t("ui.vector"), net.xinkong.furagent.shared.i18n.Localization.t("ui.profile"), net.xinkong.furagent.shared.i18n.Localization.t("ui.experience"), net.xinkong.furagent.shared.i18n.Localization.t("ui.governance"), net.xinkong.furagent.shared.i18n.Localization.t("ui.sync"))

    // 画像归纳沿用「压缩模型 → 摘要模型 → 主模型」的回退顺序，与 Agent 一致。
    val profileCfg = remember {
        try {
            val settings = net.xinkong.furagent.data.SettingsStore.load(
                context.getSharedPreferences("FurAgentPrefs", android.content.Context.MODE_PRIVATE)
            )
            val main = settings.currentProfile()
            val cp = settings.currentCompactProfile()
                ?: settings.currentSummaryProfile() ?: main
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

    Scaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.knowledge_base"),
                subtitle = if (status.isNotBlank()) status else overview.embeddingDesc,
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // 统计条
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
            Spacer(Modifier.height(8.dp))

            when (tab) {
                0 -> DocsTab(root, refreshKey, onStatus = { status = it }, onRefresh = { refreshKey++ })
                1 -> SearchTab(root, onStatus = { status = it })
                2 -> VectorTab(
                    root, overview, scope,
                    onStatus = { status = it }, onRefresh = { refreshKey++ }
                )
                3 -> ProfileTab(
                    root, overview, scope, profileCfg,
                    onStatus = { status = it }, onRefresh = { refreshKey++ }
                )
                4 -> PlaybookTab(
                    root, refreshKey,
                    onStatus = { status = it }, onRefresh = { refreshKey++ }
                )
                5 -> GovernanceTab(
                    root, profileCfg, refreshKey,
                    onStatus = { status = it }, onRefresh = { refreshKey++ }
                )
                else -> SyncTab(root, scope, onStatus = { status = it }, onRefresh = { refreshKey++ })
            }
        }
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

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = title, onValueChange = { title = it },
            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.document_title"), fontSize = 12.sp) },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = content, onValueChange = { content = it },
            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.body_paste_content_to_persist_long_term"), fontSize = 12.sp) },
            modifier = Modifier.fillMaxWidth().height(110.dp)
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = path, onValueChange = { path = it },
                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.or_import_a_local_text_file_path"), fontSize = 12.sp) },
                modifier = Modifier.weight(1f), singleLine = true
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                onStatus(KnowledgeAdmin.addFile(root, path, title))
                path = ""; onRefresh()
            }, enabled = path.isNotBlank()) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_file")) }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    onStatus(KnowledgeAdmin.addText(root, title, content, ""))
                    title = ""; content = ""; onRefresh()
                },
                enabled = content.isNotBlank()
            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_this_text")) }
            OutlinedButton(onClick = { onRefresh() }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.refresh")) }
        }
        Spacer(Modifier.height(10.dp))

        if (docs.isEmpty()) {
            PocoEmptyState(
                icon = net.xinkong.furagent.shared.icons.Icons.Default.Description,
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_documents_imported_yet"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.long_term_memory_and_diary_are_indexed_automatically_add_onl"),
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(docs, key = { it.id }) { d ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(d.title, fontSize = 13.sp)
                            Text(
                                "${d.chars} 字" +
                                        (if (d.tags.isNotBlank()) " · ${d.tags}" else "") +
                                        (if (d.origin.isNotBlank()) " · ${d.origin}" else ""),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(6.dp))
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

@Composable
private fun SearchTab(root: File, onStatus: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf("all") }
    var rows by remember { mutableStateOf<List<KnowledgeAdmin.SearchRow>>(emptyList()) }
    var searched by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.retrieval_query"), fontSize = 12.sp) },
                modifier = Modifier.weight(1f), singleLine = true
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                rows = KnowledgeAdmin.search(root, query, 8, scope)
                searched = true
                onStatus("检索到 ${rows.size} 条")
            }, enabled = query.isNotBlank()) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.retrieve")) }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("all" to net.xinkong.furagent.shared.i18n.Localization.t("ui.all"), "memory" to net.xinkong.furagent.shared.i18n.Localization.t("nav.memory"), "diary" to net.xinkong.furagent.shared.i18n.Localization.t("nav.diary"), "doc" to net.xinkong.furagent.shared.i18n.Localization.t("ui.documents"))
                .forEach { (k, label) ->
                    FilterChip(
                        selected = scope == k,
                        onClick = { scope = k },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
        }
        Spacer(Modifier.height(8.dp))
        if (searched && rows.isEmpty()) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_match_try_rephrasing_if_semantic_search_is_on_otherwise_t"),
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
    scope: kotlinx.coroutines.CoroutineScope,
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
            net.xinkong.furagent.shared.i18n.Localization.t("ui.when_off_only_bm25_keyword_search_is_used_when_on_each_conve") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.then_merges_and_ranks_it_with_keyword_results_falls_back_to"),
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
            label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.model_id_e_g_text_embedding_3_small_bge_m3"), fontSize = 11.sp) },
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
    overview: KnowledgeAdmin.Overview,
    scope: kotlinx.coroutines.CoroutineScope,
    cfg: net.xinkong.furagent.shared.util.OneShotConfig?,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val text = remember { KnowledgeAdmin.profileText(root) }
    val meta = remember { KnowledgeAdmin.profileMetaLine(root) }
    val sources = remember { KnowledgeAdmin.profileSources(root) }
    var showSources by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.about_you_injected_each_turn"), fontSize = 13.sp)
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
            Card(Modifier.fillMaxWidth().heightIn(max = 170.dp)) {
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
                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_profile_generated_yet_ai_will_summarize_automatically_onc") +
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.or_tap_the_button_below_to_generate_now_requires_a_compactio"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Card(Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(Modifier.padding(12.dp)) {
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
            net.xinkong.furagent.shared.i18n.Localization.t("ui.the_profile_keeps_only_long_term_stable_information_identity") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.one_off_task_details_remain_in_memories_and_diary_for_on_dem"),
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 当前项目上下文（工作记忆层）。
 *
 * 与上面「关于你」分开显示，是为了让用户能一眼分辨：
 * 哪些是长期成立的画像，哪些只是「AI 以为你现在在做的事」——
 * 后者会过期，看错了可以马上纠正，不会被当成永久结论。
 */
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
                Column(Modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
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
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onRefresh() }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.refresh")) }
            OutlinedButton(onClick = {
                onStatus(KnowledgeAdmin.promotePlaybook(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.save_as_workflow")) }
            OutlinedButton(onClick = {
                onStatus(KnowledgeAdmin.clearPlaybook(root)); onRefresh()
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.clear")) }
        }
        Spacer(Modifier.height(8.dp))
        if (rows.isEmpty()) {
            PocoEmptyState(
                icon = net.xinkong.furagent.shared.icons.Icons.Default.Description,
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_records_yet"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.after_a_few_multi_step_tasks_reusable_execution_paths_appear"),
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(rows, key = { it.id }) { r ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.padding(12.dp)) {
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
            Spacer(Modifier.height(8.dp))
            Card(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                Column(Modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
                    Text(detail, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

/**
 * 记忆治理页。
 *
 * 这里的操作全部**不改写原始记忆**：合并只是给旧条目打标记 + 禁用，
 * 随时可撤销。记忆是用户资产，系统只能把问题摆出来，不能替用户决定删什么。
 */
@Composable
private fun GovernanceTab(
    root: File,
    profileCfg: net.xinkong.furagent.shared.util.OneShotConfig?,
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
            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = {
                    net.xinkong.furagent.shared.memory.IntegrationStore.start {
                        if (profileCfg == null || !profileCfg.usable) {
                            return@start net.xinkong.furagent.shared.i18n.Localization.t("ui.no_model_configured_please_set_an_api_key_in_settings_first")
                        }
                        val result = net.xinkong.furagent.shared.memory.MemoryConsolidator.executeFull(root, profileCfg)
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
                Spacer(Modifier.width(8.dp))
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.done"), fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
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
            Column(Modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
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
        }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.rebuild_now"), fontSize = 11.sp)
        }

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
            dups.forEachIndexed { i, g ->
                Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Column(Modifier.padding(10.dp)) {
                        Text(g.preview, fontSize = 11.sp)
                        Text(
                            "保留较新的一条 · 重合度 ${(g.similarity * 100).toInt()}% · 可合并 ${g.dropIds.size} 条",
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = {
                            onStatus(KnowledgeAdmin.mergeDuplicates(root, g.keepId, g.dropIds)); onRefresh()
                        }, contentPadding = PaddingValues(0.dp)) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.merge_this_group"), fontSize = 11.sp)
                        }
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
                    }, contentPadding = PaddingValues(0.dp)) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.undo"), fontSize = 11.sp) }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.potential_conflicts_p_groups_p1", conflicts.size), fontSize = 14.sp)
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.report_only_no_action_user_changed_their_mind_and_two_things"),
            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (conflicts.isEmpty()) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_potential_conflicts_detected"), fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            conflicts.forEach { c ->
                Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Column(Modifier.padding(10.dp)) {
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
private fun SyncTab(
    root: File,
    scope: kotlinx.coroutines.CoroutineScope,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val paths = remember(context) {
        ConfigBundle.Paths(
            root = root,
            mcpFile = File(root, "mcp.json"),
            scriptsDir = try {
                net.xinkong.furagent.shared.skill.SkillStore.scriptsDir()
            } catch (_: Exception) {
                File(root, "scripts")
            },
            exportsDir = net.xinkong.furagent.tools.AndroidPaths.exportsDir(context)
        )
    }
    var refreshKey by remember { mutableIntStateOf(0) }
    val bundles = remember(refreshKey, context) { KnowledgeAdmin.bundles(root, net.xinkong.furagent.tools.AndroidPaths.exportsDir(context)) }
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
                onStatus(KnowledgeAdmin.exportBundle(paths, "android", setOf("all")))
                refreshKey++
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_config_bundle")) }
            OutlinedButton(onClick = { refreshKey++ }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_list")) }
        }
        Spacer(Modifier.height(10.dp))
        if (bundles.isEmpty()) {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.no_config_bundle_on_this_device"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LazyColumn(Modifier.weight(1f)) {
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
        if (preview.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Card(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                    Text(preview, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}
