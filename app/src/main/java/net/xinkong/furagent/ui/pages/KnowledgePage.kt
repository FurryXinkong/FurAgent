package net.xinkong.furagent.ui.pages

import net.xinkong.furagent.data.appPrefs
import net.xinkong.furagent.ui.Button
import net.xinkong.furagent.ui.OutlinedButton

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import net.xinkong.furagent.data.currentCompactProfile
import net.xinkong.furagent.data.currentProfile
import net.xinkong.furagent.data.currentSummaryProfile
import net.xinkong.furagent.shared.config.ConfigBundle
import net.xinkong.furagent.shared.knowledge.EmbeddingConfig
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.shared.ui.FeatureTab
import net.xinkong.furagent.shared.ui.KnowledgeSection
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.ui.PocoAlertDialog
import net.xinkong.furagent.ui.PocoEmptyState
import net.xinkong.furagent.ui.PocoPageTopBar
import net.xinkong.furagent.ui.glassPageBg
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
fun KnowledgePage(
    onBack: () -> Unit,
    initialSection: KnowledgeSection = KnowledgeSection.DOCS
) {
    val context = LocalContext.current
    val root = remember { context.filesDir }
    val scope = rememberCoroutineScope()

    // 信息架构与桌面一致：内容（资料/记忆/日记）在前，管理（画像/向量/治理/同步）收进设置。
    var tab by rememberSaveable(inputs = arrayOf(initialSection)) {
        mutableIntStateOf(initialSection.ordinal)
    }
    var manageExpanded by rememberSaveable { mutableStateOf(!initialSection.isContent) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }

    // overview() 首次会全量建索引（memory.json + 最多 120 篇日记 + kb/docs），
    // 放 remember 会在 composition / UI 线程同步跑，直接卡住开页。改后台加载。
    var overview by remember { mutableStateOf(KnowledgeAdmin.EMPTY_OVERVIEW) }
    LaunchedEffect(refreshKey, root) {
        overview = withContext(Dispatchers.IO) { KnowledgeAdmin.overview(root) }
    }
    // 画像归纳沿用「压缩模型 → 摘要模型 → 主模型」的回退顺序，与 Agent 一致。
    val profileCfg = remember {
        try {
            val settings = net.xinkong.furagent.data.SettingsStore.load(
                context.appPrefs()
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
        // 不透明页面背景：默认 background 深色近黑，会与外层 surface 形成黑边。
        containerColor = glassPageBg(),
        // 记忆/日记两个 tab 自带 PocoPageTopBar，这里只在前 5 个知识库 tab 显示壳标题，避免双标题。
        topBar = {
            if (KnowledgeSection.of(tab).isContent && tab != KnowledgeSection.MEMORY.ordinal && tab != KnowledgeSection.DIARY.ordinal) {
                PocoPageTopBar(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.knowledge_base"),
                    subtitle = status.ifBlank { overview.embeddingDesc },
                    onBack = onBack
                )
            }
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // 内容型分区用主导航，管理型分区通过「设置」就地展开，避免 7 项平铺挤满手机宽度。
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    KnowledgeSection.DOCS,
                    KnowledgeSection.MEMORY,
                    KnowledgeSection.DIARY
                ).forEach { section ->
                    FeatureTab(
                        label = net.xinkong.furagent.shared.i18n.Localization.t(section.labelKey),
                        selected = tab == section.ordinal,
                        accent = MaterialTheme.colorScheme.primary,
                        unselectedBorder = MaterialTheme.colorScheme.outline,
                        unselectedText = MaterialTheme.colorScheme.onSurfaceVariant
                    ) { tab = section.ordinal }
                }
                FeatureTab(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("common.settings"),
                    selected = !KnowledgeSection.of(tab).isContent,
                    accent = MaterialTheme.colorScheme.primary,
                    unselectedBorder = MaterialTheme.colorScheme.outline,
                    unselectedText = MaterialTheme.colorScheme.onSurfaceVariant
                ) { manageExpanded = !manageExpanded }
            }
            if (manageExpanded && !KnowledgeSection.of(tab).isContent) {
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        KnowledgeSection.PROFILE,
                        KnowledgeSection.VECTOR,
                        KnowledgeSection.GOVERNANCE,
                        KnowledgeSection.SYNC
                    ).forEach { section ->
                        FeatureTab(
                            label = net.xinkong.furagent.shared.i18n.Localization.t(section.labelKey),
                            selected = tab == section.ordinal,
                            accent = MaterialTheme.colorScheme.primary,
                            unselectedBorder = MaterialTheme.colorScheme.outline,
                            unselectedText = MaterialTheme.colorScheme.onSurfaceVariant
                        ) { tab = section.ordinal }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))

            // 诉求 #6：tab 切换交叉淡入；减弱动效下 0ms（LocalReducedMotion 在 composable 作用域读取）。
            val reduceMotion = net.xinkong.furagent.shared.ui.LocalReducedMotion.current
            val tabFadeMs = net.xinkong.furagent.shared.ui.Motion.duration(
                net.xinkong.furagent.shared.ui.Motion.NORMAL_MS, reduceMotion
            )
            AnimatedContent(
                targetState = tab,
                transitionSpec = { fadeIn(tween(tabFadeMs)) togetherWith fadeOut(tween(tabFadeMs)) },
                label = "knowledgeTab"
            ) { activeTab ->
                when (activeTab) {
                    KnowledgeSection.DOCS.ordinal -> DocsTab(root, refreshKey, onStatus = { status = it }, onRefresh = { refreshKey++ })
                    KnowledgeSection.MEMORY.ordinal -> MemoryPage(onBack = onBack)
                    KnowledgeSection.DIARY.ordinal -> DiaryPage(onBack = onBack)
                    KnowledgeSection.PROFILE.ordinal -> ProfileTab(
                        root, overview, scope, profileCfg,
                        onStatus = { status = it }, onRefresh = { refreshKey++ }
                    )
                    KnowledgeSection.VECTOR.ordinal -> VectorTab(
                        root, overview, scope,
                        onStatus = { status = it }, onRefresh = { refreshKey++ }
                    )
                    KnowledgeSection.GOVERNANCE.ordinal -> GovernanceTab(
                        root, profileCfg, refreshKey,
                        onStatus = { status = it }, onRefresh = { refreshKey++ }
                    )
                    else -> SyncTab(root, scope, onStatus = { status = it }, onRefresh = { refreshKey++ })
                }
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
    var query by remember { mutableStateOf("") }
    var composing by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var openingDocId by remember { mutableStateOf<String?>(null) }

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
            IconButton(onClick = { composing = !composing }) {
                Icon(if (composing) Icons.Default.Close else Icons.Default.Add, null)
            }
        }

        if (composing) {
            Spacer(Modifier.height(8.dp))
            Card(
                Modifier.fillMaxWidth(),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ContainerRadius)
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
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.body_paste_content_to_persist_long_term"), fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth().height(100.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = path, onValueChange = { path = it },
                        label = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.or_import_a_local_text_file_path"), fontSize = 11.sp) },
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
                        ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.import_this_text"), fontSize = 12.sp) }
                        OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { composing = false }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        if (visible.isEmpty()) {
            PocoEmptyState(
                icon = Icons.Default.Description,
                title = if (query.isBlank())
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_documents_imported_yet")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.no_matches_2"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.long_term_memory_and_diary_are_indexed_automatically_add_onl"),
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(visible, key = { it.id }) { d ->
                    var menuOpen by remember { mutableStateOf(false) }
                    Box {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 10.dp),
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
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(Icons.Default.MoreVert, null, modifier = Modifier.size(16.dp))
                            }
                        }
                        net.xinkong.furagent.shared.ui.CompactDropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false }
                        ) {
                            net.xinkong.furagent.shared.ui.CompactDropdownMenuItem(
                                text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.open")) },
                                leadingIcon = { Icon(Icons.Default.Description, null) },
                                onClick = {
                                    menuOpen = false
                                    openingDocId = d.id
                                }
                            )
                            net.xinkong.furagent.shared.ui.CompactDropdownMenuItem(
                                text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete")) },
                                leadingIcon = { Icon(Icons.Default.Delete, null) },
                                danger = true,
                                onClick = {
                                    menuOpen = false
                                    onStatus(KnowledgeAdmin.remove(root, d.id))
                                    onRefresh()
                                }
                            )
                        }
                    }
                    net.xinkong.furagent.shared.ui.FurDivider()
                }
            }
        }

        openingDocId?.let { id ->
            val full = remember(id) { net.xinkong.furagent.shared.knowledge.KnowledgeIndex.readDocs(root).firstOrNull { it.id == id } }
            if (full != null) {
                PocoAlertDialog(
                    onDismiss = { openingDocId = null },
                    title = full.title,
                    text = {
                        Text(
                            full.text,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())
                        )
                    },
                    confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.close"),
                    onConfirm = { openingDocId = null },
                    dismissText = null
                )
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
                    if (showSources) net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_sources_toggle", net.xinkong.furagent.shared.i18n.Localization.t("common.collapse"), sources.size)
                    else net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_sources_toggle", net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"), sources.size),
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
                        text.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.none_yet_write_a_few_memories_starting_with_project_or_log_y") },
                        fontSize = 11.sp
                    )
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

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // ===== AI 智能整合：范围 / 力度 / 预览 / 进度 / 取消 / 逐条 diff / 回档 =====
        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_one_click_integration"), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.ai_reviews_all_memories_one_by_one_removes_invalid_outdated"),
            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(4.dp))

        var optMemory by remember { mutableStateOf(true) }
        var optKnowledge by remember { mutableStateOf(true) }
        var optProfile by remember { mutableStateOf(true) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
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
            val opts = net.xinkong.furagent.shared.memory.IntegrationRunner.Options(
                memory = optMemory, knowledge = optKnowledge, profile = optProfile,
            )
            net.xinkong.furagent.shared.memory.IntegrationStore.start { phaseCb, progressCb ->
                net.xinkong.furagent.shared.memory.IntegrationRunner.run(root, profileCfg, opts, phaseCb, progressCb)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { launch() }, enabled = !consolidating) {
                Text(if (consolidating) net.xinkong.furagent.shared.i18n.Localization.t("ui.consolidating") else if (consolidateReport.isBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.start_consolidation") else net.xinkong.furagent.shared.i18n.Localization.t("ui.reconsolidate"), fontSize = 11.sp)
            }
            if (consolidation.backupPath.isNotBlank() && !consolidating) {
                TextButton(onClick = { onStatus(net.xinkong.furagent.shared.memory.IntegrationStore.undoLastBackup(root)); onRefresh() }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.one_click_rollback"), fontSize = 11.sp)
                }
            }
            if (consolidateReport.isNotBlank() && !consolidating) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.done"), fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
            }
        }
        if (consolidating && consolidation.total > 0) {
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(progress = { consolidation.progress }, modifier = Modifier.fillMaxWidth())
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.stage", consolidation.phase, consolidation.done, consolidation.total),
                fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (consolidateReport.isNotBlank()) {
            Card(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                Column(Modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
                    Text(consolidateReport, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    if (consolidation.decisions.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.memory_diff_title"), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        consolidation.decisions.filter { it.action != net.xinkong.furagent.shared.memory.MemoryConsolidator.Action.KEEP }.forEach { d ->
                            val tag = if (d.action == net.xinkong.furagent.shared.memory.MemoryConsolidator.Action.DISCARD) "废弃" else "重写"
                            Text("[$tag] ${d.original.take(70)}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (d.rewritten.isNotBlank()) Text("    → ${d.rewritten.take(70)}", fontSize = 10.sp)
                            if (d.reason.isNotBlank()) Text("    理由：${d.reason.take(50)}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            Column(Modifier.padding(10.dp).verticalScroll(rememberScrollState())) {
                Text(
                    digest.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.none_yet_the_system_rebuilds_automatically_after_5_new_memor") },
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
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
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.kn_dup_merge_hint", (g.similarity * 100).toInt(), g.dropIds.size),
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
            Button(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                onStatus(KnowledgeAdmin.exportBundle(paths, "android", setOf("all")))
                refreshKey++
            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_config_bundle")) }
            OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { refreshKey++ }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.refresh_list")) }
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
