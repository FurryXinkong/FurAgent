package net.xinkong.furagent.shared

/**
 * AI 自主任务清单协议。
 *
 * 系统不替 AI 决定要不要继续：开工、推进、停手、等待用户，全部由 AI 自己判断。
 * AI 在回复末尾输出一个 tasks 代码块作为进度快照，系统只把它作为**信息**回注到
 * 下一轮，避免长任务跨轮丢失进度——回注不是命令，AI 可据此继续、改计划或停手。
 *
 * 早期版本用「清单未完成就注入续跑指令」硬推进，再用正则猜「AI 是否在等用户」
 * 来豁免。猜词永远猜不全（等你说话 / 等你说跑 / 等你上机……），且系统本就不该
 * 替 AI 决定何时结束。现已移除硬推进与全部猜词检测：AI 输出文本即本轮结束。
 */
object PlanTasks {

    const val FENCE: String = "```"
    const val MARKER: String = "```tasks"

    enum class Status { PENDING, DOING, DONE }

    /**
     * 一项任务。verify / artifact 可选：
     *  - verify：完成验收条件（命令或判定说明），模型标 [x] 时应已满足；
     *  - artifact：产出物路径，供回读校验与断点恢复定位。
     * 两者为空时完全退化为旧行为（清单只有标题）。
     */
    data class Task(
        val title: String,
        val status: Status,
        val verify: String = "",
        val artifact: String = ""
    )

    /** 注入到系统提示词的执行规范。 */
    val PROTOCOL: String = buildString {
        appendLine("[Autonomous Task Planning & Execution]")
        appendLine("You do not need to wait for the user to give instructions step by step. When you judge a request needs two or more steps, make a plan yourself and push it through continuously:")
        appendLine("1. At the end of this turn's reply, output a task-list code block in the fixed format (one line per step, in execution order):")
        appendLine(MARKER)
        appendLine("- [ ] First step — what to do")
        appendLine("- [ ] Second step — what to do")
        appendLine(FENCE)
        appendLine("Each task may have verification criteria and an artifact on the line below it (indented two spaces, belonging to the task above; the system shows them on replay):")
        appendLine("  verify: a criterion that decides completion, e.g. python -c '...' returns non-empty, file exists, command exit code 0")
        appendLine("  artifact: output path, e.g. ~/.furagent/temp/verify.log")
        appendLine("Both lines are optional; the system falls back to the old handling. For key steps it is recommended to include them, and you must confirm verify is satisfied before marking [x].")
        appendLine("2. Start executing as soon as the list is created: mark the current item [-] and call tools this very turn; a plan is the start of the work, not the end of it.")
        appendLine("3. Mark each finished item [x], then proceed to the next item you can act on. If an item genuinely needs the user's decision, input or authorization, stop and ask via ask_user or plain text instead of guessing. On failure, switch approach and retry first.")
        appendLine("4. Show the updated full list only while items remain unfinished. Once all items are [x], stop emitting the tasks block; a completed list stays complete across later tool calls. Give the user the final answer in text first; the diary write in item 6 comes last and ends the turn.")
        appendLine("5. Mark [x] only when the item is truly done. You decide when the turn ends — the system does not force you to keep going. If unfinished items genuinely wait on the user, end your reply and let them respond.")
        appendLine("6. After all [x], first give the user the final answer in text, then call diary(op=write) as the LAST action to record a work diary (what the user wanted / how you did it / which files changed / result / pitfalls / what to do next). The diary call ends the turn. Pure chit-chat, Q&A, read-only lookups, unfinished mid-task work, and turns where the user asked you to stop or wait need no diary; a user's explicit instruction always overrides this. If you distilled a reusable approach or a pitfall conclusion, store one entry via kb add BEFORE the diary call.")
        appendLine("7. Stop to ask when you genuinely need a user decision or are missing necessary information: call ask_user(question, options) for a user decision (it shows a tappable option card); if information is simply missing, state the blocker in text. In either case answer in text without a task list.")
        appendLine("8. If the user cancels, interrupts, changes requirements, or raises a new task mid-way, terminate the current task immediately: stop all unfinished items of the old list and give the new work its own numbering and progress; first make a brand-new task list per the user's latest intent, then start executing.")
        appendLine("Pure Q&A, single-step operations, and chit-chat need no list — answer directly. The list is the last code block in the reply; keep any closing prose short.")
    }

