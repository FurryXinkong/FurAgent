package net.xinkong.furagent.shared.memory

/**
 * 会话摘要质量门控（R2）。
 *
 * 问题背景：真实使用中发现大量「推测型摘要」——含「可能 / 似乎 / 大概 / 状态偏…」，
 * 没有工作对象、没有结论、没有来源。它们占用检索资源却不提供可复用的信息价值。
 *
 * 本对象把「事实型 / 推测型」的判定收敛为共享纯函数，双端摘要器统一调用：
 *  - [buildFactPrompt]：要求模型输出可执行、可追溯的事实型摘要；
 *  - [isFactQuality]：摘要落盘前的守门——推测型一律拒绝作为事实记忆。
 *
 * 原则：摘要不能把推测升级成事实。没有证据就降低可信度，甚至不生成。
 */
object SummaryGuard {

    /** 推测性措辞——出现即判定为非事实型，不作为事实记忆落盘。 */
    private val SPECULATIVE_MARKERS = listOf(
        "可能", "似乎", "大概", "也许", "或许", "估计", "应该是", "看起来", "状态偏", "倾向于", "好像",
        "处于调试", "处于排查", "正在优化", "过程中",
        // 英文推测措辞（英文系统下摘要用英文生成）
        "maybe", "perhaps", "probably", "seems", "appears to", "likely", "might be", "could be", "possibly"
    )

    /** 事实型摘要应包含的结构要素（用于 prompt 与质量检查）。 */
    private val FACT_ELEMENTS = listOf("已完成", "结论", "未解决", "下一步", "结果", "已修", "已定位",
        "completed", "conclusion", "unresolved", "next step", "result", "fixed", "identified")

    /** 结尾截断/未完结的措辞——这类摘要句子不完整，占检索位却不可用。 */
    private val TRUNCATED_TAIL = listOf("…", "...", "未完", "待续", "etc", "等等", ":", "：", ",", "，", "、", "下回", "后续再说")

    /**
     * 零信息量的模板套话。
     *
     * 真实落盘样本全是这类："Completed work on X using Y"、"Work subject: ..., Completed ..."。
     * 它们有「已完成 / result」等结构词，能通过旧的 FACT_ELEMENTS 检查，
     * 但没有工作对象、具体数值或结论，不可复用。命中即拒绝落盘。
     */
    private val EMPTY_TEMPLATES = listOf(
        "completed work on", "work subject:", "work on the", "completed updates to",
        "completed shell", "completed package", "completed checks on", "completed cross-platform",
        "completed per-instance", "completed gh_api", "key conclusions are limited to",
        "with basic info reviewed", "using shell tools", "using powershell commands",
        "完成了相关工作", "完成了相关操作", "完成了相关工作，", "工作主题：", "主要完成了"
    )

    data class Verdict(
        val accepted: Boolean,
        val reason: String,
    )

    /**
     * 判定一条摘要是否可作为事实记忆落盘。
     * 规则：含推测措辞 → 拒绝；过短（<12 字）→ 拒绝；纯泛化无信息 → 拒绝。
     */
    fun check(summary: String): Verdict {
        val s = summary.trim()
        if (s.length < 12) return Verdict(false, "摘要过短，信息量不足")
        val template = EMPTY_TEMPLATES.firstOrNull { s.contains(it, ignoreCase = true) }
        if (template != null) return Verdict(false, "零信息量模板套话「$template」，没有具体结论")
        val speculative = SPECULATIVE_MARKERS.firstOrNull { s.contains(it, ignoreCase = true) }
        if (speculative != null) return Verdict(false, "含推测措辞「$speculative」，不能作为事实记忆")
        // 结尾截断：句子没说完（停在省略号/冒号/逗号/连接词），信息不完整。
        if (TRUNCATED_TAIL.any { s.endsWith(it) }) {
            return Verdict(false, "摘要结尾截断（句子未完结），信息不完整")
        }
        // 关键词堆砌：用顿号/逗号分隔的短片段过多，且没有一句话结论 —— 典型「识别/找重复/专用模型/费用几百…」。
        val fragments = s.split("[、,，/；;]".toRegex()).map { it.trim() }.filter { it.isNotEmpty() }
        if (fragments.size >= 4 && fragments.averageOfFragmentsLength() <= 6 &&
            !FACT_ELEMENTS.any { s.contains(it, ignoreCase = true) }) {
            return Verdict(false, "疑似关键词堆砌（${fragments.size} 个短片段、无结论句），信息量低")
        }
        // 至少要有工作对象或结构化要素之一，否则是空泛描述
        val hasStructure = FACT_ELEMENTS.any { s.contains(it, ignoreCase = true) }
        val hasEvidence = s.contains("/") || s.contains(":") || s.contains("：") || s.contains("MCP") ||
                s.contains("Kotlin") || s.contains("Java") || s.contains("HTTP")
        if (!hasStructure && !hasEvidence && s.length < 30) {
            return Verdict(false, "无工作对象或证据来源，属于空泛描述")
        }
        return Verdict(true, "事实型摘要")
    }

    private fun List<String>.averageOfFragmentsLength(): Double =
        if (isEmpty()) 0.0 else sumOf { it.length }.toDouble() / size

    /**
     * 事实型摘要的 prompt 模板。
     * 明确要求：工作对象 / 已完成 / 关键结论 / 未解决 / 证据来源 / 下一步；
     * 明确禁止：推测措辞、把不确定内容写成事实。
     */
    fun buildFactPrompt(signals: String): String = buildString {
        append("Write one short label for this session, in the same language as the statements below. ")
        append("The label names the concrete work subject and its concrete result: what changed, which value/path/version was established, or what was verified. ")
        append("Use specifics from the statements (names, numbers, file paths, outcomes). ")
        append("A label made of generic phrasing such as 'completed work on X using Y' carries no information. ")
        append("One sentence, at most 40 words, no explanation, no line breaks.\n\n")
        append(signals)
    }
}
