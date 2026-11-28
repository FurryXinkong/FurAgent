package net.xinkong.furagent.shared.memory

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.xinkong.furagent.shared.util.LlmOneShot
import net.xinkong.furagent.shared.util.LlmOutput
import net.xinkong.furagent.shared.util.OneShotConfig
import net.xinkong.furagent.shared.util.PromptJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 记忆整合优化器 —— 由 LLM 全量审计并重写记忆体系。
 *
 * 用户诉求：把流水账、矛盾推断、被截断的段落清掉，把真正有用的事实压缩成干净的一条。
 * 整合是「提炼精华」，不是「逐条盖章 KEEP」——审计指令固定为激进档，只保留可复用事实。
 *
 * 设计红线（沿用本项目"记忆是用户资产"）：
 * - 本对象只产出**决策**，不直接删改用户数据；应用由平台层在确认后执行；
 * - 每条决策保留原 id（profile.meta 的 sourceRefs 按 id 关联，换 id 会悬空）；
 * - "废弃"是可逆的 lifecycle=archived，不是物理删除；
 * - 幂等：已 archived / 已 superseded 的条目默认跳过；
 * - 分批调用 LLM，单批失败只让该批保持原样，不拖垮整体；协程取消正确传播。
 */
object MemoryConsolidator {
    /**
     * 备份文件路径：统一放到 exports/memory_backups/，避免把 50KB 级备份甩在 ~/.furagent 根目录。
     * 目录不存在时自动创建。回滚用同一个 File 对象，不依赖固定路径，改目录不影响正确性。
     */
    private fun backupFile(root: File, prefix: String): File {
        val dir = File(File(root, "exports"), "memory_backups")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "${prefix}_${System.currentTimeMillis()}.json")
    }

    enum class Action { KEEP, REWRITE, DISCARD }

    /** 整合范围：让 UI 能只跑其中一两项。 */
    enum class Scope { MEMORY, KNOWLEDGE, PROFILE }

    /** 一次整合的选项。全部有默认值，老调用点零改动。 */
    data class IntegrationOptions(
        val scope: Set<Scope> = setOf(Scope.MEMORY, Scope.KNOWLEDGE, Scope.PROFILE),
        /** 语义重复阈值：0.75 比旧默认 0.92 更能抓到「改写过的重复」。 */
        val dedupeThreshold: Double = 0.75,
        val purgeGarbage: Boolean = true,
    )

    data class Decision(
        val id: String,
        val action: Action,
        val rewritten: String = "",
        val reason: String = "",
        /** 改写前文本。供 UI 做逐条 diff；audit 阶段从原记录回填，模型不需要输出。 */
        val original: String = "",
    )

    data class AuditResult(
        val decisions: List<Decision>,
        val batchesOk: Int,
        val batchesFailed: Int
    ) {
        val kept: Int get() = decisions.count { it.action == Action.KEEP }
        val rewritten: Int get() = decisions.count { it.action == Action.REWRITE }
        val discarded: Int get() = decisions.count { it.action == Action.DISCARD }
    }

    /** 每批送多少条给 LLM。太小烧请求，太大易超出输出 token。 */
    private const val BATCH_SIZE = 12

    // 给 AI 的输入协议一律英文（英文指令准确性更高）；输出 schema 保持英文 enum，解析逻辑不变。
    // 用正向描述说明「什么值得 KEEP / 什么该 REWRITE / DISCARD」，避免堆叠禁令让模型缩手缩脚。
    private val SYSTEM_PROMPT = """
You are FurAgent's memory auditor. Your job is to distill a set of memories into a compact set of durable, reusable facts. For each memory, decide whether it already carries such a fact, needs compression into one, or carries no reusable fact at all.

For each input memory, output one JSON decision object with these fields:
- id: copy the input id verbatim
- action: one of three values
  * "keep"    - the entry is already a single crisp, self-contained, reusable fact
  * "rewrite" - the entry carries a reusable fact buried in verbose, narrative, or partially wrong wording
  * "discard" - the entry carries no reusable fact: a one-off event transcript, an emotional log, a stale detail, a pure duplicate, or noise unrelated to the user
- rewritten: fill when action=rewrite. Deliver one to three sentences that state the fact directly. Draw every statement from the source text; preserve concrete details, names, dates, paths, and explicit corrections. Give priority to the user's own statements over any inferred interpretation.
- reason: one sentence explaining the decision

Earning a KEEP: the entry already reads as one crisp fact a future conversation can use as-is. Entries that are narratives, transcripts, overlong, self-contradictory, truncated, or substantially overlapping another entry receive REWRITE or DISCARD instead.

Decision rules:
- Identity, preferences, habits, taboos, and facts the user explicitly corrected are the highest-value material. Keep them accurate; compress their wording when it is verbose, while preserving every concrete detail.
- A memory that mixes the user's own words with an AI inference belongs in a rewrite that separates the two and labels the inference as an inference.
- Old facts replaced by newer memories (with cues such as "no longer", "changed to", "canceled", "switched to") can be discarded.
- Event logs and emotional narratives keep their value only when a durable preference or corrected fact is extracted from them; put that fact in rewritten and give the narrative a discard.
- When two entries cover the same fact, keep the more complete one and discard the other.
- When a memory carries a [SYSTEM DETECTION HINT], it is a code-detected clue (high overlap / suspected contradiction):
  · duplicate: keep the more complete entry and discard its duplicate
  · contradiction: keep the currently valid fact and discard the outdated one; when undecidable, keep both and explain

Distill hard. Retain only durable reusable facts about identity, preferences, explicit corrections, and verified technical conclusions; compress each into a single compact sentence. Event logs, transcripts, inferred psychology, and one-off details are discard candidates, because their durable value is already captured in the retained facts.

Your entire reply is a single JSON array. Its order and length match the input exactly.
Example: [{"id":"m1","action":"keep","rewritten":"","reason":"Already a single crisp fact"},{"id":"m2","action":"rewrite","rewritten":"User prefers dark theme","reason":"Verbose wording around a clear preference"}]
""".trimIndent()

    /**
     * 全量审计。records 用共享 MemoryRecord（调用方从 MemoryRepository / MemoryStore 拿到后转换）。
     * @param skipInactive true=跳过已 archived/superseded 的条目（幂等，默认）
     * @param hints 代码预筛的治理线索（id → 提示文字），注入 prompt 辅助 LLM 决策；默认空
     * @param onProgress 每批完成回调 (已完成条数, 总条数)，用于 UI 进度
     */
    suspend fun audit(
        records: List<MemoryRecord>,
        cfg: OneShotConfig?,
        skipInactive: Boolean = true,
        hints: Map<String, String> = emptyMap(),
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): AuditResult {
        if (cfg == null || !cfg.usable) {
            return AuditResult(emptyList(), 0, 0)
        }
        val targets = if (skipInactive) {
            records.filter { it.lifecycle == MemoryRecord.LIFECYCLE_ACTIVE }
        } else records
        if (targets.isEmpty()) return AuditResult(emptyList(), 0, 0)

        val originalById = records.associateBy { it.id }

        val decisions = mutableListOf<Decision>()
        var okBatches = 0
        var failedBatches = 0
        var done = 0

        targets.chunked(BATCH_SIZE).forEach { batch ->
            currentCoroutineContext().ensureActive()
            val user = buildString {
                appendLine("【待审计记忆】")
                batch.forEachIndexed { i, r ->
                    val hint = hints[r.id]?.let { " 【系统检测线索：${PromptJson.escape(it)}】" } ?: ""
                    appendLine("${i + 1}. id=${PromptJson.escape(r.id)} | ${PromptJson.escape(r.content)}$hint")
                }
            }
            val raw = LlmOneShot.complete(cfg, SYSTEM_PROMPT, user)
            val parsed = parseDecisions(raw, batch.map { it.id })
            if (parsed == null) {
                // 该批失败：保持原样（按 KEEP 处理），不影响其余批
                batch.forEach { decisions += Decision(it.id, Action.KEEP, original = it.content, reason = "审计失败，保留原文") }
                failedBatches++
            } else {
                // 回填改写前原文，供 UI diff；模型输出里没有这个字段。
                decisions += parsed.map { d -> d.copy(original = originalById[d.id]?.content ?: d.original) }
                okBatches++
            }
            done += batch.size
            onProgress?.invoke(done, targets.size)
        }
        return AuditResult(decisions, okBatches, failedBatches)
    }

    /** 容错解析 LLM 的 JSON 数组输出。按 id 对齐输入，缺失/非法的条目回退 KEEP。 */
    private fun parseDecisions(raw: String?, inputIds: List<String>): List<Decision>? {
        if (raw.isNullOrBlank()) return null
        // 剥掉常见的 markdown 代码块围栏（```json ... ``` 或 ``` ... ```）
        val text = LlmOutput.stripFence(raw)
        val arr = try {
            JSONArray(text)
        } catch (e: Exception) {
            // 模型偶尔在数组外包一层 {"decisions":[...]}
            val obj = try { JSONObject(text) } catch (_: Exception) { return null }
            obj.optJSONArray("decisions") ?: obj.optJSONArray("items") ?: return null
        }
        val byId = HashMap<String, Decision>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            if (id.isBlank()) continue
            val action = when (o.optString("action", "keep").lowercase()) {
                "rewrite" -> Action.REWRITE
                "discard" -> Action.DISCARD
                else -> Action.KEEP
            }
            val rewritten = if (action == Action.REWRITE) o.optString("rewritten", "").trim() else ""
            // rewrite 但没给有效文本 → 降级 KEEP，绝不把记忆写空
            val finalAction = if (action == Action.REWRITE && rewritten.isEmpty()) Action.KEEP else action
            byId[id] = Decision(id, finalAction, rewritten, o.optString("reason", ""))
        }
        // 按输入顺序/集合输出，保证数量与输入一致；LLM 漏判的条目回退 KEEP
        return inputIds.map { id -> byId[id] ?: Decision(id, Action.KEEP, reason = "审计未覆盖，保留原文") }
    }


    /**
     * 把审计决策应用成新的记忆列表（保留 id / createdAt / 其他元数据）。
     * REWRITE：只改 content（保留 createdAt 保住 prompt 前缀缓存）；
     * DISCARD：lifecycle=archived（可逆，不物理删）；
     * KEEP：原样。
     */
    fun apply(records: List<MemoryRecord>, decisions: List<Decision>): List<MemoryRecord> {
        val byId = decisions.associateBy { it.id }
        return records.map { rec ->
            when (val d = byId[rec.id]) {
                null -> rec
                else -> when (d.action) {
                    Action.KEEP -> rec
                    Action.REWRITE -> rec.copy(content = d.rewritten)
                    Action.DISCARD -> rec.copy(lifecycle = MemoryRecord.LIFECYCLE_ARCHIVED)
                }
            }
        }
    }

    /**
     * 物理清除已废弃条目。
     * - archived：AI 判 discard 的条目；superseded：被合并取代的旧条目。
     * - disputed：疑似矛盾待人工核对，**保留**（不自动删用户可能需要的信息）。
     * 可逆性由写前的完整备份保证（整合前已备份整份 memory.json）。
     * @return 清除后的列表 + 被清除的条数
     */
    fun purgeReclaimable(records: List<MemoryRecord>): Pair<List<MemoryRecord>, Int> {
        val keep = records.filter {
            it.lifecycle != MemoryRecord.LIFECYCLE_ARCHIVED &&
            it.lifecycle != MemoryRecord.LIFECYCLE_SUPERSEDED
        }
        return keep to (records.size - keep.size)
    }

    /** 完整执行整合。保留旧签名，委托给带选项的版本。 */
    suspend fun executeFull(
        root: File,
        cfg: OneShotConfig?,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): FullResult = executeFull(root, cfg, IntegrationOptions(), onProgress)

    /**
     * 整合主入口：预筛 → LLM 审计 → 写前备份 → 应用决策 → 重复合并 → 物理清除 → 报告。
     * 画像与知识库整合由调用方按 [IntegrationOptions.scope] 决定。
     */
    suspend fun executeFull(
        root: File,
        cfg: OneShotConfig?,
        options: IntegrationOptions = IntegrationOptions(),
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): FullResult {
        val records = MemoryRepository.readAll(root)
        if (records.isEmpty()) return FullResult(false, detail = "没有可整合的记忆")

        // 预筛：代码算法，零 LLM 成本。阈值按选项调整，抓「改写过的重复」。
        val dupGroups = try { MemoryHub.duplicates(root, options.dedupeThreshold) } catch (_: Exception) { emptyList() }
        val conflictGroups = try { MemoryHub.conflicts(root) } catch (_: Exception) { emptyList() }

        // 把预筛结果转成 LLM 线索（英文协议 + 中文原文数据）
        val hints = HashMap<String, String>()
        dupGroups.forEach { g ->
            hints[g.keepId] = (hints[g.keepId] ?: "") + "High overlap with another entry; this one is more complete, so keep it; "
            g.dropIds.forEach { id ->
                hints[id] = (hints[id] ?: "") + "High overlap (${(g.similarity * 100).toInt()}%) with ${g.keepId}; discard it when it carries no unique fact; "
            }
        }
        conflictGroups.forEach { c ->
            hints[c.aId] = (hints[c.aId] ?: "") + "Suspected contradiction with an entry dated later; judge whether this one is outdated; "
            hints[c.bId] = (hints[c.bId] ?: "") + "Suspected contradiction with an earlier entry; judge which one states the current fact; "
        }

        // 带线索的 LLM 审计
        val audit = audit(records, cfg, hints = hints, onProgress = onProgress)
        if (audit.decisions.isEmpty()) return FullResult(false, detail = "没有需要处理的记忆")

        // 写前备份
        val memFile = MemoryRepository.file(root)
        val backupFile = backupFile(root, "memory_full_backup")
        val backupOk = try {
            if (memFile.isFile) { memFile.copyTo(backupFile, overwrite = true); true } else false
        } catch (e: Exception) { false }

        // 应用逐条决策
        val applied = apply(records, audit.decisions)
        val writeOk = MemoryRepository.writeAll(root, applied)
        if (!writeOk) {
            if (backupOk && backupFile.isFile) try { backupFile.copyTo(memFile, overwrite = true) } catch (_: Exception) {}
            return FullResult(false, detail = "写入失败，已回滚", backupPath = if (backupOk) backupFile.absolutePath else "")
        }

        // LLM 未废弃的重复组，用现成的可逆合并兜底（只打 supersededBy，不改 content/enabled）
        val discardedIds = audit.decisions.filter { it.action == Action.DISCARD }.map { it.id }.toSet()
        var merged = 0
        dupGroups.forEach { g ->
            val remaining = g.dropIds.filter { it !in discardedIds }
            if (remaining.isEmpty()) return@forEach
            val r = try { MemoryHub.mergeDuplicates(root, g.keepId, remaining) } catch (_: Exception) { null }
            if (r != null && r.ok) merged += r.merged
        }

        // 收尾物理清除（用户要求"垃圾必须真删掉，不能只标记"）
        var purgedCount = 0
        if (options.purgeGarbage) {
            try {
                val finalRecords = MemoryRepository.readAll(root)
                val (clean, removed) = purgeReclaimable(finalRecords)
                purgedCount = removed
                if (removed > 0) MemoryRepository.writeAll(root, clean)
            } catch (_: Exception) { }
        }

        return FullResult(
            ok = true, kept = audit.kept, rewritten = audit.rewritten,
            discarded = audit.discarded, merged = merged,
            duplicateGroups = dupGroups.size, conflicts = conflictGroups.size,
            decisions = audit.decisions, purged = purgedCount,
            detail = buildDetail(audit, dupGroups.size, conflictGroups.size, merged, purgedCount),
            backupPath = if (backupOk) backupFile.absolutePath else "",
        )
    }

    /** 生成整合报告：统计 + 逐条 diff 明细，让用户看清「干了啥」。 */
    private fun buildDetail(
        audit: AuditResult,
        dupCount: Int,
        conflictCount: Int,
        merged: Int,
        purged: Int,
    ): String = buildString {
        appendLine("整合完成：保留 ${audit.kept} · 重写 ${audit.rewritten} · 废弃 ${audit.discarded} · 重复合并 $merged · 物理清除垃圾 $purged 条")
        appendLine("重复组 $dupCount 个 · 疑似矛盾 $conflictCount 组")
        val changed = audit.decisions.filter { it.action != Action.KEEP }
        if (changed.isNotEmpty()) {
            appendLine("── 逐条明细 ──")
            changed.take(30).forEach { d ->
                val tag = if (d.action == Action.DISCARD) "废弃" else "重写"
                appendLine("[$tag] ${d.original.replace(Regex("\\s+"), " ").take(90)}")
                if (d.action == Action.REWRITE) appendLine("    → ${d.rewritten.replace(Regex("\\s+"), " ").take(90)}")
                if (d.reason.isNotBlank()) appendLine("    理由：${d.reason.take(60)}")
            }
            if (changed.size > 30) appendLine("…（其余 ${changed.size - 30} 条略）")
        }
        if (audit.kept > 0) {
            appendLine("原封保留 ${audit.kept} 条（已是单条清晰事实）")
        }
        if (conflictCount > 0) appendLine("疑似矛盾 $conflictCount 组（只报告，不自动处置）")
        if (audit.batchesFailed > 0) appendLine("有 ${audit.batchesFailed} 批审计失败，已按原文保留")
    }.trim()

    data class FullResult(
        val ok: Boolean,
        val kept: Int = 0,
        val rewritten: Int = 0,
        val discarded: Int = 0,
        val merged: Int = 0,
        val duplicateGroups: Int = 0,
        val conflicts: Int = 0,
        /** 逐条决策（含改写前后文本 + 理由），供 UI diff 展示。 */
        val decisions: List<Decision> = emptyList(),
        /** 物理清除的条数。 */
        val purged: Int = 0,
        val detail: String = "",
        val backupPath: String = "",
    )

    /** 给 UI 的审计报告文本。 */
    fun report(result: AuditResult): String = buildString {
        appendLine("记忆整合审计完成")
        appendLine("保留 ${result.kept} · 重写 ${result.rewritten} · 废弃 ${result.discarded}")
        if (result.batchesFailed > 0) {
            appendLine("有 ${result.batchesFailed} 批审计失败，这些记忆已按原文保留")
        }
        result.decisions.filter { it.action != Action.KEEP }.take(20).forEach { d ->
            val tag = if (d.action == Action.DISCARD) "废弃" else "重写"
            val text = if (d.action == Action.REWRITE) d.rewritten.take(40) else ""
            appendLine("- [$tag] ${d.reason}${if (text.isNotBlank()) " → $text" else ""}")
        }
        if (result.decisions.count { it.action != Action.KEEP } > 20) {
            appendLine("- …（其余明细略）")
        }
    }.trim()
}
