package net.xinkong.furagent.shared.util

import net.xinkong.furagent.shared.data.ChatMessage
import org.json.JSONObject
import java.io.File

/**
 * 会话级上下文压缩。
 *
 * 压「超出轮次上限的整段旧对话」（用户消息、助手回复、工具过程全包），
 * 摘要作为紧跟 system prompt 的**下一条 system 消息**注入。
 *
 * 为什么必须压整段：只压工具过程的话，被轮次截断丢掉的用户目标、约束、决策、
 * 偏好、结论就永远找不回来了，模型只能看到「最近几轮」，长任务必然跑偏。
 *
 * 触发时机完全由外层（用量到阈值 / 用户手动）决定；这里只负责压缩、落盘、恢复。
 */
object ConversationCompactor {

    /** 最近一次压缩失败原因（由 summarize 的各失败分支写入，成功时清空）。 */
    @Volatile var lastError: String? = null

    const val HEADER = "[Compacted conversation - state snapshot]"
    const val FOOTER = "[End snapshot] Resume from Next action; re-read a file when its exact content matters."

    /** 压缩摘要在历史里的消息类型：role=system，UI 显示为灰色摘要条，注入请求时为 system 消息。 */
    const val SUMMARY_TYPE = "compaction"

    /**
     * 手动压缩的独立口径：用户主动点「立即压缩」时按此宽松门槛执行。
     * 自动压缩仍用 AgentConstants.RECENT_KEEP_MESSAGES（10 条完整对话），
     * 那条规则服务的是「只压成熟的旧对话」；套到手动请求上，工具密集型
     * 会话会被无条件拒绝——用户点了也压不动。
     */
    const val MANUAL_KEEP_MESSAGES = 2
    const val MANUAL_MIN_INPUT_CHARS = 40

    /** 把一份摘要包成一条「历史消息」，压缩成功后直接写回历史，成为下一段对话的固定前缀。 */
    fun summaryMessage(digest: String): ChatMessage =
        ChatMessage(role = "system", type = SUMMARY_TYPE, content = digest)

    /**
     * 会话级压缩提示词：产出「当前状态快照」，而非按时间线罗列的流水。
     * 英文 + 正向描述（项目约定：给 AI 的协议文本用英文）。
     */
    const val SYSTEM_PROMPT = """You write a state snapshot of an earlier conversation so the same assistant can resume the task with full context.

Write these sections as short bullet lines:
Goal: the user's objective plus constraints and preferences they stated or corrected.
Decisions: conclusions reached and approaches chosen, with the reason each was chosen.
Current state: what is now true - created or modified files with their final state, working configuration, verified results.
Open items: unresolved problems and failed attempts with their causes, and what the user still awaits.
Next action: the concrete first step to resume.

Each line carries a result or a decision with its specifics (paths, values, versions, error text). A completed item appears once in its final state. Keep the snapshot under 700 words."""


    private const val MAX_INPUT_CHARS = 20_000
    private const val MAX_OUTPUT_CHARS = 2600
    private const val CACHE_MAX = 6

    private data class State(
        /** 摘要正文。 */
        val digest: String,
        /** 摘要覆盖到的最后一条真实消息 id。请求视图=摘要+此消息之后的所有消息。 */
        val boundaryId: String = ""
    )

