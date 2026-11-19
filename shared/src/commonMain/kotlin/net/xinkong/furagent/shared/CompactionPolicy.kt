package net.xinkong.furagent.shared

/**
 * 上下文压缩的触发策略。
 *
 * 之前的问题：压缩只在「轮次截断」或「工具过程超预算」时被动发生，
 * 也就是要等上下文已经塞满、模型开始丢东西了才动手。用户看到的是
 * 「明明还能装，怎么突然就压缩了」，或者反过来「快满了却一直不压」。
 *
 * 这里改成**按用量比例提前收紧预算**：
 *   上一轮用量 60% 以下 → 不动；
 *   60%~75% → 预算打到 85%，让最旧的工具过程先被压掉一点；
 *   75%~90% → 打到 72%；
 *   90% 以上 → 打到 55%，把空间让出来。
 * 压缩时机从「已经爆了」提前到「快满了」，模型看到的历史更稳定，
 * 不会因为某一轮突然被砍掉一大段而跑偏。
 *
 * 纯函数，commonMain 可用，双端共用同一套阈值。
 */
object CompactionPolicy {

    /** 预算收紧后允许的最小值，避免把上下文压得只剩几句话。 */
    const val MIN_BUDGET_K = 8

    /** 上一轮用量低于这个比例时不干预。 */
    const val QUIET_RATIO = 0.60f

    /**
     * @param budgetK 用户设置的上下文预算（千 token）；<=0 表示不限
     * @param lastRatio 上一轮实际用量占比（0..1）
     * @param force 用户点了「立即压缩」
     * @return 本轮实际传给裁剪器的预算（千 token）
     */
    fun proactiveBudgetK(budgetK: Int, lastRatio: Float, force: Boolean): Int {
        if (budgetK <= 0) return 0
        if (force) return (budgetK * 0.5f).toInt().coerceAtLeast(MIN_BUDGET_K)
        val factor = when {
            lastRatio < QUIET_RATIO -> 1.0f
            lastRatio < 0.75f -> 0.85f
            lastRatio < 0.90f -> 0.72f
            else -> 0.55f
        }
        if (factor >= 1.0f) return budgetK
        return (budgetK * factor).toInt().coerceIn(MIN_BUDGET_K, budgetK)
    }

    /** 给日志 / 面板看的一句话说明；不需要收紧时返回空串。 */
    fun reason(budgetK: Int, lastRatio: Float, force: Boolean): String {
        if (budgetK <= 0) return ""
        if (force) return "用户请求立即压缩，预算临时减半"
        return when {
            lastRatio < QUIET_RATIO -> ""
            lastRatio < 0.75f -> "上轮用量 ${(lastRatio * 100).toInt()}%，预算提前收紧到 85%"
            lastRatio < 0.90f -> "上轮用量 ${(lastRatio * 100).toInt()}%，预算提前收紧到 72%"
            else -> "上轮用量 ${(lastRatio * 100).toInt()}%，预算提前收紧到 55%"
        }
    }

    /** 手动「立即压缩」但用户没设预算时的兜底预算（千 token）。 */
    const val FORCE_FALLBACK_BUDGET_K = 64

    /**
     * 一次算出本轮压缩决策——把两端原本各写一遍的「baseBudgetK when 判断 +
     * proactiveBudgetK + reason + trigger」收敛到这里。
     *
     * @param configuredBudgetK 用户设置的上下文预算（千 token），<=0 表示不限
     * @param lastRatio 上一轮实际用量占比（0..1）
     * @param force 用户点了「立即压缩」
     */
    data class Decision(
        val baseBudgetK: Int,
        val effectiveBudgetK: Int,
        val reason: String,
        /** "manual" / "budget"，写进 ContextTrace 的触发来源。 */
        val trigger: String
    )

    fun decide(configuredBudgetK: Int, lastRatio: Float, force: Boolean): Decision {
        val base = when {
            configuredBudgetK > 0 -> configuredBudgetK
            force -> FORCE_FALLBACK_BUDGET_K
            else -> 0
        }
        return Decision(
            baseBudgetK = base,
            effectiveBudgetK = proactiveBudgetK(base, lastRatio, force),
            reason = reason(base, lastRatio, force),
            trigger = if (force) "manual" else "budget"
        )
    }
}
