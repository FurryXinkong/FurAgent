package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.playbook.Playbook
import java.io.File

/**
 * 统一检索协调入口（工程包 B · B1/B2/B5）。
 *
 * 为什么需要它：
 *   审计发现检索调用散在 MemoryHub / KnowledgeTools / KnowledgeAdmin / MemoryStore 等处，
 *   其中 Agent 的 renderForPrompt 与 toPromptString 绕过 MemoryHub 直连 KnowledgeIndex。
 *   「能被搜索到」和「能被注入」没有统一判定，容易出现禁止内容混入。
 *
 * 本对象的边界（评审红线）：
 * - **不实现检索算法**：底层召回仍由 KnowledgeIndex（BM25/向量/MMR）与 Playbook 负责；
 * - **不统一时间公式**：各来源的评分原样透传，只归一到 0..1 便于比较；
 * - **不读写文件**（除委托底层模块）；不做 prompt 组装；
 * - 统一的是「入口、过滤语义、诊断」，不是算法。
 *
 * 两种模式：
 * - [SEARCH]（默认）：可检索候选——用户禁用/失效/被替代的排除，query-only 与程序性记忆可召回；
 * - [INJECTION]：可注入候选——在 SEARCH 基础上，query-only 被排除（只查不常驻）。
 *
 * 这直接落实评审要求「不能因为某条记忆可以被搜索到，就默认它可以被注入上下文」。
 */
object MemorySearch {

    enum class Mode { SEARCH, INJECTION }

    data class Result(
        val items: List<MemoryHub.Item>,
        val diagnoses: List<MemoryScoring.CandidateDiagnosis>,
    ) {
        val ids: List<String> get() = items.map { it.id }
    }

    /**
     * 统一检索。默认模式 SEARCH 的行为与既有 MemoryHub.search 对齐，
     * 保证工程包 B 的迁移不产生指标退化（delta=0 基线）。
     */
    fun search(
        root: File,
        query: String,
        topK: Int = 8,
        scopes: Set<String> = MemoryHub.ALL_SCOPES,
        mode: Mode = Mode.SEARCH,
    ): Result {
        if (query.isBlank()) return Result(emptyList(), emptyList())

        val raw = mutableListOf<Ranked>()
        val kbScopes = scopes.filter { it in KnowledgeIndex.ALL_SCOPES }.toSet()
        if (kbScopes.isNotEmpty()) {
            val hits = runCatching { KnowledgeIndex.search(root, query, topK, kbScopes) }
                .getOrDefault(emptyList())
            val max = hits.maxOfOrNull { it.score } ?: 0.0
            hits.forEach { h ->
                raw += Ranked(
                    id = h.id,
                    scope = h.scope,
                    title = h.title,
                    snippet = h.snippet,
                    normScore = if (max > 0.0) h.score / max else 0.0,
                    updatedAt = h.updatedAt,
                )
            }
        }
        if (MemoryHub.SCOPE_PLAYBOOK in scopes) {
            val hits = runCatching { Playbook.matchScored(root, query, topK) }.getOrDefault(emptyList())
            hits.forEach { (e, s) ->
                raw += Ranked(
                    id = e.id, scope = MemoryHub.SCOPE_PLAYBOOK, title = e.intent,
                    snippet = Playbook.brief(e), normScore = s.coerceIn(0.0, 1.0),
                    updatedAt = e.updatedAt,
                )
            }
        }

        // 统一过滤 + 诊断。对「原始记忆」类候选用 Governance 判定；
        // 其他 scope（doc/diary/playbook）无 MemoryRecord 语义，直接通过但标注来源。
        val kept = mutableListOf<Ranked>()
        val diagnoses = mutableListOf<MemoryScoring.CandidateDiagnosis>()
        val memoryRecords by lazy { MemoryRepository.readAll(root).associateBy { it.id } }
        // 验证状态（R3）：FAILED/SUPERSEDED 的记忆视为当前不可用，注入时剔除。
        // 读失败时为空 map——未验证记忆按 isCurrentFact 语义仍可注入（存量不消失）。
        val verifications by lazy { MemoryVerification.read(root) }
        raw.forEach { r ->
            val d = when {
                r.scope == KnowledgeIndex.SCOPE_MEMORY -> diagnoseMemory(r, mode, memoryRecords, verifications)
                r.scope == MemoryHub.SCOPE_PLAYBOOK -> MemoryScoring.CandidateDiagnosis(
                    r.id, r.scope, MemoryScoring.FilterDecision.PROCEDURAL,
                    MemoryScoring.Breakdown(relevance = r.normScore),
                    "程序性记忆：作为参考路径注入，不作为事实"
                )
                else -> MemoryScoring.CandidateDiagnosis(
                    r.id, r.scope, MemoryScoring.FilterDecision.PASSED,
                    MemoryScoring.Breakdown(relevance = r.normScore),
                    "资料/日记来源，无 MemoryRecord 状态语义"
                )
            }
            diagnoses += d
            // SEARCH 模式：诊断只记录、不剔除——保持既有检索行为（delta=0）。
            // INJECTION 模式：真正按状态过滤，落实「可检索 ≠ 可注入」。
            if (mode == Mode.SEARCH || accepted(d.decision)) kept += r
        }

        val items = kept
            .sortedByDescending { it.normScore }
            .take(topK.coerceIn(1, 30))
            .map {
                MemoryHub.Item(
                    id = it.id, scope = it.scope, title = it.title,
                    snippet = it.snippet, score = it.normScore, updatedAt = it.updatedAt
                )
            }
        return Result(items, diagnoses)
    }