    private val cache = object : LinkedHashMap<String, State>(CACHE_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>?): Boolean =
            size > CACHE_MAX
    }

    /** 落盘目录；null 表示纯内存（测试 / 未接线环境）。 */
    @Volatile private var storeDir: File? = null

    /**
     * 进程启动时恢复历史摘要。
     *
     * 此前 cache 是纯内存 LinkedHashMap，进程一退就空：重启后重新调压缩模型、
     * 摘要重新生成、从这条摘要起的 KV 前缀全断。双端在启动流程里各调用一次。
     */
    fun init(baseDir: File?) {
        storeDir = baseDir?.let { File(it, "context_compaction").apply { mkdirs() } }
        synchronized(cache) { cache.clear() }
        val dir = storeDir ?: return
        runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                val pair = runCatching { parseState(f.readText(Charsets.UTF_8)) }.getOrNull()
                if (pair == null) {
                    f.delete()
                } else {
                    // 文件名只存 hash；真实 sessionKey 存在文件内容里。
                    synchronized(cache) { cache[pair.first] = pair.second }
                }
            }
            trimToMax()
        }
    }

    /**
     * @param sessionKey 会话标识
     * @param entries 待压缩消息（按时间顺序，已格式化；上一轮摘要原文放第一条）
     * @param llm 一次性模型调用（system, user -> 正文）
     * @return 可直接放进 system 消息的摘要；失败返回空串
     */
    suspend fun summarize(
        sessionKey: String,
        entries: List<String>,
        llm: suspend (String, String) -> String?,
        boundaryId: String = "",
        minSourceChars: Int = 300
    ): String {
        if (entries.isEmpty()) {
            lastError = "no entries to summarize"
            return ""
        }
        val source = buildInput(entries)
        if (source.length < minSourceChars) {
            lastError = "summary input too short (${source.length} chars)"
            return ""
        }

        val raw = try {
            llm(SYSTEM_PROMPT, "These are the earlier conversation turns to compress. Produce the state snapshot using the sections listed above.\n\n$source")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (raw.isNullOrBlank()) {
            if (lastError.isNullOrBlank()) lastError = LlmOneShot.lastError ?: "model returned empty content"
            return ""
        }
        val cleaned = normalize(raw)
        if (cleaned.length < 40) {
            lastError = "summary too short (${cleaned.length} chars)"
            return ""
        }
        lastError = null

        val state = State(cleaned, boundaryId)
        synchronized(cache) { cache[sessionKey] = state }
        persist(sessionKey, state)
        return wrap(cleaned)
    }

    /**
     * 当前会话持续生效的压缩视图。
     *
     * 压缩摘要必须跨轮持久生效：请求视图 = 摘要 + [boundaryId] 之后的所有消息。
     * 早期实现是「压缩那轮用摘要、不压缩那轮退回完整历史」的二选一，
     * 导致用量在 6k / 725k 之间横跳、每句话都重新压缩。这里彻底消除该分支。
     *
     * 返回 null 表示无可复用摘要（首次压缩、历史被换过、边界消息已不在）→ 调用方用完整历史。
     */
    data class ActiveView(val digest: String, val tail: List<ChatMessage>)

    fun activeView(sessionKey: String, history: List<ChatMessage>): ActiveView? {
        if (sessionKey.isBlank()) return null
        val state = synchronized(cache) { cache[sessionKey] } ?: loadFromDisk(sessionKey) ?: return null
        if (state.digest.isBlank() || state.boundaryId.isBlank()) return null
        val idx = history.indexOfFirst { it.id == state.boundaryId }
        if (idx < 0) return null
        return ActiveView(wrap(state.digest), history.subList(idx + 1, history.size).toList())
    }

    /** 组装压缩输入：旧摘要作为一条虚拟记录 + 边界后的消息，统一交给 [splitForCompaction]。 */
    fun compactionInput(active: ActiveView?, history: List<ChatMessage>): List<ChatMessage> {
        val prefix = if (active != null) listOf(summaryMessage(active.digest)) else emptyList()
        return prefix + (active?.tail ?: history)
    }

    /**
     * 新摘要的边界：待压缩段落里最后一条真实消息的 id（跳过上轮的虚拟摘要消息）。
     * 若整段只有虚拟摘要（边界后新消息太少），保持旧边界不变。
     */
    fun boundaryOf(sessionKey: String, split: SplitResult): String {
        for (m in split.toSummarize.asReversed()) {
            if (m.type != SUMMARY_TYPE && m.id.isNotBlank()) return m.id
        }
        return synchronized(cache) { cache[sessionKey]?.boundaryId }.orEmpty()
    }

    /** 把一条消息格式化成给压缩模型看的记录。 */
    fun formatEntry(role: String, type: String, content: String): String {
        val label = when {
            type == "tool_call" -> "Call"
            type == "tool_result" -> "Result"
            type == "system_note" -> "Note"
            type == "reasoning" -> "Thinking"
            role == "user" -> "User"
            role == "assistant" -> "Assistant"
            role == "tool" -> "Tool"
            else -> "Record"
        }
        val body = content.trim()
        if (body.isEmpty()) return ""
        // 用户与助手正文本身就是结论，保留原文；工具记录只抽结果行。
        val signal = if (role == "user" || (role == "assistant" && type != "tool_call")) {
            body.replace(Regex("""\s+"""), " ").take(600)
        } else {
            extractResult(body).ifBlank {
                body.replace(Regex("""\s+"""), " ").take(300)
            }
        }
        return "[$label] $signal"
    }

    /**
     * 压缩重建：把 history 拆成「交给 AI 总结的全部旧消息」与「原样保留的最近 [keep] 条完整对话消息」。
     *
     * 设计理由（用户明确要求）：
     *  - 不再逐批删工具调用记录（trimToolProcessByBudget）——那会让 history 每轮都变，
     *    KV 前缀反复断裂，省下的 token 还不够补回缓存重算，反而更贵。
     *  - 改为一次性把「切割点之前的全部消息（含工具过程）」交给 AI 做状态总结，
     *    总结作为稳定的 system 消息注入；只保留最近若干条完整对话消息继续聊。
     *  - 切割点之后只留纯对话消息（user / assistant text / agent_interject），
     *    它们不含 tool_call/tool_result，buildHistoryMessages 不会重建工具消息。
     *
     * 「完整对话消息」判定：role 为 user/assistant，type 为 text/agent_interject，
     * 且正文非空。reasoning / tool_call / tool_result / system_note 都不算。
     *
     * @return toSummarize=切割点之前的全部消息；kept=保留的最近完整对话消息。
     *         完整消息不足 [keep] 条时 toSummarize 为空、kept=原 history（不压缩）。
     */
    fun splitForCompaction(
        history: List<ChatMessage>,
        keep: Int = 10,
        roleOf: (ChatMessage) -> String = { it.role },
        typeOf: (ChatMessage) -> String = { it.type }
    ): SplitResult {
        if (keep <= 0 || history.isEmpty()) return SplitResult(emptyList(), history)
        fun isFull(m: ChatMessage): Boolean {
            val role = roleOf(m)
            val type = typeOf(m)
            return (role == "user" || role == "assistant") &&
                    (type == "text" || type == "agent_interject") &&
                    m.content.isNotBlank()
        }
        // 从尾部数出最近 keep 条完整消息的下标
        val keptIndices = mutableListOf<Int>()
        for (i in history.indices.reversed()) {
            if (isFull(history[i])) {
                keptIndices.add(i)
                if (keptIndices.size >= keep) break
            }
        }
        if (keptIndices.size < keep) {
            // 完整消息不够：不压缩，整体保留（压缩场景本就应当有足够对话）
            return SplitResult(emptyList(), history)
        }
        val cut = keptIndices.minOrNull()!!
        val toSummarize = if (cut > 0) history.subList(0, cut).toList() else emptyList()
        val kept = history.subList(cut, history.size).toList()
        return SplitResult(toSummarize, kept)
    }

    /**
     * 手动压缩专用切分：宽松保留最近 [keep] 条非空消息（含工具过程），
     * 只要求待总结段里有真实消息、且正文总量够做一次摘要。
     *
     * 与 [splitForCompaction] 的区别：后者要求尾部至少 10 条 user/assistant text，
     * 工具密集型会话（FurAgent 的主要形态）几乎永远不满足；手动请求不该被它拦住。
     * system_note 不进入待总结段，避免失败提示被反复总结进记忆。
     */
    fun splitForManualCompaction(
        history: List<ChatMessage>,
        keep: Int = MANUAL_KEEP_MESSAGES
    ): SplitResult {
        if (keep <= 0 || history.isEmpty()) return SplitResult(emptyList(), history)
        fun usable(m: ChatMessage) = m.content.isNotBlank() && m.type != "system_note"
        // 上轮摘要是虚拟记录，不能占「最近消息」保留名额；否则压缩过一次后切割点恒为 0，
        // 此后每次手动压缩都被拒绝。摘要本身仍会进入待总结段，跨轮累积不丢上下文。
        fun keepable(m: ChatMessage) = usable(m) && m.type != SUMMARY_TYPE

        val keptIndices = mutableListOf<Int>()
        for (i in history.indices.reversed()) {
            if (keepable(history[i])) {
                keptIndices.add(i)
                if (keptIndices.size >= keep) break
            }
        }
        val cut = keptIndices.minOrNull() ?: return SplitResult(emptyList(), history)
        if (cut <= 0) return SplitResult(emptyList(), history)

        val toSummarize = history.subList(0, cut).filter { usable(it) }
        if (toSummarize.isEmpty() || toSummarize.none { it.type != SUMMARY_TYPE }) {
            return SplitResult(emptyList(), history)
        }
        if (toSummarize.sumOf { it.content.length } < MANUAL_MIN_INPUT_CHARS) {
            return SplitResult(emptyList(), history)
        }
        return SplitResult(toSummarize, history.subList(cut, history.size).toList())
    }

    data class SplitResult(
        val toSummarize: List<ChatMessage>,
        val kept: List<ChatMessage>
    ) {
        val shouldCompact: Boolean get() = toSummarize.isNotEmpty()
    }

    // 内部

    private fun fileFor(sessionKey: String): File? =
        storeDir?.let { File(it, "c_${Integer.toHexString(sessionKey.hashCode())}.json") }

    private fun persist(sessionKey: String, state: State) {
        val f = fileFor(sessionKey) ?: return
        runCatching {
            val o = JSONObject().apply {
                put("sessionKey", sessionKey)
                put("digest", state.digest)
                put("boundaryId", state.boundaryId)
            }
            f.writeText(o.toString(), Charsets.UTF_8)
        }
    }

    private fun loadFromDisk(sessionKey: String): State? {
        val f = fileFor(sessionKey) ?: return null
        if (!f.isFile) return null
        return runCatching {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            if (o.optString("sessionKey") != sessionKey) return@runCatching null
            State(
                digest = o.optString("digest"),
                boundaryId = o.optString("boundaryId")
            )
        }.getOrNull()
    }

    private fun parseState(json: String): Pair<String, State>? {
        val o = JSONObject(json)
        val key = o.optString("sessionKey")
        if (key.isBlank()) return null
        return key to State(
            digest = o.optString("digest"),
            boundaryId = o.optString("boundaryId")
        )
    }

    /** LRU 淘汰时同步删文件，避免 context_compaction 目录无上限增长。 */
    private fun trimToMax() {
        val dir = storeDir ?: return
        val live = synchronized(cache) { cache.keys.toSet() }
        runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                val key = runCatching {
                    JSONObject(f.readText(Charsets.UTF_8)).optString("sessionKey")
                }.getOrNull()
                if (key.isNullOrBlank() || key !in live) f.delete()
            }
        }
    }

    private fun buildInput(entries: List<String>): String {
        val all = entries.filter { it.isNotBlank() }.joinToString("\n")
        if (all.length <= MAX_INPUT_CHARS) return all
        // 每条已经是结果行，超出时整行丢弃最旧的，保留最新结论的完整性。
        val lines = all.lines()
        val sb = StringBuilder()
        var chars = 0
        for (i in lines.indices.reversed()) {
            val l = lines[i]
            if (chars + l.length + 1 > MAX_INPUT_CHARS) break
            if (sb.isNotEmpty()) sb.insert(0, '\n')
            sb.insert(0, l)
            chars += l.length + 1
        }
        return sb.toString()
    }

    private fun normalize(raw: String?): String =
        LlmOutput.normalize(
            raw, MAX_OUTPUT_CHARS, "\n... (summary truncated)",
            listOf("Sure", "Here is", "Okay")
        )

    private fun wrap(body: String): String = "$HEADER\n$body\n$FOOTER"

    // ---- 工具记录信号提取：从一条记录里挑出「结论行」而非「操作行」 ----

    private const val MAX_SIGNAL_LINE = 160

    private val RESULT_WORDS = listOf(
        "已", "成功", "失败", "错误", "完成", "写入", "创建", "修改", "删除", "生成", "找到", "结果", "共计",
        "wrote", "created", "updated", "deleted", "saved", "found", "success", "failed", "error", "done", "passed"
    )
    private val ARTIFACT_EXT = listOf(
        ".kt", ".java", ".py", ".js", ".ts", ".json", ".md", ".txt", ".xml", ".kts", ".log", ".docx", ".xlsx"
    )
    private val PROCESS_WORDS = listOf("正在", "开始", "准备", "调用工具", "请求中", "loading", "running")

    /** 从一条工具记录里抽出「结果」而不是「操作」；无有效结论时返回空串。 */
    fun extractResult(raw: String): String {
        val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return ""
        var best = ""
        var bestScore = Int.MIN_VALUE
        for ((idx, line) in lines.withIndex()) {
            val score = resultScore(line, idx, lines.size)
            if (score > bestScore) {
                bestScore = score
                best = line
            }
        }
        if (best.isBlank() || bestScore <= 0) return ""
        return best.replace(Regex("""\s+"""), " ").take(MAX_SIGNAL_LINE)
    }

    private fun resultScore(line: String, idx: Int, total: Int): Int {
        val low = line.lowercase()
        var s = 0
        if (RESULT_WORDS.any { low.contains(it) }) s += 5
        if (ARTIFACT_EXT.any { low.contains(it) }) s += 3
        if (low.contains("bytes") || low.contains("lines") || low.contains("字节") ||
            low.contains("行") || low.contains("%")) s += 2
        if (line.contains('=') || line.contains(':')) s += 1
        if (idx >= total - 3) s += 2
        if (low.startsWith('{') || low.startsWith('[')) s -= 6
        if (PROCESS_WORDS.any { low.contains(it) }) s -= 3
        return s
    }

}
