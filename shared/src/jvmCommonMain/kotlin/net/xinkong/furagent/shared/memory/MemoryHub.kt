package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.playbook.Playbook
import java.io.File

/**
 * 统一记忆层。
 *
 * 为什么要这一层：记忆现在散在五个地方——`memory.json`（事实）、`diary/`（流水）、
 * `kb/docs.json`（资料）、`profile.md`（画像）、`playbook.json`（路径）。
 * 各自有各自的读写、上限、检索方式，用户想「查一下我到底记了什么」没有入口，
 * 系统想「按相关度统一取几条」也没有入口。
 *
 * 这一层不搬家、不改存储格式，只做三件「书同文、车同轨」的事：
 *   1. [search] —— 统一检索入口，跨来源合并排序（分数量纲先归一，否则 BM25 永远压住融合分）；
 *   2. [stats] —— 统一口径的规模统计；
 *   3. [audit] —— 治理体检：冷热分级、重复检测、体量。
 *
 * 刻意不做自动删除：记忆是用户资产，删错一条的代价远大于留一条冗余。
 * 治理只负责「让问题可见」，处置权交给用户。
 */
object MemoryHub {

    /** 执行路径作为一类可检索来源。其余 scope 与 [KnowledgeIndex] 保持一致。 */
    const val SCOPE_PLAYBOOK = "playbook"

    val ALL_SCOPES: Set<String> = KnowledgeIndex.ALL_SCOPES + SCOPE_PLAYBOOK

    /** 过程性记忆（会话摘要 / 工作日志）超过这个天数视为冷却。 */
    private const val COLD_DAYS = 365L

    /** 重复检测的取样上限：全量两两比较在记忆上千条时会明显卡顿。 */
    private const val DUP_SCAN_LIMIT = 400

    /** 判定「内容高度重合」的 Jaccard 阈值。 */
    private const val DUP_THRESHOLD = 0.92

    data class Item(
        val id: String,
        val scope: String,
        val title: String,
        val snippet: String,
        val score: Double,
        val updatedAt: Long
    )

    data class Stats(
        val memory: Int,
        val diary: Int,
        val doc: Int,
        val playbook: Int,
        val coldMemory: Int,
        val duplicateGroups: Int,
        val oldestDays: Int,
        val vectors: Int,
        val mode: String
    ) {
        val total: Int get() = memory + diary + doc + playbook
    }

    // region 统一检索

    /**
     * 统一检索门面（工程包 B · B1）。
     *
     * 实现已委托给 [MemorySearch]——它内部复用 KnowledgeIndex / Playbook 底层算法，
     * 只统一入口、分数量纲归一与 topK 截断。可注入语义由 LegacyPromptAdapter 负责。
     */
    fun search(
        root: File,
        query: String,
        topK: Int = 8,
        scopes: Set<String> = ALL_SCOPES,
        groupId: String? = null
    ): List<Item> = MemorySearch.search(root, query, topK, scopes, groupId).items

    // endregion

    // region 统计与治理

    private data class MemEntry(
        val id: String,
        val content: String,
        val createdAt: Long,
        val cold: Boolean
    )

    fun stats(root: File): Stats {
        val s = try {
            KnowledgeIndex.stats(root)
        } catch (_: Exception) {
            KnowledgeIndex.Stats(0, 0, 0, 0, 0)
        }
        val entries = readMemoryEntries(root)
        val now = System.currentTimeMillis()
        return Stats(
            memory = s.memory,
            diary = s.diary,
            doc = s.kb,
            playbook = try { Playbook.list(root).size } catch (_: Exception) { 0 },
            coldMemory = entries.count { it.cold },
            duplicateGroups = duplicateGroups(entries),
            oldestDays = entries.filter { it.createdAt > 0L }
                .minOfOrNull { daysOf(it.createdAt, now) } ?: 0,
            vectors = s.vectors,
            mode = s.mode
        )
    }

