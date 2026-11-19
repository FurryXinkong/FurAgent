package net.xinkong.furagent.shared.memory

/**
 * 检索评分的统一语义接口（工程包 B · B3）。
 *
 * 职责：定义「评分有哪些维度、各是什么语义、诊断怎么记录」。
 * **不统一具体公式**——评审明确要求「不要为了代码整齐牺牲检索效果」。
 * KnowledgeIndex 的 recencyWeight、Playbook 的时间权重、Composer 的半衰期
 * 各自服务不同目的，是否合并要由评测决定，本轮只统一接口与语义。
 */
object MemoryScoring {

    /**
     * 一条候选的评分分解。各分量语义固定，取值范围统一归一到 0..1。
     * 具体算法由各检索组件填写，MemorySearch 只负责汇总与透传诊断。
     */
    data class Breakdown(
        /** 相关性：与查询的匹配程度。 */
        val relevance: Double = 0.0,
        /** 时效性：时间新鲜度权重（各组件可用不同公式，但必须落在 0..1）。 */
        val recency: Double = 0.0,
        /** 重要性：来源或用户标记的重要性。 */
        val importance: Double = 0.0,
        /** 多样性：与已选内容的差异度，抑制同质化扎堆。 */
        val diversity: Double = 0.0,
    ) {
        fun coerceAll(): Breakdown = Breakdown(
            relevance.coerceIn(0.0, 1.0),
            recency.coerceIn(0.0, 1.0),
            importance.coerceIn(0.0, 1.0),
            diversity.coerceIn(0.0, 1.0),
        )
    }

    /** 过滤决策：每个候选为什么通过或被淘汰。用于「失败可定位」。 */
    enum class FilterDecision {
        /** 通过全部过滤，进入候选。 */
        PASSED,
        /** 用户显式禁用（enabled=false）。 */
        REJECTED_DISABLED,
        /** 事实已失效（lifecycle != active）。 */
        REJECTED_INACTIVE,
        /** 已被替代（supersededBy 非空）。 */
        REJECTED_SUPERSEDED,
        /** 数据来源不在允许范围。 */
        REJECTED_SCOPE,
        /** 低于相关性门槛。 */
        REJECTED_LOW_RELEVANCE,
        /** 本次仅允许查询、不允许注入常驻。 */
        QUERY_ONLY,
        /** 程序性记忆，需专门处理。 */
        PROCEDURAL,
    }

    /**
     * 检索候选的诊断记录。不进入用户 Prompt，只供评测与调试。
     * 回答评审的五个问题：为什么召回 / 来源 / 过滤结果 / 相关性 / 时间权重。
     */
    data class CandidateDiagnosis(
        val id: String,
        val source: String,
        val decision: FilterDecision,
        val breakdown: Breakdown,
        val reason: String,
    ) {
        val passed: Boolean get() = decision == FilterDecision.PASSED ||
                decision == FilterDecision.QUERY_ONLY ||
                decision == FilterDecision.PROCEDURAL
    }
}
