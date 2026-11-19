package net.xinkong.furagent.shared.context

/**
 * 上下文组装流水线（工程包 C · C2-C5 串联）。
 *
 * 定位（依据检查点 1 的审计决定）：
 *   **不是**替换旧 toPromptString 的新渲染器，而是「候选 → 投影 → 去重 → 优先级 → 预算」的
 *   共享流水线，输出带诊断/provenance 的 ContextItem。最终渲染责任仍归旧实现，
 *   从而保住偏好置顶、四组分层、fallback 等经年验证的语义（S1 数据显示 Composer
 *   在预算压力下相关保留率仅 0.414，不足以接管）。
 *
 * 每个阶段独立可测：
 *  [Eligibility] → [Dedup] → [Priority] → [Budget] → [Snapshot]
 *
 * 严格边界：不修改 MemoryRecord / memory.json；ContextItem 是只读投影。
 */
object ContextAssembly {

    data class Report(
        val items: List<ContextItem>,
        val dedupDecisions: List<ContextDeduplicator.Decision>,
        val budget: BudgetPolicy.Decision,
        val provenanceCoverage: Double,
    ) {
        val finalItems: List<ContextItem> get() = items.filter { it.eligible }
    }

    /**
     * 执行组装流水线。
     *
     * @param items 原始候选投影（通常由各 provider 产出，未标记 eligibility）
     * @param budget token 预算上限
     */
    fun assemble(items: List<ContextItem>, budget: Int): Report {
        // 1) Eligibility：已由 provider 标记；这里过滤明显不可用的（用户禁用等由 provider 用 Governance 判定）
        val eligibleCandidates = items.filter { it.eligibility != ContextItem.Eligibility.INELIGIBLE }

        // 2) Dedup：五层去重，只影响最终上下文
        val dedup = ContextDeduplicator.deduplicate(eligibleCandidates)

        // 3) Priority + 4) Budget
        val budgetDecision = BudgetPolicy.allocate(dedup.items, budget)
        val keptIds = budgetDecision.keptIds.toSet()
        val finalItems = dedup.items.map { item ->
            if (item.sourceId in keptIds) item
            else item.copy(eligibility = ContextItem.Eligibility.DEDUPLICATED)
        }

        // provenance 覆盖：每条最终项都有 sourceId + provenance
        val final = finalItems.filter { it.eligible }
        val covered = final.count { it.sourceId.isNotBlank() && it.provenance.isNotBlank() }
        val coverage = if (final.isEmpty()) 1.0 else covered.toDouble() / final.size

        return Report(finalItems, dedup.decisions, budgetDecision, coverage)
    }

    /**
     * 从 MemoryRecord 构造 ContextItem 的便捷投影（只读，不回写原始记忆）。
     * 优先级映射：偏好/事实=P1，项目/日志=P2。
     */
    fun fromMemory(
        record: net.xinkong.furagent.shared.memory.MemoryRecord,
        tokenCost: Int,
    ): ContextItem {
        val (group, priority) = when {
            record.content.startsWith("[偏好]") ->
                ContextItem.GROUP_PREFERENCE to ContextItem.Priority.P1
            record.content.startsWith("[项目]") ->
                ContextItem.GROUP_PROJECT to ContextItem.Priority.P2
            record.content.startsWith("[日志]") ->
                ContextItem.GROUP_LOG to ContextItem.Priority.P2
            record.sessionId.isNotBlank() ->
                ContextItem.GROUP_LOG to ContextItem.Priority.P2
            else -> ContextItem.GROUP_USER_FACT to ContextItem.Priority.P1
        }
        val eligibility = when {
            !record.enabled -> ContextItem.Eligibility.INELIGIBLE
            !net.xinkong.furagent.shared.memory.MemoryPolicy.shouldInject(record.injectMode) ->
                ContextItem.Eligibility.QUERY_ONLY
            record.lifecycle != net.xinkong.furagent.shared.memory.MemoryRecord.LIFECYCLE_ACTIVE ||
                    record.supersededBy.isNotBlank() -> ContextItem.Eligibility.INELIGIBLE
            else -> ContextItem.Eligibility.ELIGIBLE
        }
        return ContextItem(
            sourceType = ContextItem.SOURCE_MEMORY,
            sourceId = record.id,
            content = record.content,
            priority = priority,
            tokenCost = tokenCost,
            provenance = "memory:${record.id}",
            group = group,
            eligibility = eligibility,
            updatedAt = record.createdAt,
        )
    }
}
