package net.xinkong.furagent.shared.memory

/**
 * 会话摘要的信号压缩逻辑（双端唯一真相源）。
 *
 * 原先手机 SessionSummarizer 和桌面 SessionSummarizer 各写一份，
 * compactPaths / compactCommands / buildSummaryPrompt 逐字相同，
 * Signals 类型与常量也相同——重复实现必然漂移，故统一到这里。
 */
object SessionSummarySignals {

    /**
     * 从会话消息里提取出的摘要信号。
     *
     * [facts] 是会话里的真实结论句（用户目标、助手结论、工具结果），
     * 摘要模型必须看着它们写标签。旧实现只给词频统计，模型没有任何事实可用，
     * 只能编出 "Completed work on X using Y" 这类零信息量的模板套话。
     */
    data class Signals(
        val tools: List<String>,
        val paths: List<String>,
        val commands: List<String>,
        val words: List<String>,
        val facts: List<String> = emptyList()
    )

    private val RE_WHITESPACE = Regex("""\s+""")
    /** 路径摘要的注入预算（两端 SessionSummarizer 共用）。 */
    const val MAX_PATHS_CHARS = 160

    /** 路径按出现次数取前 8，再按目录聚合成紧凑字符串。 */
    fun compactPaths(pathCounts: Map<String, Int>): List<String> {
        val top = pathCounts.entries.sortedByDescending { it.value }.take(8).map { it.key }
        val byDir = LinkedHashMap<String, MutableList<String>>()
        for (p in top) {
            val norm = p.replace('\\', '/')
            val segs = norm.split('/').filter { it.isNotBlank() }
            if (segs.isEmpty()) continue
            val file = segs.last()
            val dir = if (segs.size >= 2) segs[segs.size - 2] else ""
            byDir.getOrPut(dir) { mutableListOf() }.add(file)
        }
        val out = mutableListOf<String>()
        var total = 0
        for ((dir, files) in byDir) {
            val distinct = files.distinct()
            val item = if (dir.isBlank()) distinct.joinToString(",")
            else if (distinct.size == 1) "$dir/${distinct[0]}"
            else "$dir/{${distinct.joinToString(",")}}"
            if (total + item.length > MAX_PATHS_CHARS) break
            out.add(item)
            total += item.length + 1
        }
        return out
    }

    /** 命令去空白/去重/取前 3 条，每条最多 60 字符。 */
    fun compactCommands(commands: List<String>): List<String> =
        commands.map { it.trim().replace(RE_WHITESPACE, " ") }
            .filter { it.isNotBlank() }
            .distinct()
            .take(3)
            .map { if (it.length > 60) it.take(60) + "..." else it }

    /**
     * 事实句上限：摘要模型只需要看到目标 + 结论 + 若干关键结果，
     * 给太多会把 2000 token 的输出预算耗在读取上。
     */
    private const val MAX_FACTS_CHARS = 4000
    private const val MAX_FACTS = 14

    /** 把信号拼成传给摘要模型的 user prompt（事实型模板来自 SummaryGuard）。 */
    fun buildSummaryPrompt(s: Signals): String {
        val signals = StringBuilder()
        if (s.facts.isNotEmpty()) {
            signals.append("Statements from this session:\n")
            var used = 0
            s.facts.take(MAX_FACTS).forEachIndexed { i, f ->
                val line = "- $f\n"
                if (used + line.length > MAX_FACTS_CHARS) return@forEachIndexed
                signals.append(line)
                used += line.length
            }
        }
        if (s.paths.isNotEmpty()) signals.append("Files: ${s.paths.joinToString("、")}\n")
        if (s.commands.isNotEmpty()) signals.append("Commands: ${s.commands.joinToString("；")}\n")
        if (s.tools.isNotEmpty()) signals.append("Tools: ${s.tools.joinToString("、")}\n")
        if (s.words.isNotEmpty()) signals.append("Frequent terms: ${s.words.joinToString("、")}\n")
        return SummaryGuard.buildFactPrompt(signals.toString())
    }

