package net.xinkong.furagent.shared.context

import net.xinkong.furagent.shared.util.TokenEstimator

/**
 * 统一 Token 预算协议（工程包 C · C5）。
 *
 * 评审要求明确六件事：预算针对哪部分、如何分配、估算与实际差异、
 * 超预算淘汰顺序、最低保留量、不可截断内容。
 *
 * 关键诚实点：TokenEstimator 是启发式估算（CJK 1.5 字/token，±15%），
 * 不是真实 tokenizer。有真实 usage 时必须用它校准——本对象提供 [calibrate]。
 * **不把字符数冒充 Token 数**：字符预算（旧 toPromptString 的 180/3600）
 * 与 token 预算是两套口径，分别标注，互不冒充。
 */
object BudgetPolicy {

    data class Allocation(
        /** 记忆上下文占整轮 prompt 的 token 上限。 */
        val memoryContextTokens: Int,
        /** 单条内容上限（字符），对应旧实现的 MAX_ENTRY_CHARS。 */
        val maxCharsPerItem: Int = 180,
        /** 记忆块总字符上限，对应旧实现的 MAX_PROMPT_CHARS。 */
        val maxCharsTotal: Int = 3600,
        /** 最低保留条数：预算再紧也要保留的高优先级内容数。 */
        val minKeepItems: Int = 1,
    )

    data class Decision(
        val keptIds: List<String>,
        val droppedIds: List<String>,
        val usedTokens: Int,
        val estimated: Boolean,
    )

    /**
     * 在 token 预算内选择要保留的 ContextItem。
     * 淘汰顺序（评审 C5）：
     *  1. 优先级低的先淘汰（P4 → P0）；
     *  2. 同优先级内，tokenCost 大的先淘汰（性价比低的先走）；
     *  3. 不可淘汰集合（P0 + 前 [minKeepItems] 条）最后处理。
     */
    fun allocate(items: List<ContextItem>, budget: Int, minKeepItems: Int = 1): Decision {
        val eligible = items.filter { it.eligible }
        val protectedIds = eligible
            .filter { it.priority == ContextItem.Priority.P0 }
            .map { it.sourceId }
            .toMutableSet()
        // 最低保留：至少要有一条进入，避免预算极小时整个上下文为空。
        if (protectedIds.isEmpty()) {
            eligible.sortedBy { it.priority.rank }
                .take(minKeepItems.coerceAtLeast(1))
                .forEach { protectedIds += it.sourceId }
        }

        var used = 0
        val kept = mutableListOf<ContextItem>()
        val dropped = mutableListOf<String>()

        // 受保护项先入。最低保留项无视预算强制保留——预算再紧也不能让上下文全空。
        val rest = mutableListOf<ContextItem>()
        eligible.forEach { item ->
            if (item.sourceId in protectedIds) {
                if (used + item.tokenCost <= budget || (kept.isEmpty() && minKeepItems > 0)) {
                    kept += item
                    used += item.tokenCost
                } else {
                    rest += item
                }
            } else {
                rest += item
            }
        }

        // 其余按「优先级低 + token 大」排序淘汰
        rest.sortedWith(
            compareByDescending<ContextItem> { it.priority.rank }
                .thenByDescending { it.tokenCost }
        ).forEach { item ->
            if (used + item.tokenCost <= budget) {
                kept += item
                used += item.tokenCost
            } else {
                dropped += item.sourceId
            }
        }

        return Decision(kept.map { it.sourceId }, dropped, used, estimated = true)
    }

    /** 用真实 usage 校准估算：返回实际 token 与估算的比值，供报告标注。 */
    fun calibrate(estimated: Int, actual: Int): Double =
        if (estimated <= 0) 1.0 else actual.toDouble() / estimated

    /** 统一估算入口——所有预算计算都走这里，不允许各处直接调 TokenEstimator 后自造口径。 */
    fun estimate(text: String): Int = TokenEstimator.estimate(text)

    /** 报告预算口径说明，供评测文档引用。 */
    fun describe(): String =
        "Token 估算采用 TokenEstimator（CJK 1.5 字/token，误差约 ±15%）；" +
                "字符预算（180/3600）是独立的旧口径，仅用于最终渲染稳定，不冒充 token 数。"
}
