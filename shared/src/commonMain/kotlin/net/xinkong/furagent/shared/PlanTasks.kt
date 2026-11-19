package net.xinkong.furagent.shared

/**
 * AI 自主任务清单协议。
 *
 * 系统不再按关键词猜用户意图：要不要规划、何时开工、何时推进下一项，
 * 全部由 AI 自己判断。AI 在回复末尾输出一个 tasks 代码块作为清单，
 * 系统只负责把「上一轮未完成的清单进度」回注到下一轮 system prompt，
 * 避免长任务跨轮丢失进度。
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
        appendLine("2. Start executing as soon as the list is created: mark the current item [-], and you may call tools this very turn — do not stop after only giving a plan.")
        appendLine("3. Mark each finished item [x], then immediately start the next one; do not stop to ask \"shall I continue?\"; on failure, switch approach and retry first.")
        appendLine("4. Show the updated full list only while items remain unfinished. Once all items are [x], stop emitting the tasks block; do not re-send a completed list just because another tool call happened. Do not deliver the final conclusion before the mandatory diary write in item 6.")
        appendLine("5. The system automatically blocks you from ending and continues the run while items remain unfinished, so only mark [x] when truly done; do not mark complete early.")
        appendLine("6. After all [x] and before the final answer, you must call diary(op=write) to record a work diary (what the user wanted / how you did it / which files changed / result / pitfalls / what to do next); this is a hard system requirement — the turn will not end without it. If you distilled a reusable approach or a pitfall conclusion, also store one entry via kb add for future hits.")
        appendLine("7. Only stop to ask when you genuinely need a user decision or are missing necessary information; in that case, do not output a list — just state the blocker.")
        appendLine("8. If the user cancels, interrupts, changes requirements, or raises a new task mid-way, terminate the current task immediately: stop all unfinished items of the old list, do not reuse its numbering or progress; first make a brand-new task list per the user's latest intent, then start executing.")
        appendLine("Pure Q&A, single-step operations, and chit-chat need no list — answer directly. The list must be the last code block in the reply, with no long prose after it.")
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
            for (t in parse(historyTexts[i])) {
                latestByTitle[t.title] = t.status
                if (t.status == Status.DONE) everDone.add(t.title)
            }
        }
        return newest.map { t ->
            val status = latestByTitle[t.title] ?: t.status
            // 完成是单调的：历史任一份清单里曾标完成的项，不因某轮漏写/状态漂移而退回。
            if (t.title in everDone) t.copy(status = Status.DONE)
            else t.copy(status = status)
        }
    }

    /** 把未完成进度回注到下一轮 system prompt。 */
    fun toPrompt(tasks: List<Task>): String = buildString {
        appendLine("[Current Task Progress · auto-injected by system]")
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
        appendLine("Continue from the first unfinished item; do not repeat completed ones. After finishing, update the list per the rules and move to the next item.")
    }

    /**
     * 本轮该注入什么「清单续跑」指令 —— 系统级判定，不靠关键词猜意图。
     *
     * 参数按顺序传 (role, content)。判据只有一条：最后一条用户消息之后
     * 是否已经出现过清单。
     *  - 出现过 → 本轮正在推进这份清单，正常回注进度；
     *  - 没出现但历史里还有未完成清单 → 说明用户发了新输入（取消 / 打断 /
     *    改需求 / 新任务），此时绝不能再无条件说「从第一个未完成项继续执行」，
     *    而是要求模型终止旧清单、重新规划。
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
        // 用户明确说「继续 / 按原计划」时不能再走变更检测，否则每轮都要求重新规划。
        val lastUserText = history.indexOfLast { it.first == "user" }
            .let { if (it >= 0) history[it].second else "" }
        val wantsContinue = Regex("继续|接着|按原计划|照旧|不要停|continue|go ahead|as planned|keep going|carry on", RegexOption.IGNORE_CASE).containsMatchIn(lastUserText) &&
            !Regex("不继续|别继续|停止|取消|换个|改成|重新|cancel|stop|change|instead|restart|different", RegexOption.IGNORE_CASE).containsMatchIn(lastUserText)
        if (wantsContinue) return toPrompt(ongoing)
        return buildString {
            appendLine("[Task Change Detection · auto-injected by system]")
            appendLine("The previous task list is unfinished, but the user gave new input this turn. First decide whether this means cancel, interrupt, changed requirements, or a new task:")
            appendLine("1. If it means cancel/change/new task (most cases): terminate the old list immediately, never execute any unfinished item of it, and do not reuse old progress; output a brand-new list per the user's latest intent and start right away.")
            appendLine("2. Only when the user explicitly says \"continue / go on / as planned\" should you continue with the old list below.")
            appendLine("3. Do not ask the user \"shall I continue\"; act on your judgment. When unsure, treat it as a change.")
            appendLine("旧清单（仅供判断，不代表必须执行）：")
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

    /**
     * 模型是否正在等待用户决策（请示 / 卡点 / 缺信息）。
     * 这种回复即使带了未完成清单也不能机械续跑，否则会吞掉请示。
     */
    fun isWaitingForUser(text: String): Boolean {
        val tail = text.takeLast(400)
        return WAITING.containsMatchIn(tail)
    }

    private val WAITING = Regex(
        "[？?]\\s*$|请确认|请你确认|需要你决定|需要你确认|是否继续|要不要继续|请告诉我|请提供|等待你的|请你选择|" +
            "please confirm|need your decision|need you to decide|should i continue|shall i continue|let me know|please provide|waiting for your|which one do you prefer|choose one",
        RegexOption.IGNORE_CASE
    )

    /**
     * 从 UI 拿到的 assistant 正文列表里判定：AI 是否在等用户答复。
     * 只看最近一条含正文的 assistant 消息（清单可能在更早的消息里），
     * 因为请示语气出现在最后一条回复。供清单横幅显示「等待你的答复」用。
     */
    fun isWaitingForUserInHistory(historyTexts: List<String>): Boolean {
        for (i in historyTexts.indices.reversed()) {
            val t = historyTexts[i].trim()
            if (t.isBlank()) continue
            return isWaitingForUser(t)
        }
        return false
    }

    fun hasBlocks(text: String): Boolean = BLOCK.containsMatchIn(text)

    /** 系统级自动续跑的最大次数，防止模型反复输出同一份未完成清单导致死循环。 */
    const val MAX_AUTO_CONTINUE: Int = 8

    fun hasPending(tasks: List<Task>): Boolean = tasks.any { it.status != Status.DONE }

    /**
     * 清单未完成时由系统注入的续跑指令。
     * 这是硬约束：不依赖模型自律，Agent 循环检测到未完成项就不允许 return。
     */
    fun continuePrompt(tasks: List<Task>): String = buildString {
        val done = tasks.count { it.status == Status.DONE }
        appendLine("[Auto-advance · task list unfinished]")
        appendLine("The list still has unfinished items (${tasks.size} total, $done done); you may not end this turn.")
        appendLine("Continue with the tool calls needed for the first unfinished item.")
        // 关键：要求每个执行轮都刷新进度快照，否则 UI 只会在最后一条回复里看到全勾，
        // 变成「事后诸葛亮」。用紧凑格式避免上下文膨胀。
        appendLine("Append the updated list snapshot at the end of this turn's reply (compact format, one line per item: - [x]/- [ ] + title), marking just-finished items [x]. Include it even if this turn only has tool calls, so progress stays visible in real time.")
        appendLine("Do not repeat completed items; do not ask whether to continue.")
    }
}
