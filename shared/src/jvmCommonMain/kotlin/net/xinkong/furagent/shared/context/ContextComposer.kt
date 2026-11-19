package net.xinkong.furagent.shared.context

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.util.TokenEstimator

/**
 * 最小可用 Context Composer（Architecture 2.0 · S1）。
 *
 * 只做四件事，多一件都不做：
 *   1. 接收检索候选；
 *   2. 过滤禁用、失效、不适用内容；
 *   3. 按相关性 / 时效性 / 重要性 / 多样性排序；
 *   4. 在 Token 预算内组装，并记录每条被丢弃的原因。
 *
 * 额外输出 [Provenance]——每个片段能追溯到具体 memory ID / diary source / KB document。
 * 没有它，出现错误注入时无法定位是哪一环出的错。
 *
 * 明确不做（后续阶段才引入，写在这里是为了让边界可被审查）：
 *  - 自动推断用户人格；
 *  - 自动修改长期记忆；
 *  - 自动合并冲突事实；
 *  - 自动生成复杂关系图；
 *  - 调用 LLM 对记忆做二次总结。
 *
 * 本对象是纯函数：不读文件、不写文件、不持有状态、不猜用户意图。
 * 输入什么候选就组装什么，排序依据全部来自候选自带的元数据。
 */
object ContextComposer {

    // ---- 输入 / 输出契约 ----

    data class Candidate(
        /** 源 id：m_xxx / d_xxx / diary:日期:序号，用于 provenance 与去重。 */
        val id: String,
        val text: String,
        val scope: String,
        /** 检索相关性，0~1。外部需先把 BM25 / 融合分按本批次最大值归一。 */
        val relevance: Double,
        val updatedAt: Long,
        /** 重要性与来源无关，由调用方给出；未给出时用 [DEFAULT_IMPORTANCE]。 */
        val importance: Double = DEFAULT_IMPORTANCE,
        val enabled: Boolean = true,
        val lifecycle: String = LIFECYCLE_ACTIVE,
        /** pinned=true 表示常驻记忆：不因低相关性被过滤，但仍受预算与去重约束。 */
        val pinned: Boolean = false,
    )

    data class Request(
        val candidates: List<Candidate>,
        val tokenBudget: Int,
        /** 仅用于 provenance 记录本轮问法，不参与推断。 */
        val query: String = "",
    )

    data class ScoreBreakdown(
        val relevance: Double,
        val freshness: Double,
        val importance: Double,
        val diversity: Double,
        val total: Double,
    )

    data class Section(
        val candidate: Candidate,
        val tokens: Int,
        /** 选中时的完整分数分解，provenance 直接复用，避免二次计算导致口径不一致。 */
        val score: ScoreBreakdown,
        /** 人类可读的选中原因，用于排查「为什么塞了这条」。 */
        val selectedBecause: String,
    )

    data class Provenance(
        val id: String,
        val sourceType: String,
        val sourceRef: String,
        val selectedBecause: String,
        val score: ScoreBreakdown,
    )

    data class DropReason(
        val id: String,
        val reason: String,
        val detail: String,
    )

    data class Result(
        val sections: List<Section>,
        val usedTokens: Int,
        val dropped: List<DropReason>,
        val provenance: List<Provenance>,
    ) {
        val injectedIds: List<String> get() = sections.map { it.candidate.id }
    }

    // ---- 常量：改动必须同步评测口径 ----

    const val DEFAULT_IMPORTANCE = 0.5
    const val LIFECYCLE_ACTIVE = "active"

    /** 相关性低于此值视为「不适用」。pinned 候选豁免。
     *  0.30 表示弱于本轮最佳候选 30% 的条目不进上下文——实测这套 58 条案例
     *  里 0.05 形同虚设（零过滤），0.30 才能体现「不适用内容过滤」的职责。 */
    const val MIN_RELEVANCE = 0.30

    /**
     * ContextComposer 当前独立采用 30 天半衰期时间权重，
     * 与 KnowledgeIndex 的 recencyWeight（半衰期 90 天、下限 0.75）
     * 及 Playbook 的时间权重（1/(1+days/30)）不是同一套公式。
     * 未来是否统一由架构收敛阶段决定，不要误以为已存在统一策略。
     */
    const val HALF_LIFE_DAYS = 30.0

    /** 与 MemoryHub 的重复检测阈值保持一致，避免两处对「重复」的定义分叉。 */
    const val DUP_THRESHOLD = 0.92

    private const val W_RELEVANCE = 0.50
    private const val W_FRESHNESS = 0.20
    private const val W_IMPORTANCE = 0.15
    private const val W_DIVERSITY = 0.15

    const val DROP_DISABLED = "DISABLED"
    const val DROP_LIFECYCLE = "LIFECYCLE"
    const val DROP_LOW_RELEVANCE = "LOW_RELEVANCE"
    const val DROP_DUPLICATE = "DUPLICATE"
    const val DROP_BUDGET = "TOKEN_BUDGET"

    // ---- 主入口 ----