    /** 治理体检报告。只报告，不删除。 */
    fun audit(root: File): String {
        val st = stats(root)
        return buildString {
            appendLine("记忆总览：")
            appendLine(
                "- 长期记忆 " + st.memory + " 块 / 工作日记 " + st.diary +
                        " 块 / 导入资料 " + st.doc + " 块 / 执行路径 " + st.playbook + " 条"
            )
            if (st.vectors > 0) {
                appendLine("- 向量索引 " + st.vectors + " 条（检索模式 " + st.mode + "）")
            }
            if (st.oldestDays > 0) {
                appendLine("- 最早一条记忆在 " + st.oldestDays + " 天前")
            }
            if (st.coldMemory > 0) {
                appendLine(
                    "- 已冷却 " + st.coldMemory + " 条：会话摘要与工作日志超过 " + COLD_DAYS +
                            " 天，不再参与默认注入，仍可用 kb_search 检索到"
                )
            }
            if (st.duplicateGroups > 0) {
                appendLine(
                    "- 疑似重复 " + st.duplicateGroups +
                            " 组：内容高度重合，可到「治理」页确认后合并（只禁用旧条目，原文不改、可撤销）"
                )
            }
            if (st.coldMemory == 0 && st.duplicateGroups == 0) {
                append("记忆结构健康：没有冷却条目，也没有检测到重复。")
            }
        }.trim()
    }

