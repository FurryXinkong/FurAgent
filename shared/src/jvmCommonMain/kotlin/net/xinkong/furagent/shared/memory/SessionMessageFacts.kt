package net.xinkong.furagent.shared.memory

/**
 * 从会话消息里抽取「事实句」，供会话摘要与对话级压缩共用。
 *
 * 为什么需要：旧的会话摘要只喂给模型词频统计（read_file / 版本 / 权限），
 * 模型看不到任何实际结论，只能编造 "Completed work on X using Y" 模板句。
 * 这里把会话里的用户目标、助手结论、工具结果原文抽出来，让摘要有据可写。
 *
 * 放在 shared：Android / Desktop 的 SessionSummarizer 需要完全一致的口径。
 */
object SessionMessageFacts {

    /** 摘要器关心的最小消息视图，避免依赖具体平台的 ChatMessage 类型。 */
    data class Message(
        val role: String,
        val type: String,
        val content: String
    )

    private const val MAX_LINE = 220

    /** 结果信号：命中即在工具结果行里保留。 */
    private val RESULT_WORDS = listOf(
        "已", "成功", "失败", "错误", "完成", "写入", "创建", "修改", "删除", "生成", "找到", "结果", "共计", "结论",
        "wrote", "created", "updated", "deleted", "saved", "found", "success", "failed", "error", "done", "passed", "installed", "verified"
    )
    private val ARTIFACT_EXT = listOf(
        ".kt", ".java", ".py", ".js", ".ts", ".json", ".md", ".txt", ".xml", ".kts", ".log", ".apk", ".docx", ".xlsx"
    )
    private val PROCESS_WORDS = listOf("正在", "开始", "准备", "调用工具", "请求中", "loading", "running")

    /**
     * 抽取事实句。顺序：用户最后一条 → 助手最后两条 → 工具结果里得分最高的行。
     *
     * @param limit     最多返回多少条
     * @param maxChars  总字符预算
     */
    fun extract(messages: List<Message>, limit: Int = 14, maxChars: Int = 4000): List<String> {
        val out = mutableListOf<String>()
        var used = 0

        fun add(raw: String) {
            if (out.size >= limit) return
            val s = collapse(raw)
            if (s.isBlank() || s in out || used + s.length > maxChars) return
            out.add(s)
            used += s.length
        }

        // 1) 用户最后一条正文：这次会话要做什么。
        messages.filter { it.role == "user" && it.content.isNotBlank() }
            .takeLast(1).forEach { add(it.content) }

        // 2) 助手最后两条正文：得出的结论。
        messages.filter { it.role == "assistant" && it.type == "text" && it.content.isNotBlank() }
            .takeLast(2).forEach { add(it.content) }

        // 3) 工具结果里的结论行（按信号打分取最好的一条）。
        messages.filter { it.type == "tool_result" || (it.role == "tool" && it.content.isNotBlank()) }
            .forEach { add(bestResultLine(it.content)) }

        // 4) 信号仍不足时，退回用户的前几条正文（目标常在开头就说明）。
        if (out.size < 3) {
            messages.filter { it.role == "user" && it.content.isNotBlank() }
                .take(3).forEach { add(it.content) }
        }
        return out
    }

    /** 从一条工具结果里挑出最像结论的一行，偏向尾部。 */
    fun bestResultLine(content: String): String {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return ""
        var best = ""
        var bestScore = Int.MIN_VALUE
        for ((idx, line) in lines.withIndex()) {
            val score = score(line, idx, lines.size)
            if (score > bestScore) {
                bestScore = score
                best = line
            }
        }
        return if (bestScore > 0) best else ""
    }

    private fun score(line: String, idx: Int, total: Int): Int {
        val low = line.lowercase()
        var s = 0
        if (RESULT_WORDS.any { low.contains(it) }) s += 5
        if (ARTIFACT_EXT.any { low.contains(it) }) s += 3
        if (low.contains("bytes") || low.contains("lines") || low.contains("字节") ||
            low.contains("行") || low.contains("%")) s += 2
        if (low.startsWith('{') || low.startsWith('[')) s -= 6
        if (PROCESS_WORDS.any { low.contains(it) }) s -= 3
        if (idx >= total - 3) s += 2
        return s
    }

    private fun collapse(raw: String): String =
        raw.replace(Regex("""\s+"""), " ").trim().take(MAX_LINE)
}