    /** 中文停用词（高频但无信息量）。原来两端各存一份，现收归 shared。 */
    private val STOP_WORDS = setOf(
        "的", "了", "是", "我", "你", "他", "她", "它", "们", "这", "那", "有", "在",
        "和", "与", "就", "都", "也", "还", "但", "而", "或", "被", "把", "给", "让",
        "对", "从", "到", "为", "以", "及", "等", "个", "些", "什么", "怎么", "可以",
        "这个", "那个", "一个", "没有", "不是", "就是", "然后", "因为", "所以", "如果",
        "现在", "已经", "还是", "但是", "而且", "或者", "不过", "只是", "这样", "那样",
        "一下", "一点", "时候", "问题", "东西", "事情", "地方", "方式", "方法", "情况"
    )

    // 注意 不能用原始字符串 """..."""，否则 \u4e00 / \s / \d 会被当字面量。
    private val PATH_REGEX = Regex("[A-Za-z]:\\\\[^\\s\"'<>|*?]+|/[A-Za-z0-9_\\-./]{4,}")
    private val CJK_REGEX = Regex("[\u4e00-\u9fa5]{2,4}")

    /**
     * 从最小消息视图提取工具/路径/命令/高频词信号。
     * 两端 SessionSummarizer 原先逐字重复，现统一在这里算，避免摘要口径漂移。
     */
    fun extractSignals(messages: List<SessionMessageFacts.Message>): Signals {
        val toolCounts = LinkedHashMap<String, Int>()
        val pathCounts = LinkedHashMap<String, Int>()
        val commandList = mutableListOf<String>()
        val wordCounts = LinkedHashMap<String, Int>()

        for (msg in messages) {
            val content = msg.content
            when (msg.type) {
                "tool_call" -> {
                    val lines = content.split("\n", limit = 2)
                    val toolName = lines.getOrNull(0)?.trim().orEmpty()
                    if (toolName.isNotBlank()) {
                        toolCounts[toolName] = (toolCounts[toolName] ?: 0) + 1
                    }
                    val args = lines.getOrNull(1).orEmpty()
                    if (toolName.contains("命令") || toolName.contains("command", true)) {
                        Regex(""""command"\s*:\s*"([^"]+)"""").find(args)?.groupValues?.getOrNull(1)?.let {
                            if (it.isNotBlank()) commandList.add(it.take(80))
                        }
                    }
                    PATH_REGEX.findAll(args).forEach { m ->
                        val p = m.value.replace("\\\\", "\\")
                        if (p.length in 4..200) pathCounts[p] = (pathCounts[p] ?: 0) + 1
                    }
                }
                "text" -> {
                    CJK_REGEX.findAll(content).forEach { m ->
                        val w = m.value
                        if (w !in STOP_WORDS) wordCounts[w] = (wordCounts[w] ?: 0) + 1
                    }
                }
            }
        }

        val tools = toolCounts.entries.sortedByDescending { it.value }.take(8).map { it.key }
        val paths = compactPaths(pathCounts)
        val words = wordCounts.entries
            .filter { it.value >= 2 }
            .sortedByDescending { it.value }
            .take(10)
            .map { it.key }

        return Signals(tools, paths, compactCommands(commandList), words)
    }

    /**
     * 从会话消息里抽取真实结论句，供摘要模型直接引用。
     *
     * 优先级：用户最后一条正文（目标）→ 助手最后两条正文（结论）→
     * 各工具结果里带结果信号的行。全部来自 [SessionMessageFacts.extract]，
     * 双端共用，避免各写一份逐字漂移。
     */
    fun extractFacts(messages: List<SessionMessageFacts.Message>): List<String> =
        SessionMessageFacts.extract(messages, MAX_FACTS, MAX_FACTS_CHARS)
}
