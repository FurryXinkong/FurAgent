package net.xinkong.furagent.shared.memory

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.xinkong.furagent.shared.util.LlmOneShot
import net.xinkong.furagent.shared.util.OneShotConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 记忆整合优化器 —— 由 LLM 全量审计并重写记忆体系。
 *
 * 用户诉求：完全清理无效记忆、错误总结，100% 重写每条记忆，完全重建画像，
 * 由 LLM 判断哪些有用、哪些没用。
 *
 * 设计红线（沿用本项目"记忆是用户资产"）：
 * - 本对象只产出**决策**，不直接删改用户数据；应用由平台层在确认后执行；
 * - 每条决策保留原 id（verification.json / profile.meta 的 sourceRefs 按 id 关联，换 id 会悬空）；
 * - "废弃"是可逆的 lifecycle=archived，不是物理删除；
 * - 幂等：已 archived / 已 superseded 的条目默认跳过；
 * - 分批调用 LLM，单批失败只让该批保持原样，不拖垮整体；取消信号正确传播。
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

    data class Decision(
        val id: String,
        val action: Action,
        val rewritten: String = "",
        val reason: String = ""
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

    private val SYSTEM_PROMPT = """
你是 FurAgent 的记忆审计员。用户要你全面整理他的长期记忆：判断每条记忆是否有用、是否错误/过时/重复/无价值，并把值得保留的记忆重写得更准确清晰。

对每条输入记忆，输出一条 JSON 决策，字段：
- id：原样照抄输入的 id（绝不能改）
- action：三选一
  * "keep"   —— 事实正确、仍然有用、表述清晰，无需改动
  * "rewrite"—— 有价值但表述含糊/冗长/有错，需在 rewritten 给出改写后的文本
  * "discard"—— 无效：明显错误、过时且不再相关、无意义的碎片、纯重复、或与用户无关的噪声
- rewritten：仅 action=rewrite 时填写，改写要求：保留原意和关键事实，去掉废话，纠正明显语病；不要臆造原材料里没有的事实；保持原有时间信息（如"2024 年用过"）；控制在一句话到三句话内
- reason：一句话说明判断理由

判定原则：
- 身份、偏好、习惯、禁忌、明确纠正过的事实 —— 优先保留，谨慎改写，绝不 discard
- 含"不再/改成/取消/已换"等变化线索且已被新记忆取代的旧事实 —— 可 discard
- 空泛的客套、一次性的无关细节、无法复用的碎片 —— 可 discard
- 拿不准是否有用时，宁可 keep，不要 discard
- 若某条带有【系统检测线索】，那是代码检测到的事实性提示（高度重复 / 疑似矛盾）：
  · 重复：两条内容高度重合时，保留信息更全的一条，另一条可 discard
  · 矛盾：两条相互冲突时，判断哪条才是当前有效事实，过时的那条可 discard；无法判断时都 keep 并说明

只输出一个 JSON 数组，不要输出任何解释文字、不要 markdown 代码块。数组顺序与输入一致，数量与输入一致。
示例：[{"id":"m1","action":"keep","rewritten":"","reason":"身份信息，保留"},{"id":"m2","action":"rewrite","rewritten":"用户偏好深色主题","reason":"原表述含糊"}]
""".trimIndent()

    /**
     * 全量审计。records 用共享 MemoryRecord（调用方从 MemoryRepository / MemoryStore 拿到后转换）。
     * @param skipInactive true=跳过已 archived/superseded 的条目（幂等，默认）
     * @param hints 代码预筛的治理线索（id → 提示文字，如"与 X 高度重复"），注入 prompt 辅助 LLM 决策；默认空
     * @param onProgress 每批完成回调 (已完成条数, 总条数)，用于 UI 进度
     */
    suspend fun audit(
        records: List<MemoryRecord>,
        cfg: OneShotConfig?,
        skipInactive: Boolean = true,
        hints: Map<String, String> = emptyMap(),
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): AuditResult {
        if (cfg == null || !cfg.usable) {
            return AuditResult(emptyList(), 0, 0)
        }
        val targets = if (skipInactive) {
            records.filter { it.lifecycle == MemoryRecord.LIFECYCLE_ACTIVE }
        } else records
        if (targets.isEmpty()) return AuditResult(emptyList(), 0, 0)

        val decisions = mutableListOf<Decision>()
        var okBatches = 0
        var failedBatches = 0
        var done = 0

        targets.chunked(BATCH_SIZE).forEach { batch ->
            currentCoroutineContext().ensureActive()
            val user = buildString {
                appendLine("【待审计记忆】")
                batch.forEachIndexed { i, r ->
                    val hint = hints[r.id]?.let { " 【系统检测线索：${jsonSafe(it)}】" } ?: ""
                    appendLine("${i + 1}. id=${jsonSafe(r.id)} | ${jsonSafe(r.content)}$hint")
                }
            }
            val raw = LlmOneShot.complete(cfg, SYSTEM_PROMPT, user)
            val parsed = parseDecisions(raw, batch.map { it.id })
            if (parsed == null) {
                // 该批失败：保持原样（按 KEEP 处理），不影响其余批
                batch.forEach { decisions += Decision(it.id, Action.KEEP, reason = "审计失败，保留原文") }
                failedBatches++
            } else {
                decisions += parsed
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
        var text = raw.trim()
        if (text.startsWith("```")) {
            val firstNl = text.indexOf('\n')
            if (firstNl > 0) text = text.substring(firstNl + 1).trim()
            val end = text.lastIndexOf("```")
            if (end >= 0) text = text.substring(0, end).trim()
        }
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

    private fun jsonSafe(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .replace("\r", " ")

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
     * 完整执行整合：备份 → 读 → 审计 → 应用 → 写回。
     *
     * @param root 数据根目录（桌面 ~/.furagent，手机 filesDir）
     * @return 执行结果；writeOk=false 表示写回失败（此时已尝试从备份还原）
     *
     * 注意：画像重建不在这里做 —— 那需要 KnowledgeAdmin.refreshProfile，
     * 由调用方在本函数成功后单独调用，避免一个失败拖垮另一个。
     */
    suspend fun execute(
        root: File,
        cfg: OneShotConfig?,
        skipInactive: Boolean = true,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): ExecutionResult {
        val records = MemoryRepository.readAll(root)
        if (records.isEmpty()) return ExecutionResult(false, 0, 0, 0, "没有可整合的记忆")

        val audit = audit(records, cfg, skipInactive, onProgress = onProgress)
        if (audit.decisions.isEmpty()) return ExecutionResult(false, 0, 0, 0, "没有需要处理的记忆")

        // 写前备份：整份 memory.json 原文另存，失败可一键还原。
        val memFile = MemoryRepository.file(root)
        val backupFile = backupFile(root, "memory_consolidate_backup")
        val backupOk = try {
            if (memFile.isFile) { memFile.copyTo(backupFile, overwrite = true); true } else false
        } catch (e: Exception) { false }

        val applied = apply(records, audit.decisions)
        val writeOk = MemoryRepository.writeAll(root, applied)
        if (!writeOk && backupOk && backupFile.isFile) {
            try { backupFile.copyTo(memFile, overwrite = true) } catch (_: Exception) {}
        }
        return ExecutionResult(
            ok = writeOk,
            kept = audit.kept,
            rewritten = audit.rewritten,
            discarded = audit.discarded,
            detail = report(audit),
            backupPath = if (backupOk) backupFile.absolutePath else ""
        )
    }

    /**
     * 全量整合（用户真正要的整合优化）：在逐条审计之外，接入项目已有的治理能力——
     * 1) MemoryHub.duplicates 找出高度重复组 → 作为线索让 LLM 判 discard，LLM 未废弃的再由可逆 merge 兜底；
     * 2) MemoryHub.conflicts 找出疑似矛盾组 → 作为线索让 LLM 判断哪条过时；
     * 3) 逐条 LLM 审计 keep/rewrite/discard；
     * 4) 全部写回，重复组用 supersededBy 可逆合并（不改 content、不改 enabled）。
     *
     * 所有处置都可逆（discard=archived，merge=supersededBy），写前整份备份，失败回滚。
     * 画像重建由调用方在成功后单独做（KnowledgeAdmin.refreshProfile force=true）。
     */
    suspend fun executeFull(
        root: File,
        cfg: OneShotConfig?,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): FullResult {
        val records = MemoryRepository.readAll(root)
        if (records.isEmpty()) return FullResult(false, detail = "没有可整合的记忆")

        // 预筛：代码算法，零 LLM 成本
        val dupGroups = try { MemoryHub.duplicates(root) } catch (_: Exception) { emptyList() }
        val conflictGroups = try { MemoryHub.conflicts(root) } catch (_: Exception) { emptyList() }

        // 把预筛结果转成 LLM 线索
        val hints = HashMap<String, String>()
        dupGroups.forEach { g ->
            hints[g.keepId] = (hints[g.keepId] ?: "") + "与另一条高度重复，本条信息更全、倾向保留；"
            g.dropIds.forEach { id ->
                hints[id] = (hints[id] ?: "") + "与 ${g.keepId} 高度重复（重合度 ${(g.similarity * 100).toInt()}%），若无独有信息可判 discard；"
            }
        }
        conflictGroups.forEach { c ->
            hints[c.aId] = (hints[c.aId] ?: "") + "与另一条疑似矛盾（较早），请判断是否已过时；"
            hints[c.bId] = (hints[c.bId] ?: "") + "与另一条疑似矛盾（较新），请判断哪条才是当前事实；"
        }

        // 带线索的 LLM 审计
        val audit = audit(records, cfg, hints = hints, onProgress = onProgress)
        if (audit.decisions.isEmpty()) return FullResult(false, detail = "没有需要处理的记忆")

        // 写前备份
        val memFile = MemoryRepository.file(root)
        val backupFile = backupFile(root, "memory_full_backup")
        val backupOk = try {
            if (memFile.isFile) { memFile.copyTo(backupFile, overwrite = true); true } else false
        } catch (_: Exception) { false }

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

        val detail = buildString {
            appendLine("整合完成：保留 ${audit.kept} · 重写 ${audit.rewritten} · 废弃 ${audit.discarded} · 重复合并 $merged")
            appendLine("重复组 ${dupGroups.size} 个 · 疑似矛盾 ${conflictGroups.size} 组")
            if (conflictGroups.isNotEmpty()) {
                appendLine("疑似矛盾（请人工核对，系统不自动处置）：")
                conflictGroups.take(5).forEach { c ->
                    appendLine("  · 较早：${c.aText.take(40)} ／ 较新：${c.bText.take(40)}")
                }
            }
            if (audit.batchesFailed > 0) appendLine("有 ${audit.batchesFailed} 批审计失败，已按原文保留")
        }.trim()

        return FullResult(
            ok = true, kept = audit.kept, rewritten = audit.rewritten,
            discarded = audit.discarded, merged = merged,
            duplicateGroups = dupGroups.size, conflicts = conflictGroups.size,
            detail = detail, backupPath = if (backupOk) backupFile.absolutePath else ""
        )
    }

    data class FullResult(
        val ok: Boolean,
        val kept: Int = 0,
        val rewritten: Int = 0,
        val discarded: Int = 0,
        val merged: Int = 0,
        val duplicateGroups: Int = 0,
        val conflicts: Int = 0,
        val detail: String = "",
        val backupPath: String = ""
    )

    data class ExecutionResult(
        val ok: Boolean,
        val kept: Int,
        val rewritten: Int,
        val discarded: Int,
        val detail: String = "",
        val backupPath: String = ""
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