    private val BLOCK = Regex("```tasks\\s*\\r?\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    private val CHECK = Regex("^\\s*[-*+]\\s*\\[([ xX\\-])\\]\\s*(.*)$")
    private val NUMBERED = Regex("^\\s*\\d+[.)]\\s+(.+)$")

    /** 解析文本里最后一个任务清单块。 */
    fun parse(text: String): List<Task> {
        val last = BLOCK.findAll(text).lastOrNull() ?: return emptyList()
        val lines = last.groupValues[1].lines()
        val VERIFY_META = Regex("""^\s+verify:\s*(.*)$""", RegexOption.IGNORE_CASE)
        val ARTIFACT_META = Regex("""^\s+artifact:\s*(.*)$""", RegexOption.IGNORE_CASE)
        val checked = mutableListOf<Task>()
        for (raw in lines) {
            // 元数据行归属「上一项 checkbox」（verify/artifact 写在任务下方）
            val vm = VERIFY_META.matchEntire(raw)
            if (vm != null) {
                if (checked.isNotEmpty()) checked[checked.lastIndex] =
                    checked.last().copy(verify = vm.groupValues[1].trim())
                continue
            }
            val am = ARTIFACT_META.matchEntire(raw)
            if (am != null) {
                if (checked.isNotEmpty()) checked[checked.lastIndex] =
                    checked.last().copy(artifact = am.groupValues[1].trim())
                continue
            }
            val m = CHECK.matchEntire(raw) ?: continue
            val status = when (m.groupValues[1]) {
                "x", "X" -> Status.DONE
                "-" -> Status.DOING
                else -> Status.PENDING
            }
            val title = m.groupValues[2].trim()
            if (title.isEmpty()) continue
            checked.add(Task(title, status))
        }
        if (checked.isNotEmpty()) return checked
        // 兼容模型偶尔输出编号清单：没有 checkbox 时按待办解析，
        // 否则清单在气泡（被 strip）和进度条（parse 为空）里双双消失。
        return lines.mapNotNull { raw ->
            val m = NUMBERED.matchEntire(raw) ?: return@mapNotNull null
            val title = m.groupValues[1].trim()
            if (title.isEmpty()) null else Task(title, Status.PENDING)
        }
    }

    /**
     * 从历史里倒序找最近一份「尚未全部完成」的清单。
     * 全部完成则返回空，避免下一轮又被旧清单牵着走。
     */
    fun latestFrom(historyTexts: List<String>): List<Task> {
        for (i in historyTexts.indices.reversed()) {
            val tasks = parse(historyTexts[i])
            if (tasks.isNotEmpty()) {
                // 更新的清单已完成：旧清单已被取代，不能倒序把旧的未完成项翻回来。
                return if (hasPending(tasks)) tasks else emptyList()
            }
        }
        return emptyList()
    }

    /**
     * 供聊天页常驻进度条使用：取会话里**最近一份**任务清单。
     *
     * 与 [latestFrom] 的区别：最近这份即使已全部完成也照样返回，让进度条显示
     * 「✓ 全部完成」而不是突然消失；是否收起由用户点关闭决定。早期实现遇到
     * 全完成就返回空，加上只扫最后 40 条消息，导致任务执行到一半 UI 凭空消失。
     *
     * 从后往前扫历史（上限 800 条），因为一轮并行工具会产生大量
     * tool_call / tool_result，固定窗口很容易把带清单的 assistant 消息挤出去。
     */
    fun latestForUi(historyTexts: List<String>): List<Task> {
        // 1. 最近一份清单决定「当前任务的标题集合与顺序」——避免把上一次任务的旧项混进来。
        var newest: List<Task> = emptyList()
        var scanned = 0
        for (i in historyTexts.indices.reversed()) {
            if (scanned++ >= 800) break
            val t = parse(historyTexts[i])
            if (t.isNotEmpty()) { newest = t; break }
        }
        if (newest.isEmpty()) return emptyList()

        // 2. 按标题聚合每项「最新一次出现的状态」。
        //    模型有时某轮只列部分项、或把已完成的项又写回未完成，取最新能反映真实进度，
        //    进度条才会随执行逐渐推进，而不是只在最后一条全勾清单里突然 100%。
        val latestByTitle = LinkedHashMap<String, Status>()
        val everDone = HashSet<String>()
        scanned = 0
        for (i in historyTexts.indices) {
            if (scanned++ >= 800) break
            for ((title, status) in parse(historyTexts[i])) {
                latestByTitle[title] = status
                if (status == Status.DONE) everDone.add(title)
            }
        }
        return newest.map { t ->
            val status = latestByTitle[t.title] ?: t.status
            // 完成是单调的：历史任一份清单里曾标完成的项，不因某轮漏写/状态漂移而退回。
            if (t.title in everDone) t.copy(status = Status.DONE)
            else t.copy(status = status)
        }
    }

    /** 把进度快照回注到下一轮；纯信息，是否继续由 AI 自己判断。 */
    fun toPrompt(tasks: List<Task>): String = buildString {
        appendLine("[Task Progress Snapshot · auto-injected, informational only]")
        appendLine("This is the latest task-list state from this session, for reference only. It is informational context: you decide whether to continue, pause, wait for the user, or change the plan, based on the user's latest message and your own judgment.")
        tasks.forEachIndexed { i, t ->
            val mark = when (t.status) {
                Status.DONE -> "done"
                Status.DOING -> "in progress"
                Status.PENDING -> "pending"
            }
            appendLine("${i + 1}. [$mark] ${t.title}")
            if (t.verify.isNotBlank()) appendLine("   verify: ${t.verify}")
            if (t.artifact.isNotBlank()) appendLine("   artifact: ${t.artifact}")
        }
    }

    /**
     * 本轮该注入什么「进度快照」——只陈述事实，不命令续跑、不猜用户意图。
     *
     * 用户发了新消息后 AI 又输出了清单 → 回注那份最新清单；
     * 否则历史里还有未完成清单 → 也只回注快照，并说明用户有新消息，
     * 由 AI 自己判断是继续、改计划还是停手（不再用词表猜「继续 / 变更」）。
     */
    fun resumePrompt(history: List<Pair<String, String>>): String {
        val lastUserIdx = history.indexOfLast { it.first == "user" }
        val afterUser = if (lastUserIdx >= 0) history.drop(lastUserIdx + 1) else history
        val fresh = afterUser.asReversed().firstOrNull {
            it.first == "assistant" && parse(it.second).isNotEmpty()
        }
        if (fresh != null) {
            val t = parse(fresh.second)
            return if (hasPending(t)) toPrompt(t) else ""
        }
        val ongoing = latestFrom(history.filter { it.first == "assistant" }.map { it.second })
        if (ongoing.isEmpty()) return ""
        return buildString {
            appendLine("[Task Progress Snapshot · auto-injected, informational only]")
            appendLine("An earlier task list in this session still has unfinished items, and the user has sent a new message since. Judge for yourself whether to continue, revise, or abandon it based on what the user actually said — this is context, not an instruction.")
            ongoing.forEachIndexed { i, t ->
                val mark = when (t.status) {
                    Status.DONE -> "done"
                    Status.DOING -> "in progress"
                    Status.PENDING -> "pending"
                }
                appendLine("${i + 1}. [$mark] ${t.title}")
            }
        }
    }

    /** 把清单块从展示文本里移除（供 UI 单独渲染清单卡片）。 */
    fun strip(text: String): String = BLOCK.replace(text, "").trim()

    /**
     * 流式专项：移除**尚未闭合**的 tasks 块。
     *
     * [strip] 依赖闭合的 ```，模型正在逐字输出清单时匹配不上，
     * 气泡会把 ` ```tasks - [ ] ... ` 原文逐帧显示出来。
     * 这里只截断最后一个未闭合块，已闭合的交给 [strip]。
     */
    fun stripStreaming(text: String): String {
        val start = text.lastIndexOf(MARKER)
        if (start < 0) return text
        val close = text.indexOf(FENCE, start + MARKER.length)
        return if (close < 0) text.substring(0, start).trimEnd() else text
    }

    fun hasPending(tasks: List<Task>): Boolean = tasks.any { it.status != Status.DONE }
}
