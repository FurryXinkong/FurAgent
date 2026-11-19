package net.xinkong.furagent.shared.context

import net.xinkong.furagent.shared.util.TokenEstimator

/**
 * System Prompt 预算分析器（S0 基础设施）。
 *
 * 目的不是优化，而是**先测量**：在动 Context Composer 之前，
 * 先搞清楚每一轮到底往提示词里塞了多少东西、大头是谁。
 *
 * 刻意复用 [TokenEstimator] 而不是新建 tokenizer：
 *   项目里已有它和 ContextUsageMeter，再造一个是典型的双真相源。
 *   但要明确标注结果**是估算值**——TokenEstimator 基于经验公式（CJK 约 1.5 字/token），
 *   中文误差约 ±15%。有 API 真实 usage 回传时应以真实值为准校准。
 *
 * 本分析器不读文件、不改 Agent 主循环，只处理调用方传入的文本片段。
 */
object PromptBudgetAnalyzer {

    data class Entry(
        val id: String,
        val text: String,
        /** 覆盖清单里的分类；未登记的 id 归为 DYNAMIC 并打 unregistered 标记。 */
        val category: PromptSectionCatalog.Category? = null,
    )

    data class SectionReport(
        val id: String,
        val title: String,
        val category: PromptSectionCatalog.Category,
        val chars: Int,
        val tokens: Int,
        val registered: Boolean,
    )

    data class Report(
        val sections: List<SectionReport>,
        val totalTokens: Int,
        val totalChars: Int,
        val byCategory: Map<PromptSectionCatalog.Category, Int>,
        val unregistered: List<String>,
        val budget: Int,
        val overBudget: Boolean,
        /** 真实 token 是否已校准。false 时所有数值仅为估算。 */
        val calibrated: Boolean = false,
    ) {
        val usageRatio: Double get() = if (budget > 0) totalTokens.toDouble() / budget else 0.0
    }

    /**
     * @param budget 预算上限；0 表示不检查超限
     * @param realUsage 若调用方拿到了 API 返回的真实 usage，传入后总 token 用它覆盖
     */
    fun analyze(
        entries: List<Entry>,
        budget: Int = 0,
        realUsage: Int? = null
    ): Report {
        val reports = entries
            .filter { it.text.isNotBlank() }
            .map { e ->
                val spec = PromptSectionCatalog.of(e.id)
                SectionReport(
                    id = e.id,
                    title = spec?.title ?: e.id,
                    category = e.category ?: spec?.category
                    ?: PromptSectionCatalog.Category.DYNAMIC,
                    chars = e.text.length,
                    tokens = TokenEstimator.estimate(e.text),
                    registered = spec != null,
                )
            }
            .sortedBy { PromptSectionCatalog.of(it.id)?.order ?: Int.MAX_VALUE }

        val byCategory = reports.groupBy { it.category }
            .mapValues { (_, v) -> v.sumOf { it.tokens } }

        val estimatedTotal = reports.sumOf { it.tokens }
        val total = realUsage ?: estimatedTotal
        return Report(
            sections = reports,
            totalTokens = total,
            totalChars = reports.sumOf { it.chars },
            byCategory = byCategory,
            unregistered = reports.filter { !it.registered }.map { it.id },
            budget = budget,
            overBudget = budget > 0 && total > budget,
            calibrated = realUsage != null,
        )
    }

    /** 人类可读的分解表，用于日志与评测报告。 */
    fun format(report: Report): String = buildString {
        appendLine("System Prompt 预算分解" + (if (report.calibrated) "（真实 token）" else "（估算值，误差约 ±15%）"))
        report.sections.forEach { s ->
            val mark = if (s.registered) "" else " [未登记]"
            appendLine(
                String.format(
                    "%-22s %7d tok  %6d 字  %-11s%s",
                    s.id, s.tokens, s.chars, s.category.name.lowercase(), mark
                )
            )
        }
        appendLine("---")
        report.byCategory.forEach { (k, v) ->
            appendLine(String.format("%-22s %7d tok", k.name.lowercase(), v))
        }
        appendLine(String.format("%-22s %7d tok", "TOTAL", report.totalTokens))
        if (report.budget > 0) {
            appendLine(
                "预算 ${report.budget} tok · 使用率 " +
                        String.format("%.1f%%", report.usageRatio * 100) +
                        (if (report.overBudget) " · 已超限" else "")
            )
        }
        if (report.unregistered.isNotEmpty()) {
            appendLine("未登记块：" + report.unregistered.joinToString(", "))
        }
    }.trimEnd()
}