    private fun readMemoryEntries(root: File): List<MemEntry> {
        if (!MemoryRepository.exists(root)) return emptyList()
        return try {
            val now = System.currentTimeMillis()
            MemoryRepository.readAll(root)
                .filter { MemoryGovernance.isAllowed(it) }
                .map { rec ->
                // 冷热分级只作用于「过程性」记忆。用户明确要求记住的事实永不冷却——
                // 那是画像的骨架，哪怕三年前写的也必须一直在场。
                val procedural = MemoryGovernance.isProcedural(rec)
                MemEntry(
                    id = rec.id,
                    content = rec.content,
                    createdAt = rec.createdAt,
                    cold = procedural && rec.createdAt > 0L &&
                            (now - rec.createdAt) > COLD_DAYS * 86_400_000L
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun daysOf(ts: Long, now: Long): Int {
        if (ts <= 0L) return 0
        return ((now - ts) / 86_400_000L).toInt().coerceAtLeast(0)
    }

    /**
     * 重复检测：同一批 token 集合 Jaccard ≥ 0.92 视为重复。
     *
     * 不做语义判断——那是 embedding 的活，成本高且这里只需要抓「几乎一字不差」的冗余。
     */
    private fun duplicateGroups(entries: List<MemEntry>): Int {
        val sample = entries.take(DUP_SCAN_LIMIT)
        if (sample.size < 2) return 0
        val toks = sample.map {
            KnowledgeIndex.tokenize(it.content).filter { t -> t.length in 2..16 }.toSet()
        }
        val used = BooleanArray(sample.size)
        var groups = 0
        for (i in sample.indices) {
            if (used[i] || toks[i].isEmpty()) continue
            var found = false
            for (j in i + 1 until sample.size) {
                if (used[j] || toks[j].isEmpty()) continue
                val inter = toks[i].count { it in toks[j] }
                val union = toks[i].size + toks[j].size - inter
                if (union > 0 && inter.toDouble() / union >= DUP_THRESHOLD) {
                    used[j] = true
                    found = true
                }
            }
            if (found) {
                used[i] = true
                groups++
            }
        }
        return groups
    }

    // endregion

    // region 治理处置（可逆）

    /**
     * 一组可合并的重复记忆。
     *
     * [keepId] 取较新的一条（同时间取内容更长的），[dropIds] 是建议废弃的旧条目。
     * 注意这里只是「建议」，真正的处置要用户确认后走 [mergeDuplicates]。
     */
    data class DuplicateGroup(
        val keepId: String,
        val dropIds: List<String>,
        val similarity: Double,
        val preview: String
    )

    data class MergeResult(
        val merged: Int,
        val keepIds: List<String>
    ) {
        val ok: Boolean get() = merged > 0
    }

    data class Conflict(
        val aId: String,
        val bId: String,
        val aText: String,
        val bText: String,
        val reason: String
    )

    private val writeLock = Any()

    /**
     * 读取全部记忆（含已禁用的），带原始 JSONObject 以便原样回写。
     *
     * 不能在这里重建对象：memory.json 里可能有前端自己加的字段，
     * 重建等于把它们全丢掉。治理操作必须「只改该改的字段」。
     */
    // 工程包 A：raw 视图与原子回写统一走 MemoryRepository。
    // 这里保留 typealias 以维持下方治理逻辑的类型引用不变。
    private typealias RawEntry = MemoryRepository.RawEntry

    private fun readRaw(root: File): Pair<File, MutableList<RawEntry>>? {
        val f = MemoryRepository.file(root)
        if (!f.isFile) return null
        return MemoryRepository.readRaw(root)?.let { f to it.toMutableList() }
    }

    private fun saveRaw(f: File, entries: List<RawEntry>): Boolean =
        MemoryRepository.writeRawFile(f, entries)

    /** 列出疑似重复组。不修改任何数据。使用默认阈值 [DUP_THRESHOLD]。 */
    fun duplicates(root: File): List<DuplicateGroup> = duplicates(root, DUP_THRESHOLD)

    /**
     * 列出疑似重复组，可指定 Jaccard 阈值。
     * 整合的 STANDARD/AGGRESSIVE 档用更低的阈值，抓到「措辞改写过的重复」——
     * 旧默认 0.92 只认逐字相同，实测对用户的记忆几乎永远报 0 组。
     * @param threshold 0.5..1.0，越小越宽松；越界时 clamp。
     */
    fun duplicates(root: File, threshold: Double): List<DuplicateGroup> {
        val threshold = threshold.coerceIn(0.5, 1.0)
        val raw = readRaw(root) ?: return emptyList()
        val active = raw.second.filter { MemoryGovernance.isAllowed(it.toRecord()) }
        if (active.size < 2) return emptyList()
        val sample = active.take(DUP_SCAN_LIMIT)
        val toks = sample.map {
            KnowledgeIndex.tokenize(it.content).filter { t -> t.length in 2..16 }.toSet()
        }
        val used = BooleanArray(sample.size)
        val out = mutableListOf<DuplicateGroup>()
        for (i in sample.indices) {
            if (used[i]) continue
            val drops = mutableListOf<Int>()
            for (j in i + 1 until sample.size) {
                if (used[j]) continue
                val inter = toks[i].count { it in toks[j] }
                val union = toks[i].size + toks[j].size - inter
                if (union > 0 && inter.toDouble() / union >= threshold) {
                    drops.add(j)
                    used[j] = true
                }
            }
            if (drops.isEmpty()) continue
            used[i] = true
            // 保留较新的一条；时间相同则保留内容更长的（信息更全）
            val members = listOf(i) + drops
            val keep = members.maxWith(
                compareBy<Int> { sample[it].createdAt }.thenBy { sample[it].content.length }
            )
            val sim = toks[keep].let { k ->
                drops.maxOf { j ->
                    val inter = k.count { it in toks[j] }
                    val union = k.size + toks[j].size - inter
                    if (union > 0) inter.toDouble() / union else 0.0
                }
            }
            out.add(
                DuplicateGroup(
                    keepId = sample[keep].id,
                    // 必须排除 keep 自己：keep 可能是 drops 里较新的那条，
                    // 若直接把 drops 当废弃列表，就会「保留它又废弃它」，合并永远无效。
                    // dropIds 必须是「成员里除 keep 之外的那些」，不能只从 drops 里取：
                    // keep 常常正是 drops 中较新的那条，只过滤 drops 会把自己也排除掉。
                    dropIds = members.filter { it != keep }.map { sample[it].id },
                    similarity = sim,
                    preview = sample[keep].content.replace(Regex("\\s+"), " ").take(80)
                )
            )
        }
        return out.sortedByDescending { it.similarity }
    }

    /**
     * 合并一组重复记忆。
     *
     * **只给旧条目打 `supersededBy` 标记，content 与 enabled 一个字都不改。**
     * 这样随时能 [unmerge] 还原——记忆是用户资产，不可逆操作必须由用户发起。
     * 关键：enabled 是「用户是否许可」，系统治理（合并/替代）绝不能改它；
     * 被替代记忆的排除由 MemoryGovernance / LegacyPromptAdapter 认 supersededBy 完成，
     * 不依赖 enabled=false。用户先前主动禁用的记忆，合并后仍保持禁用。 Comments below.
     *
     * @param keepId 保留条目的 id；传空则自动取较新的一条
     * @param dropIds 要废弃的条目 id
     */
    fun mergeDuplicates(root: File, keepId: String, dropIds: List<String>): MergeResult = synchronized(writeLock) {
        val loaded = readRaw(root) ?: return@synchronized MergeResult(0, emptyList())
        val (f, entries) = loaded
        val byId = entries.associateBy { it.id }
        if (keepId !in byId || dropIds.isEmpty()) return@synchronized MergeResult(0, emptyList())
        val now = System.currentTimeMillis()
        var n = 0
        dropIds.forEach { id ->
            val e = byId[id] ?: return@forEach
            if (id == keepId) return@forEach
            // 已经被别的条目取代过的不重复计数，保持幂等
            if (e.obj.optString("supersededBy", "").isNotBlank()) return@forEach
            e.obj.put("supersededBy", keepId)
            e.obj.put("supersededAt", now)
            // 不改 enabled：用户许可与系统替代关系必须正交（R3 P0 语义修复）。
            n++
        }
        if (n == 0) return@synchronized MergeResult(0, emptyList())
        if (!saveRaw(f, entries)) return@synchronized MergeResult(0, emptyList())
        MergeResult(n, listOf(keepId))
    }

    /** 撤销合并：只清掉替代标记，不碰 enabled（还原到合并前的用户许可状态）。 */
    fun unmerge(root: File, id: String): Boolean = synchronized(writeLock) {
        val loaded = readRaw(root) ?: return@synchronized false
        val (f, entries) = loaded
        val e = entries.firstOrNull { it.id == id } ?: return@synchronized false
        if (e.obj.optString("supersededBy", "").isBlank()) return@synchronized false
        e.obj.remove("supersededBy")
        e.obj.remove("supersededAt")
        // 不改 enabled：合并前用户禁用的，unmerge 后仍禁用；合并前允许的，仍允许。
        saveRaw(f, entries)
    }

    /**
     * 疑似矛盾检测。
     *
     * 只报告，不合并、不删除、不改写。理由和 [audit] 一样：
     * 「用户改主意了」和「两件事恰好相关」从文本上很难区分，误判的代价太大。
     * 报告交给用户看，处置权完全在用户手上。
     */
    fun conflicts(root: File): List<Conflict> {
        val raw = readRaw(root) ?: return emptyList()
        val active = raw.second.filter { MemoryGovernance.isDefaultCandidate(it.toRecord()) }
        if (active.size < 2) return emptyList()
        val sample = active.take(DUP_SCAN_LIMIT)
        val toks = sample.map {
            KnowledgeIndex.tokenize(it.content).filter { t -> t.length in 2..16 }.toSet()
        }
        // 变化/否定线索：出现这些词说明后写的一条可能在推翻前一条
        val cues = listOf("不再", "改成", "改为", "不要", "别再", "取消", "现在用", "换成", "反了", "改为用")
        val out = mutableListOf<Conflict>()
        for (i in sample.indices) {
            for (j in i + 1 until sample.size) {
                val inter = toks[i].count { it in toks[j] }
                if (inter < 2) continue
                val union = toks[i].size + toks[j].size - inter
                if (union == 0 || inter.toDouble() / union < 0.20) continue
                val newer = if (sample[i].createdAt >= sample[j].createdAt) sample[i] else sample[j]
                if (!cues.any { newer.content.contains(it) }) continue
                out.add(
                    Conflict(
                        aId = sample[i].id,
                        bId = sample[j].id,
                        aText = sample[i].content.replace(Regex("\\s+"), " ").take(100),
                        bText = sample[j].content.replace(Regex("\\s+"), " ").take(100),
                        reason = "较新的一条含「更改/取消」类表述，可能是在推翻旧记忆（请人工确认，系统不会自动处置）"
                    )
                )
            }
        }
        return out.take(20)
    }
}