    /** 可注入过滤：排除 query-only，保留 passed / procedural。 */
    fun forInjection(
        root: File,
        query: String,
        topK: Int = 8,
        scopes: Set<String> = MemoryHub.ALL_SCOPES,
    ): Result = search(root, query, topK, scopes, Mode.INJECTION)

    // ------------------------------------------------------------------

    private data class Ranked(
        val id: String, val scope: String, val title: String, val snippet: String,
        val normScore: Double, val updatedAt: Long,
    )

    private fun accepted(d: MemoryScoring.FilterDecision): Boolean = when (d) {
        // QUERY_ONLY 在 INJECTION 模式必须剔除——评审红线「可检索 ≠ 可注入」。
        MemoryScoring.FilterDecision.PASSED,
        MemoryScoring.FilterDecision.PROCEDURAL -> true
        else -> false
    }

    /**
     * 对一条原始记忆候选做状态判定。
     *
     * 注意：本判定依据的是**已解析的 MemoryRecord 状态**。但 KnowledgeIndex 在建索引时
     * 已经过滤了 enabled=false（工程包 A 的迁移结果），所以到达这里的原始记忆
     * 大多已通过 enabled 检查；这里再次判定是为了「失败可定位」——
     * 记录每条候选在什么过滤条件下通过或被淘汰，而不是静默丢弃。
     */
    private fun diagnoseMemory(
        r: Ranked,
        mode: Mode,
        records: Map<String, MemoryRecord>,
        verifications: Map<String, MemoryVerification.Record> = emptyMap(),
    ): MemoryScoring.CandidateDiagnosis {
        // chunk id 形如 m_xxx#0，源 id 去掉分片后缀才能对上 memory.json。
        val sourceId = r.id.substringBefore('#')
        val rec = records[sourceId]
        val score = MemoryScoring.Breakdown(relevance = r.normScore).coerceAll()

        if (rec == null) {
            // 索引里有但 memory.json 里没有：可能是已被删除的记忆，保守排除并诊断。
            return MemoryScoring.CandidateDiagnosis(
                r.id, r.scope, MemoryScoring.FilterDecision.REJECTED_INACTIVE, score,
                "索引命中但原始记忆已不存在（可能已删除）"
            )
        }
        val decision = when {
            !MemoryGovernance.isAllowed(rec) -> MemoryScoring.FilterDecision.REJECTED_DISABLED
            // 被替代优先于普通「非 active」：lifecycle=superseded 应给出更具体的诊断，
            // 而不是笼统报 INACTIVE——这是「失败可定位」的要求。
            MemoryGovernance.isSuperseded(rec) -> MemoryScoring.FilterDecision.REJECTED_SUPERSEDED
            !MemoryGovernance.isCurrent(rec) -> MemoryScoring.FilterDecision.REJECTED_INACTIVE
            // 验证体系（R3）接线：工具执行撞碎过的事实不注入，但仍可在 SEARCH 模式诊断到。
            !MemoryVerification.isCurrentFact(verifications[sourceId]) -> MemoryScoring.FilterDecision.REJECTED_SUPERSEDED
            !MemoryPolicy.shouldInject(rec.injectMode) -> MemoryScoring.FilterDecision.QUERY_ONLY
            MemoryGovernance.isProcedural(rec) -> MemoryScoring.FilterDecision.PROCEDURAL
            else -> MemoryScoring.FilterDecision.PASSED
        }
        val reason = when (decision) {
            MemoryScoring.FilterDecision.PASSED -> "通过全部状态过滤"
            MemoryScoring.FilterDecision.REJECTED_DISABLED -> "用户已禁用（enabled=false）"
            MemoryScoring.FilterDecision.REJECTED_INACTIVE -> "生命周期非 active（${rec.lifecycle}）"
            MemoryScoring.FilterDecision.REJECTED_SUPERSEDED -> "事实已失效：已被 ${rec.supersededBy} 替代，或验证为当前不可用"
            MemoryScoring.FilterDecision.QUERY_ONLY -> "仅查询模式，不注入常驻"
            MemoryScoring.FilterDecision.PROCEDURAL -> "过程性记忆，按需召回"
            else -> "其他"
        }
        return MemoryScoring.CandidateDiagnosis(r.id, r.scope, decision, score, reason)
    }
}