    fun compose(request: Request): Result {
        val now = System.currentTimeMillis()
        val dropped = mutableListOf<DropReason>()
        val survivors = mutableListOf<Candidate>()

        // 2) 过滤：只做筛选，不改写 text、不改任何元数据。
        request.candidates.forEach { c ->
            when {
                !c.enabled -> dropped += DropReason(c.id, DROP_DISABLED, "enabled=false")
                c.lifecycle != LIFECYCLE_ACTIVE ->
                    dropped += DropReason(c.id, DROP_LIFECYCLE, "lifecycle=${c.lifecycle}")
                !c.pinned && c.relevance < MIN_RELEVANCE ->
                    dropped += DropReason(
                        c.id, DROP_LOW_RELEVANCE,
                        "relevance=${fmt(c.relevance)} < $MIN_RELEVANCE"
                    )
                else -> survivors += c
            }
        }

        // 去重：完全相同的原文，或 token 集合高度重合的，只保留分数高的那条。
        // 先按「pinned 优先 + 相关性降序」定去留顺序，再逐条入队。
        val ordered = survivors.sortedWith(
            compareByDescending<Candidate> { it.pinned }
                .thenByDescending { it.relevance }
                .thenByDescending { it.updatedAt }
                .thenBy { it.id }
        )
        val unique = mutableListOf<Candidate>()
        val seenTokens = mutableListOf<Set<String>>()
        ordered.forEach { c ->
            val toks = knowledgeTokens(c.text)
            val dupOf = seenTokens.indexOfFirst { sim(toks, it) >= DUP_THRESHOLD }
            if (dupOf >= 0) {
                dropped += DropReason(
                    c.id, DROP_DUPLICATE,
                    "与 ${unique[dupOf].id} 内容重合度 ${fmt(sim(toks, seenTokens[dupOf]))}"
                )
            } else {
                unique += c
                seenTokens += toks
            }
        }

        // 3) 排序：MMR 风格逐条挑选——每次把「与已选内容的差异度」计入分数，
        //    避免同一件事的三条记忆把预算全占掉。
        val selected = mutableListOf<Section>()
        val selectedTokens = mutableListOf<Set<String>>()
        val remaining = unique.toMutableList()
        var used = 0

        while (remaining.isNotEmpty()) {
            val scored = remaining.map { c ->
                val toks = knowledgeTokens(c.text)
                val maxSim = selectedTokens.maxOfOrNull { sim(toks, it) } ?: 0.0
                val b = breakdown(c, now, 1.0 - maxSim)
                b to c
            }
            val best = scored.maxWith(
                compareBy<Pair<ScoreBreakdown, Candidate>> { it.first.total }
                    .thenByDescending { it.second.pinned }
                    .thenBy { it.second.id }
            )
            val (score, c) = best
            val tokens = TokenEstimator.estimate(c.text)

            // 4) 预算：超预算就丢弃并写明原因，不静默截断。
            if (used + tokens > request.tokenBudget) {
                dropped += DropReason(
                    c.id, DROP_BUDGET,
                    "used=$used + need=$tokens > budget=${request.tokenBudget}"
                )
                remaining.remove(c)
                continue
            }

            selected += Section(
                candidate = c,
                tokens = tokens,
                score = score,
                selectedBecause = explain(c, score)
            )
            selectedTokens += knowledgeTokens(c.text)
            used += tokens
            remaining.remove(c)
        }

        return Result(
            sections = selected,
            usedTokens = used,
            dropped = dropped,
            provenance = selected.map { s ->
                Provenance(
                    id = s.candidate.id,
                    sourceType = s.candidate.scope,
                    sourceRef = "${s.candidate.scope}:${s.candidate.id}",
                    selectedBecause = s.selectedBecause,
                    score = s.score,
                )
            }
        )
    }

    /** 把组装结果渲染成可注入 prompt 的文本；provenance 不进 prompt，避免浪费 token。 */
    fun render(result: Result): String = result.sections.joinToString("\n\n") { it.candidate.text }

    // ---- 内部实现 ----

    private fun breakdown(c: Candidate, now: Long, diversity: Double): ScoreBreakdown {
        val ageDays = ((now - c.updatedAt).coerceAtLeast(0L)) / 86_400_000.0
        val freshness = Math.pow(0.5, ageDays / HALF_LIFE_DAYS)
        val rel = c.relevance.coerceIn(0.0, 1.0)
        val imp = c.importance.coerceIn(0.0, 1.0)
        val div = diversity.coerceIn(0.0, 1.0)
        // pinned 记忆的「常驻」语义靠 importance=1.0 表达，不额外加分，
        // 这样排序仍然是同一套公式，便于解释与评测。
        val total = W_RELEVANCE * rel + W_FRESHNESS * freshness +
                W_IMPORTANCE * imp + W_DIVERSITY * div
        return ScoreBreakdown(rel, freshness, imp, div, total)
    }

    private fun explain(c: Candidate, b: ScoreBreakdown): String = buildString {
        if (c.pinned) append("常驻记忆；")
        append("相关性 ${fmt(b.relevance)} / 时效 ${fmt(b.freshness)} / ")
        append("重要性 ${fmt(b.importance)} / 多样性 ${fmt(b.diversity)}")
    }

    private fun knowledgeTokens(text: String): Set<String> =
        KnowledgeIndex.tokenize(text).filter { it.length in 2..16 }.toSet()

    private fun sim(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.intersect(b).size
        val union = a.union(b).size
        return if (union == 0) 0.0 else inter.toDouble() / union
    }

    private fun fmt(x: Double): String = String.format("%.3f", x)
}
