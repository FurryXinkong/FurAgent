package net.xinkong.furagent.shared.knowledge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.xinkong.furagent.shared.config.ConfigBundle
import net.xinkong.furagent.shared.config.ConfigTools
import net.xinkong.furagent.shared.playbook.ExperienceMiner
import net.xinkong.furagent.shared.playbook.Playbook
import net.xinkong.furagent.shared.util.DiaryStore
import org.json.JSONObject
import java.io.File

/**
 * 知识库与配置同步的**管理面**（双端共用的业务聚合层）。
 *
 * 为什么不在 shared 里直接写 Compose 页面：
 *   共享 UI 只能用 commonMain，而 commonMain 拿不到 java.io.File；
 *   双端的页面骨架（标题栏、返回、侧边栏高亮）差异也很大。
 * 所以这里把所有「读数据 / 改数据 / 调接口」的动作聚合成纯函数，
 * 双端页面只负责渲染 —— 业务逻辑只有一份，不会出现「手机能删电脑删不掉」。
 *
 * 所有方法都做了异常兜底，返回可直接展示的字符串，
 * 页面不需要 try/catch，也不会因为一个坏文件整页崩掉。
 */
object KnowledgeAdmin {

    data class Overview(
        val chunks: Int,
        val docs: Int,
        val memory: Int,
        val diary: Int,
        val kb: Int,
        val vectors: Int,
        val dims: Int,
        val mode: String,
        val embeddingDesc: String,
        val embeddingUsable: Boolean,
        val profileChars: Int,
        val profileAt: Long
    )

    fun overview(root: File): Overview {
        val s = try { KnowledgeIndex.stats(root) } catch (_: Exception) {
            KnowledgeIndex.Stats(0, 0, 0, 0, 0)
        }
        val cfg = try { EmbeddingConfigStore.load(root) } catch (_: Exception) {
            EmbeddingConfig()
        }
        val profile = try {
            net.xinkong.furagent.shared.profile.UserProfile.read(root)
        } catch (_: Exception) {
            ""
        }
        val profileAt = try {
            net.xinkong.furagent.shared.profile.UserProfile.meta(root).updatedAt
        } catch (_: Exception) {
            0L
        }
        return Overview(
            chunks = s.chunks,
            docs = s.docs,
            memory = s.memory,
            diary = s.diary,
            kb = s.kb,
            vectors = s.vectors,
            dims = s.dims,
            mode = s.mode,
            embeddingDesc = try { EmbeddingConfigStore.describe(root) } catch (_: Exception) { "" },
            embeddingUsable = cfg.usable,
            profileChars = profile.length,
            profileAt = profileAt
        )
    }

    // region 资料

    data class DocRow(val id: String, val title: String, val chars: Int, val tags: String, val origin: String)

    fun docs(root: File): List<DocRow> = try {
        KnowledgeIndex.readDocs(root).map {
            DocRow(it.id, it.title, it.text.length, it.tags.joinToString("、"), it.origin)
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun addText(root: File, title: String, text: String, tags: String): String = try {
        val doc = KnowledgeIndex.addDoc(
            root, title, text,
            tags.split(',', '，', '、').map { it.trim() }.filter { it.isNotBlank() }
        )
        "已导入「${doc.title}」（${doc.text.length} 字）"
    } catch (e: Exception) {
        "导入失败：${e.message ?: e.javaClass.simpleName}"
    }

    fun addFile(root: File, path: String, title: String): String = try {
        val doc = KnowledgeIndex.addFile(root, path, title)
        "已导入「${doc.title}」（${doc.text.length} 字）"
    } catch (e: Exception) {
        "导入失败：${e.message ?: e.javaClass.simpleName}"
    }

    fun remove(root: File, id: String): String = try {
        val removed = KnowledgeIndex.removeDoc(root, id)
        if (removed.isEmpty()) "没有找到该资料（可能已被删除）"
        else "已删除：${removed.joinToString("、")}"
    } catch (e: Exception) {
        "删除失败：${e.message ?: e.javaClass.simpleName}"
    }

    // endregion

    // region 检索

    data class SearchRow(
        val title: String,
        val scope: String,
        val source: String,
        val score: Double,
        val snippet: String
    )

    fun search(root: File, query: String, topK: Int, scope: String): List<SearchRow> {
        if (query.isBlank()) return emptyList()
        val scopes = when (scope) {
            KnowledgeIndex.SCOPE_MEMORY -> setOf(KnowledgeIndex.SCOPE_MEMORY)
            KnowledgeIndex.SCOPE_DIARY -> setOf(KnowledgeIndex.SCOPE_DIARY)
            KnowledgeIndex.SCOPE_DOC -> setOf(KnowledgeIndex.SCOPE_DOC)
            else -> KnowledgeIndex.ALL_SCOPES
        }
        return try {
            KnowledgeIndex.search(root, query, topK, scopes).map {
                SearchRow(it.title, it.scope, it.source, it.score, it.snippet)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // endregion

    // region 向量配置

    fun embeddingConfig(root: File): EmbeddingConfig = try {
        EmbeddingConfigStore.load(root)
    } catch (_: Exception) {
        EmbeddingConfig()
    }

    fun saveEmbedding(root: File, cfg: EmbeddingConfig): String = try {
        EmbeddingConfigStore.save(root, cfg)
        "已保存：${EmbeddingConfigStore.describe(root)}"
    } catch (e: Exception) {
        "保存失败：${e.message ?: e.javaClass.simpleName}"
    }

    suspend fun testEmbedding(root: File): String {
        val cfg = embeddingConfig(root)
        val err = EmbeddingClient.test(cfg)
        return if (err == null) "连通正常：${cfg.protocol} · ${cfg.model}" else "测试失败：$err"
    }

    fun rebuildVectors(root: File): String = try {
        VectorIndex.clear(root)
        "已清空向量索引，下次检索自动重建"
    } catch (e: Exception) {
        "重建失败：${e.message ?: e.javaClass.simpleName}"
    }

    // endregion

    // region 用户画像

    fun profileText(root: File): String = try {
        net.xinkong.furagent.shared.profile.UserProfile.read(root)
    } catch (_: Exception) {
        ""
    }

    fun profileMetaLine(root: File): String {
        val m = try { net.xinkong.furagent.shared.profile.UserProfile.meta(root) } catch (_: Exception) {
            net.xinkong.furagent.shared.profile.UserProfile.Meta()
        }
        if (m.updatedAt <= 0L) return "尚未生成画像"
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(m.updatedAt))
        return buildString {
            append("更新于 ").append(time).append(" · 素材 ").append(m.sourceChars).append(" 字")
            if (m.sourceSummary.isNotBlank()) append("\n依据：").append(m.sourceSummary)
        }
    }

    /** 本次归纳实际引用了哪些素材（记忆原文 / 日记日期 / 资料标题）。 */
    fun profileSources(root: File): List<String> = try {
        net.xinkong.furagent.shared.profile.UserProfile.sourceDetail(root)
    } catch (_: Exception) {
        emptyList()
    }

    suspend fun refreshProfile(
        root: File,
        cfg: net.xinkong.furagent.shared.util.OneShotConfig?,
        force: Boolean
    ): String = try {
        val r = net.xinkong.furagent.shared.profile.UserProfile.maybeRefresh(root, cfg, force)
        if (r.refreshed) "画像已更新（${r.chars} 字）" else "未更新：${r.reason}"
    } catch (e: Exception) {
        if (e is CancellationException) {
            currentCoroutineContext().ensureActive()
        }
        "归纳失败：${e.message ?: e.javaClass.simpleName}"
    }

    fun clearProfile(root: File): String {
        net.xinkong.furagent.shared.profile.UserProfile.clear(root)
        net.xinkong.furagent.shared.profile.ProjectProfile.clear(root)
        return "已清空画像"
    }

    // endregion

    // region 项目画像（工作记忆层）

    /**
     * 当前项目上下文。
     *
     * 这一层不落「长期结论」，只是把 `[项目]` 约定、近几天日记标题和当前任务清单
     * 拼成一段临时上下文，1 小时后自动重建。展示它主要是为了让用户能核对
     * 「AI 以为我在做什么」是否准确。
     */
    fun projectProfileText(root: File): String = try {
        net.xinkong.furagent.shared.profile.ProjectProfile.read(root)
    } catch (_: Exception) {
        ""
    }

    fun projectProfileMetaLine(root: File): String = try {
        val m = net.xinkong.furagent.shared.profile.ProjectProfile.meta(root)
        if (m.builtAt <= 0L) "尚未生成（需要项目约定、日记或任务清单作为素材）"
        else {
            val mins = (System.currentTimeMillis() - m.builtAt) / 60_000L
            val fresh = if (mins <= net.xinkong.furagent.shared.profile.ProjectProfile.TTL_MS / 60_000L)
                "生效中" else "已过期，下轮自动重建"
            buildString {
                append("生成于 ").append(mins).append(" 分钟前 · ").append(fresh)
                if (m.summary.isNotBlank()) append("\n构成：").append(m.summary)
            }
        }
    } catch (_: Exception) {
        ""
    }

    // endregion

    // region 经验库（程序性记忆）

    data class PathRow(
        val id: String,
        val intent: String,
        val steps: Int,
        val failures: Int,
        val turns: Int,
        val updatedAt: Long,
        /** 连续一次跑通次数。 */
        val successes: Int = 0,
        /** 已稳到可以固化成工作流（零失败 + 零负分 + 连续达标）。 */
        val stable: Boolean = false,
        /** 已经固化过（workflows.json 里存在对应条目）。 */
        val promoted: Boolean = false,
    )

    fun playbookEntries(root: File): List<PathRow> = try {
        val promotedIds = try {
            net.xinkong.furagent.shared.playbook.PathSkill.promotedIds(root)
        } catch (_: Exception) {
            emptySet()
        }
        net.xinkong.furagent.shared.playbook.Playbook.list(root)
            .sortedByDescending { it.updatedAt }
            .map {
                PathRow(
                    id = it.id,
                    intent = it.intent,
                    steps = it.steps.size,
                    failures = it.failures,
                    turns = it.turns,
                    updatedAt = it.updatedAt,
                    successes = it.successes,
                    stable = it.isStable(),
                    promoted = it.id.isNotBlank() &&
                            net.xinkong.furagent.shared.playbook.PathSkill.workflowId(it) in promotedIds,
                )
            }
    } catch (_: Exception) {
        emptyList()
    }

    /** 手动触发「路径 → 工作流」固化。 */
    fun promotePlaybook(root: File): String = try {
        val added = net.xinkong.furagent.shared.playbook.PathSkill.promote(root)
        if (added.isEmpty()) "没有可固化的路径（需连续 ${net.xinkong.furagent.shared.playbook.PathSkill.MIN_SUCCESS} 次一次跑通且从未被否定）"
        else "已固化为工作流：" + added.joinToString("、") { it.name }
    } catch (e: Exception) {
        "固化失败：" + (e.message ?: e.javaClass.simpleName)
    }

    fun playbookDetail(root: File, id: String): String = try {
        val e = net.xinkong.furagent.shared.playbook.Playbook.list(root)
            .firstOrNull { it.id == id }
        if (e == null) "路径不存在" else buildString {
            appendLine("目标：" + e.intent)
            appendLine(e.steps.size.toString() + " 步 · " + e.turns + " 轮 · 失败 " + e.failures + " 次")
            appendLine(
                "连续一次跑通 " + e.successes + " 次" +
                        (if (e.penalty > 0) " · 被否定 " + e.penalty + " 次" else "") +
                        (if (e.isStable()) " · 已稳定" else "")
            )
            e.steps.forEachIndexed { i, s ->
                val mark = if (s.ok) "✓" else "✗ " + s.reason
                val arg = if (s.digest.isBlank()) "" else "(" + s.digest + ")"
                appendLine((i + 1).toString() + ". " + s.tool + arg + " " + mark)
            }
        }.trim()
    } catch (e: Exception) {
        "读取失败：" + (e.message ?: e.javaClass.simpleName)
    }

    fun removePlaybook(root: File, id: String): String = try {
        if (net.xinkong.furagent.shared.playbook.Playbook.remove(root, id)) "已删除该路径"
        else "没有找到该路径"
    } catch (e: Exception) {
        "删除失败：" + (e.message ?: e.javaClass.simpleName)
    }

    fun clearPlaybook(root: File): String = try {
        net.xinkong.furagent.shared.playbook.Playbook.clear(root)
        "已清空经验库"
    } catch (e: Exception) {
        "清空失败：" + (e.message ?: e.javaClass.simpleName)
    }

    // endregion

    // region 记忆治理

    /** 记忆地图文本（给人核对用，与注入 system prompt 的是同一份）。 */
    fun memoryDigestText(root: File): String = try {
        net.xinkong.furagent.shared.memory.MemoryDigest.renderForPrompt(root)
    } catch (_: Exception) {
        ""
    }

    fun memoryDigestMeta(root: File): String = try {
        val m = net.xinkong.furagent.shared.memory.MemoryDigest.meta(root)
        if (m.builtAt <= 0L) "尚未生成"
        else "上次生成于 " + (System.currentTimeMillis() - m.builtAt) / 60_000L + " 分钟前 · " +
                m.memoryCount + " 条记忆"
    } catch (_: Exception) {
        ""
    }

    /** 手动重建记忆地图（验证效果用，正常情况下自动触发）。 */
    fun rebuildDigest(root: File): String = try {
        val d = net.xinkong.furagent.shared.memory.MemoryDigest.rebuild(root)
        if (d == null) "没有可归纳的记忆"
        else "已重建：${d.total} 条记忆 / ${d.topics.size} 个主题"
    } catch (e: Exception) {
        "重建失败：${e.message ?: e.javaClass.simpleName}"
    }

    fun duplicateGroups(root: File): List<net.xinkong.furagent.shared.memory.MemoryHub.DuplicateGroup> = try {
        net.xinkong.furagent.shared.memory.MemoryHub.duplicates(root)
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * 合并重复记忆（可逆）。
     *
     * 只给旧条目打 supersededBy 标记并禁用，内容一字不改，可随时撤销。
     */
    fun mergeDuplicates(
        root: File,
        keepId: String,
        dropIds: List<String>
    ): String = try {
        val r = net.xinkong.furagent.shared.memory.MemoryHub.mergeDuplicates(root, keepId, dropIds)
        if (r.ok) "已合并 ${r.merged} 条（内容未改动，可撤销）" else "没有可合并的条目"
    } catch (e: Exception) {
        "合并失败：${e.message ?: e.javaClass.simpleName}"
    }

    fun unmerge(root: File, id: String): String = try {
        if (net.xinkong.furagent.shared.memory.MemoryHub.unmerge(root, id)) "已撤销，记忆重新启用"
        else "该条目没有合并标记"
    } catch (e: Exception) {
        "撤销失败：${e.message ?: e.javaClass.simpleName}"
    }

    /** 已被合并（禁用并打标记）的条目，供管理页展示「撤销」入口。 */
    fun mergedEntries(root: File): List<Pair<String, String>> = try {
        // 工程包 A：解析统一走 Repository，supersededBy 已是 MemoryRecord 契约字段。
        val repo = net.xinkong.furagent.shared.memory.MemoryRepository
        if (!repo.exists(root)) return emptyList()
        repo.readAll(root)
            .filter { it.supersededBy.isNotBlank() }
            .map { it.id to it.content.replace(Regex("\\s+"), " ").take(60) }
    } catch (_: Exception) {
        emptyList()
    }

    fun conflictGroups(root: File): List<net.xinkong.furagent.shared.memory.MemoryHub.Conflict> = try {
        net.xinkong.furagent.shared.memory.MemoryHub.conflicts(root)
    } catch (_: Exception) {
        emptyList()
    }

    fun governanceAudit(root: File): String = try {
        net.xinkong.furagent.shared.memory.MemoryHub.audit(root)
    } catch (e: Exception) {
        "读取失败：" + (e.message ?: e.javaClass.simpleName)
    }

    // endregion

    // region 配置同步

    data class BundleRow(val path: String, val name: String, val bytes: Long, val at: Long)

    fun bundles(root: File, exportsDir: java.io.File? = null): List<BundleRow> = try {
        ConfigBundle.listBundles(root, exportsDir).map {
            BundleRow(it.absolutePath, it.name, it.length(), it.lastModified())
        }
    } catch (_: Exception) {
        emptyList()
    }

    data class ExtraIntegration(
        val docsBefore: Int,
        val docsAfter: Int,
        val docsMerged: Int,
        val experienceBefore: Int,
        val experienceAfter: Int,
        val experiencesAdded: Int,
        val backupPath: String = ""
    )

    /**
     * Extend the one-click integration beyond memory:
     * - merge exact-duplicate docs (keep the newest, never touch unique content);
     * - mine reusable experience from recent diaries into the playbook;
     * - back up docs/playbook before any write so the operation stays reversible.
     */
    fun integrateDocsAndExperience(root: File): ExtraIntegration {
        val docsBefore = try { KnowledgeIndex.readDocs(root).size } catch (_: Exception) { 0 }
        val experienceBefore = try { Playbook.list(root).size } catch (_: Exception) { 0 }
        var backupPath = ""
        try {
            val dir = File(root, "config_backup/one_click_${System.currentTimeMillis()}")
            dir.mkdirs()
            listOf("kb/docs.json", "playbook.json").forEach { rel ->
                val f = File(root, rel)
                if (f.isFile) f.copyTo(File(dir, rel.replace('/', '_')), overwrite = true)
            }
            backupPath = dir.absolutePath
        } catch (_: Exception) { }

        var docsMerged = 0
        try {
            val docs = KnowledgeIndex.readDocs(root)
            val keepIds = docs.groupBy {
                it.title.trim().lowercase() + "\u0000" + it.text.trim().lowercase()
            }.mapNotNull { group -> group.value.maxByOrNull { it.updatedAt }?.id }.toSet()
            val dupIds = docs.filterNot { it.id in keepIds }.map { it.id }.toSet()
            if (dupIds.isNotEmpty()) docsMerged = KnowledgeIndex.removeDocsByIds(root, dupIds)
        } catch (_: Exception) { }

        var added = 0
        try {
            DiaryStore.listDays(root, limit = 30).forEach { day ->
                if (added >= 20) return@forEach
                val text = DiaryStore.read(root, date = day.date, days = 1, maxChars = 20_000)
                ExperienceMiner.mine(text, day.date).take(10).forEach { candidate ->
                    if (added >= 20) return@forEach
                    val recorded = Playbook.record(
                        root,
                        candidate.intent,
                        ExperienceMiner.toSteps(candidate),
                        turns = candidate.steps.size
                    )
                    if (recorded != null) added++
                }
            }
        } catch (_: Exception) { }

        val docsAfter = try { KnowledgeIndex.readDocs(root).size } catch (_: Exception) { docsBefore }
        val experienceAfter = try { Playbook.list(root).size } catch (_: Exception) { experienceBefore }
        return ExtraIntegration(
            docsBefore, docsAfter, docsMerged,
            experienceBefore, experienceAfter, added, backupPath
        )
    }

    fun exportBundle(paths: ConfigBundle.Paths, device: String, sections: Set<String>): String = try {
        val out = File(paths.exportsDir, "furagent-bundle-${System.currentTimeMillis()}.json")
        val b = ConfigBundle.export(paths, device, out, sections)
        "已导出 ${b.items.size} 个文件到：${out.absolutePath}\n" +
                "⚠ 配置包可能含 MCP 凭据（明文），只在自己两台设备间传输。"
    } catch (e: Exception) {
        "导出失败：${e.message ?: e.javaClass.simpleName}"
    }

    fun previewBundle(path: String): String = try {
        ConfigBundle.preview(File(path))
    } catch (e: Exception) {
        "预览失败：${e.message ?: e.javaClass.simpleName}"
    }

    fun importBundle(paths: ConfigBundle.Paths, path: String, confirm: Boolean): String = try {
        ConfigBundle.import(paths, File(path), confirm, merge = true).render()
    } catch (e: Exception) {
        "导入失败：${e.message ?: e.javaClass.simpleName}"
    }

    /** 通过 config_sync 工具执行，保证面板与 AI 走同一条逻辑。 */
    fun syncOp(
        paths: ConfigBundle.Paths,
        device: String,
        op: String,
        path: String = "",
        confirm: Boolean = false
    ): String {
        val args = JSONObject().apply {
            put("op", op)
            if (path.isNotBlank()) put("path", path)
            if (confirm) put("confirm", true)
        }
        val r = ConfigTools.execute("config_sync", args, paths, device)
            ?: return "配置同步工具不可用"
        return if (r.success) r.output else "失败：${r.output}"
    }

    // endregion
}
