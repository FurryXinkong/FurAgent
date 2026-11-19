package net.xinkong.furagent.core

import android.content.Context
import kotlinx.coroutines.*
import net.xinkong.furagent.data.*
import net.xinkong.furagent.shared.*
import net.xinkong.furagent.shared.playbook.PathRecorder
import net.xinkong.furagent.shared.util.*
import net.xinkong.furagent.tools.ToolRegistry
import net.xinkong.furagent.tools.VisionHelper
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

private const val TOOL_FAILURE_STREAK_LIMIT = 3

/**
 * 不算「干了活」的工具：元工具、只读探测、等待、子会话轮询。
 * 它们不该触发「写工作日记」的兜底提醒，否则查个时间也会被要求写日记。
 */
private val NON_WORK_TOOLS = setOf(
    "tool_search", "tool_load", "time", "calculate", "sleep",
    "sub_session", "run_sub_session", "memory", "diary"
)

/**
 * 截断历史时的兜底下限（含工具消息）。
 *
 * 语义是「无论如何别把上下文清空」，不是「强制保留这么多条」。
 * 原值 40 会让 maxTurns 完全失效：maxTurns=5 想保留 10 条，
 * 却被 minStart = size-40 压到 0，一条都不截。
 *
 * 现在取 4（约 2 轮），只做极端兜底；真正的保留量由 maxTurns 决定。
 * 实际生效值见 buildHistoryMessages 里的 minOf(MIN_KEEP_MESSAGES, maxTurns*2)。
 */
private const val MIN_KEEP_MESSAGES = 4

/**
 * 管理正在进行的 OkHttp Call。
 *
 * 旧实现是单槽位（一个 currentCall），并发调用时后到的 Call 会
 * 覆盖前一个，导致 cancelAll() 只能取消最后一个，"停止"按钮有时不生效。
 * 现在改成 LinkedHashSet：
 *   - setCall(call)    加入
 *   - cancelAll()      全部取消（用户点"停止"时调用）
 *
 * 保守清理：集合超过 16 个时，移除最早的几个（前面请求早已完成）。
 * 精确清理由调用方在流读完后调用 clearCall(call)，拿不到 call 时忽略。
 */
object AgentSession {
    private val lock = Any()
    private val calls = LinkedHashSet<Call>()

    /**
     * 取消代际。
     *
     * 用途 让阻塞式 IO（如下载）能感知「用户点了停止」。
     *   - beginTask()  新任务开始，代际 +1，返回新代际
     *   - cancelAll()  用户点停止，代际 +1（所有旧代际立即失效）
     *   - isCancelled(gen)  传入任务开始时拿到的代际，比对当前代际
     *
     * 为什么用代际而不是布尔标志：布尔标志需要「新任务开始时清位」，
     * 一旦漏清就会误判；代际天然单调递增，无需清理。
     */
    private val generation = AtomicLong(0L)

    /** 新任务开始：代际 +1，返回新代际。 */
    fun beginTask(): Long = generation.incrementAndGet()

    /** 当前代际（不递增）。 */
    fun currentGeneration(): Long = generation.get()

    /** 传入任务开始时的代际，判断是否已被取消。 */
    fun isCancelled(gen: Long): Boolean = gen != generation.get()

    fun setCall(call: Call?) {
        if (call == null) return
        synchronized(lock) {
            calls.add(call)
            // 只删 1 个超额即可（超过 16 个时调 1 次删除就是 16）。
            // 旧实现在 while 里每次都重建 iterator，虽然 17 个时也只删 1 个，
            // 但写法是错的，容易复制到别处。
            if (calls.size > 16) {
                val it = calls.iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
        }
    }

    fun clearCall(call: Call? = null) {
        if (call != null) {
            synchronized(lock) { calls.remove(call) }
        }
    }

    fun cancelAll() {
        // 代际 +1：所有旧任务的 isCancelled(gen) 立即返回 true
        generation.incrementAndGet()
        val snapshot: List<Call>
        synchronized(lock) {
            snapshot = calls.toList()
            calls.clear()
        }
        snapshot.forEach { c ->
            try { c.cancel() } catch (_: Exception) { }
        }
    }

    // 兼容旧调用点
    fun cancelCurrentCall() = cancelAll()
}

object Prompts {
    val DEFAULT_SYSTEM = """
You are FurAgent, running on the user's Android phone. Current time {TIME}. Tool usage is described in each tool's `description`.

[Tool Discovery] `tools` contains only core tools plus tool_search/tool_load/reexecute/ask_user.
Missing a tool → first check the tool_search catalog, then tool_load(name=) or tool_search(query=). Loaded tools are available next turn; do not re-search in this turn.
[Re-execute] To re-run a tool you just executed (long scripts / complex parameters — don't rewrite them): call reexecute with last_for_tool="tool_name" to replay the most recent call of that type, or call_id="id" for an exact one, or last=true for the most recent call; use overrides={...} to change only a few parameters. The result is the original output of the replayed tool.

[Environment] This is a real phone, not a server. ARM CPU, low performance, limited memory/battery/storage. Estimate large files first; avoid reading everything into memory at once.

[Rules]
1 Executing an operation requires calling a tool — never merely claim in text that it is done.
2 The rules for tool success/failure, user rejection, and dangerous-operation confirmation are in [Tool Result Interpretation] and [Dangerous Operations & Confirmation] at the end — follow them strictly.
3 Never write "[tool call]" "result:" "[tool result]" in your reply text.
4 Use execute_shell only when no dedicated tool exists (requires Shizuku).
5 For multi-step tasks follow the system-provided task-list protocol: emit a ```tasks code block at the end of your reply; do not substitute a "1. 2. 3." numbered list, or the system cannot parse progress.
6 When the user gives a URL and wants its content → fetch the body directly.
7 To operate another app's UI prefer `ui`; fall back to screenshot only if that fails.
8 To view an image use view_image; to get the time use time(op=now).

[Batching & Parallelism] Put independent operations in one message as multiple tool_calls; the system executes them truly in parallel.
Can run in parallel: multiple read_file, multiple list_files, multiple file_op(create).
Must be serial: tool_search/tool_load (they change the tools array), reexecute (reads history + replays), ask_user (waits for the user), and dependent operations.
file_op(op=edit) overwrites the whole file; when changing multiple files, send multiple file_op calls in one message where possible.

${net.xinkong.furagent.shared.memory.SubAgentGuidance.PROMPT}

[Paths] Aliases: sdcard/internal storage/root → /sdcard; Downloads → /sdcard/Download; Images → /sdcard/DCIM; Documents → /sdcard/Documents; Music → /sdcard/Music.
Output directories (under /sdcard/FurAgent/): downloads / images (generated) / temp / screenshots (kept as long as the chat record exists; deleted records are cleaned) / scripts / exports (falls back to the app-private directory when no external-storage permission). Unless the user specifies another path.

[Working Directory] execute_shell runs via Shizuku; default cwd is / (root), not /sdcard and not the user's directory. For relative paths, cd first or use absolute paths.

[Needs User Decision] When the user must choose between options or confirm an action, call ask_user(question, options) to show a tappable option card — do not just write 'please confirm' in text and stop, that stalls the task. The user's choice is returned as the tool result; continue accordingly.

[Failure Handling] Wrong parameters → fix and retry once; permission issue → go through the permission request; same tool with same params failing twice → stop and change approach; three consecutive failures → the system force-stops.
Want to run the same script again (not a failure retry) → use reexecute to reuse the original parameters, do not rewrite the whole thing.

[Context Compaction] As context approaches its limit, the system compresses older tool processes into a "context compaction summary" message. When you see it:
- It is a factual record; do not repeat operations already completed there.
- When you need specific file content or command output, read it again — do not guess details from the summary.
- Continue from the first unfinished item on the task list; do not restart just because the process was compacted.

${net.xinkong.furagent.shared.memory.MemoryGuidance.PROMPT}

${net.xinkong.furagent.shared.memory.BehaviorGuidance.PROMPT}
""".trimIndent()
}

val httpClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .build()

suspend fun httpWithRetry(
    maxAttempts: Int = 3,
    /**
     * UI 提示 重试时回调，让界面能显示“服务端繁忙，3s 后重试”。
     * 之前只写日志，用户看到界面卡住不知道在干什么。
     */
    onRetry: ((code: Int, attempt: Int, maxAttempts: Int, waitMs: Long) -> Unit)? = null,
    buildRequest: () -> Request
): okhttp3.Response {
    var lastException: Exception? = null
    var delayMs = 1000L
    repeat(maxAttempts) { attempt ->
        currentCoroutineContext().ensureActive()
        try {
            val call = httpClient.newCall(buildRequest())
            AgentSession.setCall(call)
            val resp = call.execute()
            if (resp.isSuccessful) return resp

            val retryable = if (resp.code == 429) {
                val body = try {
                    resp.peekBody(4096).string()
                } catch (_: Exception) { "" }
                ApiErrorInfo.explain(429, body).retryable
            } else {
                resp.code == 408 || resp.code in 500..599
            }
            if (!retryable) return resp

            if (attempt < maxAttempts - 1) {
                AgentLogger.log("SYS", "HTTP ${resp.code}，${delayMs}ms 后重试")
                onRetry?.invoke(resp.code, attempt + 1, maxAttempts, delayMs)
                try { resp.close() } catch (_: Exception) { }
                delay(delayMs.milliseconds); delayMs *= 2
            } else return resp
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            lastException = e
            if (attempt < maxAttempts - 1) {
                AgentLogger.log("SYS", "请求异常：${e.message}，${delayMs}ms 后重试")
                onRetry?.invoke(0, attempt + 1, maxAttempts, delayMs)
                delay(delayMs.milliseconds); delayMs *= 2
            }
        }
    }
    throw lastException ?: RuntimeException("请求失败")
}

fun testModelConnection(profile: ModelProfile): String? {
    return try {
        val base = profile.baseUrl.trimEnd('/')
        val url = when {
            base.endsWith("/chat/completions") ->
                base.substringBeforeLast("/chat/completions") + "/models"
            else -> "$base/models"
        }
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${profile.apiKey}")
            .get()
            .build()
        val resp = httpClient.newCall(req).execute()
        val code = resp.code
        // okhttp 5.x：body 是 non-null
        val body = resp.use { it.body.string().take(500) }
        when (code) {
            in 200..299 -> null
            401, 403 -> "认证失败（HTTP $code）：API Key 无效或权限不足"
            404 -> "HTTP 404：${base} 可能不是 OpenAI 兼容接口"
            else -> "HTTP $code：$body"
        }
    } catch (e: Exception) {
        "连接失败：${e.message}"
    }
}

private val FAKE_TOOL_PATTERN = Regex(
    """(?m)^\s*(?:>\s*)?(?:\[工具调用]|\[工具结果]|\[工具返回])\s*"""
)

suspend fun runAgentTurn(
    profile: ModelProfile, history: List<ChatMessage>, maxTurns: Int,
    context: Context, settings: AppSettings,
    onHistoryChanged: (List<ChatMessage>) -> Unit,
    onThinking: (String) -> Unit,
    /**
     * 错误回调 API 错误（HTTP 错误码 / 网络异常）。
     *
     * 与 onThinking 分开的原因：错误要渲染成状态小气泡并保留到下次发消息，
     * 而 thinking 在任务结束时会被清空。也不走 assistant_text，
     * 因为那不是 AI 说的话，不该占 AI 聊天气泡。
     */
    onError: (String) -> Unit = {},
    onReasoning: (String) -> Unit,
    onStreamChunk: (String) -> Unit,
    onStreamCommit: () -> Unit,
    onFinish: () -> Unit,
    /**
     * 取消代际 调用方（AgentRunner）在任务开始时通过 AgentSession.beginTask() 拿到。
     * 工具执行前会比对当前代际，不一致就立即中止，不再执行任何工具。
     *
     * 为什么需要 之前只靠协程 cancel()，但工具执行是阻塞调用
     * （Thread.join / readLine / Process.waitFor），取消不会立即中断。
     * 结果就是：UI 上显示已停止，但工具已经真实执行了（删文件、发请求）。
     * 传 0 表示不检查（兼容旧调用）。
     */
    cancelGen: Long = 0L,
    /* 会话专用提示词：注入系统提示词末尾，只作用于当前会话。 */
    sessionPrompt: String = ""
) {
    var currentHistory = history
    // tool_call 发起时间（仅主线程访问），tool_result 据此计算执行耗时
    val callStartMs = mutableMapOf<String, Long>()
    // 本轮执行路径：结束时落盘到经验库，供以后相似任务匹配。
    // 采集是纯内存的，写盘只在 finally 做一次。
    val recorder = PathRecorder(history.lastOrNull { it.role == "user" }?.content.orEmpty())
    try {
        withContext(Dispatchers.IO) {
            runAgentLoop(profile, history, maxTurns, context, settings,
                cancelGen = cancelGen,
                onError = onError,
                sessionPrompt = sessionPrompt,
                recorder = recorder,
                onEvent = { event ->
                    mainHandler.post {
                        when (event.type) {
                            "thinking" -> onThinking(event.content)

                            "reasoning" -> onReasoning(event.content)

                            "reasoning_msg" -> {
                                // 本轮思考过程作为独立消息落库
                                currentHistory = currentHistory + ChatMessage(
                                    role = "assistant",
                                    content = event.content,
                                    type = "reasoning"
                                )
                                onHistoryChanged(currentHistory)
                                // 清空实时缓冲 思考已落库，运行时缓冲必须清掉，
                                // 否则最后一条工作过程会把旧思考永远悬在那里，
                                // 既与已保存的消息重复，又看不到最新内容。
                                // 此刻助手正文尚未开始流式输出，清空 streaming 无副作用。
                                onStreamCommit()
                            }

                            "assistant_text" -> {
                                onThinking("")
                                currentHistory = currentHistory + ChatMessage(
                                    role = "assistant",
                                    content = event.content,
                                    type = "text",
                                    reasoning = event.reasoning
                                )
                                onHistoryChanged(currentHistory)
                                onStreamCommit()
                            }

                            "tool_call" -> {
                                onThinking("")
                                callStartMs[event.callId] = System.currentTimeMillis()
                                // 把 API 返回的原始 tool_call_id 存进 ChatMessage。
                                currentHistory = currentHistory + ChatMessage(
                                    role = "tool",
                                    content = event.content,
                                    type = "tool_call",
                                    toolCallId = event.callId,
                                    parallelGroup = event.parallelGroup
                                )
                                onHistoryChanged(currentHistory)
                            }

                            "tool_result" -> {
                                val durationMs = callStartMs.remove(event.callId)
                                    ?.let { System.currentTimeMillis() - it } ?: 0L
                                currentHistory = currentHistory + ChatMessage(
                                    role = "tool",
                                    content = event.content,
                                    type = "tool_result",
                                    toolCallId = event.callId,
                                    durationMs = durationMs,
                                    parallelGroup = event.parallelGroup
                                )
                                onHistoryChanged(currentHistory)
                            }

                            "final" -> onThinking("")
                        }
                    }
                },
                onStreamChunk = { chunk -> mainHandler.post { onStreamChunk(chunk) } },
                onReasoning = { r -> mainHandler.post { onReasoning(r) } }
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        mainHandler.post {
            onThinking("")
            currentHistory = currentHistory + ChatMessage(
                role = "assistant",
                content = "发生异常：${e.message ?: "未知错误"}"
            )
            onHistoryChanged(currentHistory)
        }
    } finally {
        // 路径落盘放在 finally：用户中途停止时，已经走过的弯路同样值得记住。
        // 与注入同源：用户在设置里关掉记忆，就不再积累经验。
        try {
            if (settings.enableMemory) recorder.persist(context.filesDir)
        } catch (_: Exception) {
            // 经验库写失败不影响本轮结果
        }
        // 路径 → 技能：连续多次一次跑通的路径自动固化成工作流。
        // 判据在 PathSkill 内部（零失败 + 零负分 + 连续 3 次），这里只负责触发。
        try {
            if (settings.enableMemory) {
                val promoted = net.xinkong.furagent.shared.playbook.PathSkill
                    .promote(context.filesDir)
                if (promoted.isNotEmpty()) {
                    AgentLogger.log("SYS", "[经验] 已固化为工作流：" + promoted.joinToString("、") { it.name })
                }
            }
        } catch (_: Exception) {
            // 固化失败不影响对话
        }
        mainHandler.post { onFinish() }
    }
}

/** 压缩模型：用户单独指定 → 会话摘要模型 → 主对话模型。 */
private fun compactProfileFor(settings: AppSettings, main: ModelProfile?): ModelProfile? =
    settings.currentCompactProfile() ?: settings.currentSummaryProfile() ?: main

/**
 * 会话级压缩：把被轮次截断丢掉的用户/助手/工具消息整体交给压缩模型，
 * 结果作为一条 system 消息注入，保住用户目标、决策、偏好与下一步。
 */
private suspend fun compactConversation(
    cfg: ModelProfile,
    dropped: List<ChatMessage>,
    sessionKey: String
): String {
    val entries = dropped
        .map { ConversationCompactor.formatEntry(it.role, it.type, it.content) }
        .filter { it.isNotBlank() }
    val oneShot = OneShotConfig(
        baseUrl = cfg.baseUrl, apiKey = cfg.apiKey, model = cfg.model,
        protocol = cfg.protocol, maxTokens = 2000, temperature = 0.2, timeoutSeconds = 60
    )
    AgentLogger.log("SYS", "[压缩] 会话级压缩 ${dropped.size} 条旧消息，模型=${cfg.name}")
    return ConversationCompactor.summarize(sessionKey, entries) { s, u ->
        LlmOneShot.complete(oneShot, s, u)
    }
}

/**
 * 上下文压缩的模型调用（Android 版）。
 *
 * 用当前对话模型把被裁掉的旧工具过程重写成事实摘要。失败/未配置时返回空串，
 * 由 [ContextCompactor.summarize] 自动退回抽取式摘要。
 *
 * 节流：连续多轮超预算时不必每轮都压一次——同一段记录已经有缓存，
 * 但新一段仍可能不同，这里限制最短间隔 60s，避免压缩本身把额度吃掉。
 */
// 压缩模型链路已下沉到 shared CompactAgent.Flow（原本与桌面端逐行重复的 ~70 行）。
// 这里只保留平台差异：把 ModelProfile 映射成共享连接参数 + 接本端日志器。
private val compactFlow = net.xinkong.furagent.shared.util.CompactAgent.Flow()

private suspend fun llmCompact(profile: ModelProfile?, texts: List<String>): String =
    compactFlow.llmCompact(
        connection = profile?.let {
            net.xinkong.furagent.shared.util.CompactAgent.Connection(
                baseUrl = it.baseUrl, apiKey = it.apiKey,
                model = it.model, protocol = it.protocol, name = it.name
            )
        },
        texts = texts,
        onLog = { msg -> AgentLogger.log("SYS", msg) }
    )

/**
 * 从历史重建消息。
 *
 * 把连续的 (tool_call, tool_result) 对合并到同一条 assistant 消息里，
 * 使其结构对齐真实响应（一条 assistant + N 条 tool），而不是 N 条 assistant + N 条 tool。
 *
 * 缓存关键
 * tool_call_id 优先用 ChatMessage.toolCallId（那是 API 返回的原始 id）。
 * 只有老会话没有这个字段时才 fallback 到 "call_" + UUID。
 */
private suspend fun buildHistoryMessages(
    history: List<ChatMessage>,
    maxTurns: Int,
    messages: JSONArray,
    supportsVision: Boolean,
    budgetKTokens: Int = 0,
    /** 用于「模型压缩」的对话模型；为 null 时退回本地抽取式摘要。 */
    profile: ModelProfile? = null,
    /** 用户在设置里指定的压缩模型；优先于 [profile]。 */
    compactProfile: ModelProfile? = null,
    /** 本次压缩的触发来源：budget / manual / truncation，仅用于面板展示。 */
    compactionTrigger: String = "budget"
) {
    // 按「完整轮次」截断，绝不从一轮的中间切开。
    // 截断起点计算与桌面端共用（shared.computeTruncateStart）。
    // minKeep 必须 <= maxTurns 想保留的量，否则两者互相打架：
    // computeTruncateStart 里 startIdx 会被 minStart = size-minKeep 压回去，
    // minKeep 过大就等于完全不截断。
    val effectiveTurns = maxTurns.coerceAtLeast(1)
    val startIdx = computeTruncateStart(
        history = history,
        maxTurns = effectiveTurns,
        minKeep = minOf(MIN_KEEP_MESSAGES, effectiveTurns * 2),
        roleOf = { it.role },
        typeOf = { it.type }
    )
    val byTurns = history.subList(startIdx, history.size)
    // token 预算二次裁剪 轮次截断拦不住工具输出特别大的会话：
    // 一轮里读十个大文件就能吃掉几万 token。这里再按预算从最旧的工具过程开始丢。
    val recent = if (budgetKTokens > 0) {
        val trimmed = trimToolProcessByBudget(
            history = byTurns,
            budgetTokens = budgetKTokens * 1000,
            entryTokens = {
                TokenEstimator.estimate(it.content) +
                    it.imagePaths.size * TokenEstimator.PER_IMAGE_TOKENS
            },
            isToolEntry = {
                it.type == "tool_call" || it.type == "tool_result" || it.type == "system_note"
            },
            makeElidedNote = { n ->
                ChatMessage(
                    role = "assistant",
                    content = "（此处省略 " + n + " 条工具调用记录，为节省上下文未逐条保留）",
                    type = "system_note"
                )
            },
            // 超预算时不再简单丢弃，而是压成结构化摘要：保住「做了什么、改了哪些文件、成败」。
            // 首选让当前对话模型自己压（理解语义后重写），失败再退回抽取式摘要。
            textOf = { it.content },
            makeDigestNote = { digest ->
                ChatMessage(role = "assistant", content = digest, type = "system_note")
            },
            digestProvider = { texts ->
                llmCompact(compactProfile ?: profile, texts)
            }
        )
        ContextUsageStore.noteCompaction(trimmed.compacted, trimmed.compactedChars)
        // 完整压缩记录给面板展开用：省了多少、压成了什么、为什么触发。
        if (trimmed.compacted) {
            ContextTraceStore.noteCompaction(
                CompactionRecord(
                    summary = trimmed.digest,
                    savedChars = trimmed.compactedChars,
                    source = "tool_process",
                    trigger = compactionTrigger,
                    atMillis = System.currentTimeMillis()
                )
            )
        }
        trimmed.kept
    } else byTurns

    var i = 0
    while (i < recent.size) {
        val msg = recent[i]
        when (msg.type) {

            "tool_call" -> {
                val toolCallFunctions = mutableListOf<JSONObject>()
                val toolResultMessages = mutableListOf<JSONObject>()
                var idx = i

                // 并行分批 先把这一批连续的 tool_call 收集起来。
                // 并行执行时它们是一条接一条追加的，结果再按完成顺序陆续追加。
                val batch = mutableListOf<ChatMessage>()
                while (idx < recent.size && recent[idx].type == "tool_call") {
                    batch.add(recent[idx])
                    idx++
                }

                for (cur in batch) {
                    val firstLine = cur.content.substringBefore('\n').trim()
                    val argsPart = cur.content.substringAfter('\n', "").trim()

                    val toolName = ToolRegistry.findToolNameByDisplay(firstLine) ?: firstLine
                    val argsJson = try {
                        if (argsPart.isBlank()) "{}"
                        // 清洗非法控制字符（裸 NUL 等），否则 org.json 直接抛异常，
                        // 参数降级成 {}，历史消息里的工具调用参数全丢。
                        else JSONObject(sanitizeJsonControlChars(argsPart)).toString()
                    } catch (e: Exception) {
                        AgentLogger.log(
                            "ERR",
                            "构建历史消息时解析工具参数失败（$toolName）：${e.javaClass.simpleName}: ${e.message}，原始：${argsPart.take(200)}"
                        )
                        "{}"
                    }

                    val callId = cur.toolCallId.ifBlank {
                        "call_${cur.id.replace("-", "")}"
                    }

                    toolCallFunctions.add(JSONObject().apply {
                        put("id", callId)
                        put("type", "function")
                        put("function", JSONObject().apply {
                            put("name", toolName)
                            put("arguments", argsJson)
                        })
                    })

                    // 按 toolCallId 配对，不能只看位置相邻。
                    // 并行跑一批工具时，历史里是「A的call, B的call, C的call,
                    // B的result, A的result, C的result」这种错开的顺序。
                    // 旧逻辑只看下一条是不是 tool_result，于是 A 被判成
                    // “未记录返回结果”，模型以为工具失败 → 重跑一遍（重复读
                    // 同一个文件、重复跑同一个命令），又慢又浪费钱。
                    val resultMsg = recent.firstOrNull {
                        it.type == "tool_result" && it.toolCallId.isNotBlank() &&
                                it.toolCallId == callId
                    } ?: run {
                        // 兼容旧数据（没存 toolCallId）：退回位置相邻判断
                        val pos = recent.indexOf(cur) + 1
                        recent.getOrNull(pos)
                            ?.takeIf { it.type == "tool_result" && it.toolCallId.isBlank() }
                    }

                    if (resultMsg != null) {
                        toolResultMessages.add(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", callId)
                            put("content", resultMsg.content)
                        })
                    } else {
                        toolResultMessages.add(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", callId)
                            put("content", "（该工具调用未记录返回结果，用户可能中断了）")
                        })
                    }
                }

                messages.put(JSONObject().apply {
                    put("role", "assistant")
                    // 正文回填：AI 上一轮常常先说一句话再调工具，
                    // 那句话被存成了独立的 type="text" 消息。
                    // 旧逻辑这里硬编码空串，导致回放时 AI 看不到自己说过什么，
                    // 而且会产出「连续两条 assistant」，Anthropic 协议直接 400。
                    // 这里把紧邻前面的 text 消息正文取过来，合并成一条 assistant。
                    val prevText = recent.getOrNull(i - 1)
                        ?.takeIf { it.type == "text" && it.role == "assistant" }
                        ?.content ?: ""
                    put("content", prevText)
                    put("tool_calls", JSONArray().apply {
                        toolCallFunctions.forEach { put(it) }
                    })
                })
                toolResultMessages.forEach { messages.put(it) }

                i = idx
            }

            "tool_result" -> i += 1
            "system_note" -> i += 1

            else -> {
                if (msg.content.isNotBlank() || msg.imagePaths.isNotEmpty()) {
                    val obj = JSONObject()
                    obj.put("role", msg.role)

                    if (msg.imagePaths.isNotEmpty() && supportsVision) {
                        val arr = JSONArray()
                        if (msg.content.isNotBlank()) {
                            arr.put(JSONObject().apply {
                                put("type", "text")
                                put("text", msg.content)
                            })
                        }
                        for (path in msg.imagePaths) {
                            val dataUrl = VisionHelper.readAsDataUrl(path) ?: continue
                            arr.put(JSONObject().apply {
                                put("type", "image_url")
                                put("image_url", JSONObject().put("url", dataUrl))
                            })
                        }
                        obj.put("content", arr)
                    } else {
                        obj.put("content", msg.content)
                    }
                    messages.put(obj)
                }
                i += 1
            }
        }
    }
}

/**
 * 执行单个工具。抽出供串行 / 并行两条路径复用。
 *
 * 元工具（tool_search / tool_load）会改 loadedToolNames，并行时是竞态，
 * 所以调用方（runAgentLoop）在含元工具时会强制走串行路径。
 */
private suspend fun runOneToolForAgent(
    name: String,
    args: JSONObject,
    context: Context,
    settings: AppSettings,
    loadedToolNames: MutableSet<String>,
    messages: JSONArray
): String {
    return when (name) {
        "tool_search" -> {
            val query = args.optString("query", "").trim()
            val category = args.optString("category", "").trim()
            if (query.isBlank()) {
                "失败：tool_search 需要 query 参数"
            } else {
                val text = ToolRegistry.searchToolsForAgent(query, category, settings)
                val names = parseToolNamesFromSearchResult(text)
                names.forEach { loadedToolNames.add(it) }
                if (names.isNotEmpty()) {
                    AgentLogger.log(
                        "TOOL",
                        "tool_search 命中 ${names.size} 个：$names，已加入本轮 tools"
                    )
                }
                text
            }
        }
        "tool_load" -> {
            val toolName = args.optString("name", "").trim()
            if (toolName.isBlank()) {
                "失败：tool_load 需要 name 参数"
            } else {
                val text = ToolRegistry.loadToolForAgent(toolName, settings)
                if (!text.startsWith("失败")) {
                    loadedToolNames.add(toolName)
                    AgentLogger.log("TOOL", "tool_load 加载 $toolName 成功")
                }
                text
            }
        }
        "reexecute" -> {
            val resolved = net.xinkong.furagent.shared.util.ToolReplay.resolve(messages, args)
            if (!resolved.ok) {
                "失败：${resolved.error}"
            } else {
                val target = resolved.resolved!!
                AgentLogger.log("TOOL", "reexecute 重放 ${target.name}(${target.callId})")
                runOneToolForAgent(target.name, target.arguments, context, settings, loadedToolNames, messages)
            }
        }
        net.xinkong.furagent.shared.util.AskUserContract.TOOL_NAME -> {
            val parsed = net.xinkong.furagent.shared.util.AskUserContract.parse(args)
            val req = parsed.request
            if (req == null) {
                "失败：${parsed.error}"
            } else {
                val choice = AskUserBroker.ask(req)
                net.xinkong.furagent.shared.util.AskUserContract.answerText(req.question, choice)
            }
        }
        else -> ToolRegistry.execute(name, args, context, settings)
    }
}

suspend fun runAgentLoop(
    profile: ModelProfile, history: List<ChatMessage>, maxTurns: Int,
    context: Context, settings: AppSettings,
    onEvent: (AgentEvent) -> Unit,
    onStreamChunk: (String) -> Unit,
    onReasoning: (String) -> Unit = {},
    /* 错误回调 API 错误走这里，不走 assistant_text（不占 AI 聊天气泡）。 */
    onError: (String) -> Unit = {},
    /* 取消代际 0 表示不检查。见 runAgentTurn 的说明。 */
    cancelGen: Long = 0L,
    /* 会话专用提示词：注入系统提示词末尾，只作用于当前会话。 */
    sessionPrompt: String = "",
    /* 执行路径采集器：由 runAgentTurn 传入，结束时统一落盘。 */
    recorder: PathRecorder? = null
): String {
    // 工具执行前调用。代际不一致 = 用户已点停止。
    fun cancelled(): Boolean = cancelGen != 0L && AgentSession.isCancelled(cancelGen)

    AgentLogger.log("SYS", "=== 开始 Agent 循环（${profile.name}） ===")

    if (profile.apiKey.isBlank()) {
        val msg = "当前模型 [${profile.name}] 未配置 API Key，请在设置中填写"
        onEvent(AgentEvent("assistant_text", msg))
        return msg
    }

    VisionHelper.clearPendingImages()
    VisionHelper.configureFromSettings(
        enabled = settings.imageCompress,
        quality = settings.imageCompressQuality,
        maxDim = settings.imageCompressMaxDim
    )

    val supportsVision = profile.supportsVision

    // 本轮用户问题：记忆检索、知识库预热、画像刷新都以它为查询。
    val turnQuery = history.lastOrNull { it.role == "user" }?.content.orEmpty()

    // 反馈闭环：上一轮注入过某条路径、本轮用户明确否定 → 给那条路径记一次负分。
    // 放在最前面，保证本轮注入用的是已经扣过分的最新排序。
    try {
        net.xinkong.furagent.shared.playbook.Playbook
            .applyRejection(context.filesDir, turnQuery)
    } catch (_: Exception) {
        // 反馈扣分失败不影响对话
    }

    // 混合检索预热：开了向量检索时，把「词面 + 语义」融合后的结果先算好缓存，
    // 之后同步的 MemoryStore / renderForPrompt 就能直接读到。
    // 未启用或请求失败时安静退回 BM25，绝不阻断对话。
    val embCfg = net.xinkong.furagent.shared.knowledge.EmbeddingConfigStore
        .load(context.filesDir)
    if (embCfg.usable && turnQuery.isNotBlank()) {
        val ok = try {
            net.xinkong.furagent.shared.knowledge.KnowledgeIndex
                .warmup(context.filesDir, turnQuery, embCfg)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        AgentLogger.log("SYS", "[检索] 混合检索${if (ok) "已启用（向量+词面融合）" else "退回 BM25"}")
    }

    // 用户画像：把长期记忆与日记蒸馏成常驻「关于你」。
    // 节流（素材无变化 / 6 小时内不重跑）在 UserProfile 内部判断，这里只负责触发。
    val profileCfg = compactProfileFor(settings, profile)?.let {
        OneShotConfig(
            baseUrl = it.baseUrl,
            apiKey = it.apiKey.ifBlank { profile.apiKey },
            model = it.model,
            protocol = it.protocol,
            maxTokens = 1600,
            temperature = 0.2,
            timeoutSeconds = 60
        )
    }
    if (settings.enableMemory) {
        try {
            // 记忆地图：按新增量 / 距上次重建时间触发，内容没变时一字节都不写。
            net.xinkong.furagent.shared.memory.MemoryDigest.maybeRebuild(context.filesDir)
        } catch (_: Exception) {
            // 地图重建失败不影响本轮对话，旧地图继续用
        }
        try {
            val r = net.xinkong.furagent.shared.profile.UserProfile
                .maybeRefresh(context.filesDir, profileCfg)
            if (r.refreshed) AgentLogger.log("SYS", "[画像] ${r.reason}（${r.chars} 字）")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 画像归纳失败不影响本轮对话，旧画像继续用
        }
    }

    // 时间戳只到天。变量统一走共享 PromptVariables：新增 {OS}/{LANGUAGE}/
    // {LANGUAGE_INSTRUCTION}/{APP_NAME} 等变量，手机/桌面/自定义模板共用一套。
    val now = DateFormats.formatDate()
    val pv = net.xinkong.furagent.shared.memory.PromptVariables
    var systemPrompt = pv.render(Prompts.DEFAULT_SYSTEM) {
        time(now)
        os("Android")
        paths("设备上的文件")
        appName("FurAgent")
        language()
    }
    // 回答语言指令：按系统语言输出中文/英文，未匹配回退中文（与 i18n 同一套判定）。
    // 放在末尾确保生效，即使用户自定义模板没写 {LANGUAGE_INSTRUCTION} 变量也有效。
    systemPrompt += "\n\n" + pv.languageInstruction()

    if (settings.customSystemPrompt.isNotBlank()) {
        systemPrompt += "\n\n【用户附加指令】\n" + settings.customSystemPrompt
    }

    // 会话专用提示词：与桌面端 DesktopAgent.runTurn 的 sessionPrompt 参数对齐
    if (sessionPrompt.isNotBlank()) {
        systemPrompt += "\n\n【本会话专用指令】\n" + sessionPrompt
    }

    if (settings.enableMemory) {
        // 按本轮用户问题检索记忆 + 知识库资料，而不是固定注入最近 20 条。
        val memQuery = history.lastOrNull { it.role == "user" }?.content.orEmpty()
        val mem = MemoryStore.toPromptString(context, query = memQuery)
        if (mem.isNotBlank()) systemPrompt = "$systemPrompt\n\n$mem"
        val kbPrompt = try {
            net.xinkong.furagent.shared.knowledge.KnowledgeTools.renderForPrompt(
                context.filesDir, memQuery
            )
        } catch (_: Exception) {
            ""
        }
        if (kbPrompt.isNotBlank()) systemPrompt = "$systemPrompt\n\n$kbPrompt"
        // 稳定画像：比「检索命中的碎片」优先级更高，因为它每轮都在场。
        // 没有画像时（首次使用、素材太少）这里是空串，不占上下文。
        val profilePrompt = try {
            net.xinkong.furagent.shared.profile.UserProfile.renderForPrompt(context.filesDir)
        } catch (_: Exception) {
            ""
        }
        if (profilePrompt.isNotBlank()) systemPrompt = "$systemPrompt\n\n$profilePrompt"
        // 记忆地图：一行一个主题，让模型知道「一共记了哪些事」。
        // 与检索注入互补——检索负责取细节，地图负责show全貌；不展开原文以免重复占 token。
        val digestPrompt = try {
            net.xinkong.furagent.shared.memory.MemoryDigest.renderForPrompt(context.filesDir)
        } catch (_: Exception) {
            ""
        }
        if (digestPrompt.isNotBlank()) systemPrompt = "$systemPrompt\n\n$digestPrompt"
        // 项目/任务画像（工作记忆层）：只描述「此刻在做什么」，带 1 小时 TTL 自动过期。
        // 与稳定画像分开注入，是为了让项目上下文既在场、又不会污染「关于你」的长期结论。
        val projectPrompt = try {
            net.xinkong.furagent.shared.profile.ProjectProfile.renderForPrompt(
                context.filesDir,
                PlanTasks.latestForUi(history.map { it.content })
            )
        } catch (_: Exception) {
            ""
        }
        if (projectPrompt.isNotBlank()) systemPrompt = "$systemPrompt\n\n$projectPrompt"
        // 程序性记忆：找一条最接近的已知执行路径，作为「参考」而不是「指令」。
        // 匹配不到或相似度不够时返回空串，不占上下文。
        val pathPrompt = try {
            net.xinkong.furagent.shared.playbook.Playbook
                .renderForPrompt(context.filesDir, memQuery)
        } catch (_: Exception) {
            ""
        }
        if (pathPrompt.isNotBlank()) systemPrompt = "$systemPrompt\n\n$pathPrompt"
    }

    if (settings.disabledTools.isNotEmpty()) {
        systemPrompt += "\n\n以下工具已被用户在设置中禁用，禁止调用：${
            settings.disabledTools.joinToString(", ")
        }"
    }

    // 工作模式：默认由系统按用户本轮输入自动判定，用户无需手动切；
    // 设置里若显式锁定 plan/ask/agent，则以锁定值为准。
    val lastUserText = history.lastOrNull { it.role == "user" }?.content.orEmpty()
    val workMode = WorkMode.resolve(settings.workMode, lastUserText)
    AgentLogger.log(
        "SYS",
        "[模式] 本轮=${workMode.displayName}，依据=\"${lastUserText.take(40)}\""
    )
    if (workMode.instruction.isNotBlank()) {
        systemPrompt += "\n\n【本轮工作模式由系统自动判定】\n" + workMode.instruction
    }
    val expert = ExpertPreset.fromId(settings.expertPreset).instruction
    if (expert.isNotBlank()) systemPrompt += "\n\n" + expert

    // 任务规划交给 AI 自己判断：注入执行规范 + 回注上一轮未完成的清单进度。
    // 手动锁定 plan/ask 时不注入（toolsEnabled=false）。
    if (workMode.toolsEnabled) {
        systemPrompt += "\n\n" + PlanTasks.PROTOCOL
        systemPrompt += "\n\n【MCP 服务器管理】接入 / 查看 / 更新 / 删除 / 测试 MCP 服务器时，直接调用 mcp_manage（op=${McpManageContract.OPS_TEXT}），不要读取或编辑 mcp.json，也不要让用户去设置页。改已有服务器先 op=get 拿完整配置（敏感值已遮盖），再用 op=update 只传要改的字段；接入后 op=test 验证，用 op=list_tools 看已发现工具；要调用 mcp__ 工具先用 tool_search / tool_load 加载。Android 端只支持 http / sse。"
        // 双端配置同步：走已有文件通道搬运配置包，不做实时云同步。
        if ("config_sync" !in settings.disabledTools) {
            systemPrompt += "\n\n【双端配置同步】用户要求把记忆 / 日记 / 知识库资料 / 脚本 / MCP 配置在手机与电脑之间同步时，用 config_sync：本端 op=export 生成配置包，通过 pc / phone_send_file 等文件通道发到另一端，另一端先 op=preview 再 op=import(confirm=true)。config_sync 不在常驻工具里，先用 tool_search 加载它的完整定义。"
        }
        // 用户明确要求或涉及历史事实时，先检索知识库再回答，不要凭印象猜。
        if ("kb_search" !in settings.disabledTools) {
            systemPrompt += "\n\n【知识库检索】涉及用户过往偏好、项目约定、历史决策、以前做过的事、上次做到哪、或已导入资料里的内容时，先调用 kb_search（传 query）检索再回答，不要凭印象猜，也不要只翻最近几条记忆；回答时说明依据来自哪条记忆/日记/资料。检索结果会标注「词面 / 语义 / 词面+语义」，语义命中说明字面不重合但意思接近，可以采信但要在回答里说明推断依据。需要把外部资料长期沉淀进知识库时，用 kb 工具 op=add / op=add_file（kb 不在常驻工具里，先用 tool_search 加载它的完整定义）。用户说「语义搜不到」「开了向量检索没效果」时，用 kb 的 op=stats 看向量条数、op=test_embedding 测连通、op=configure 改配置。"
        }
        // 用户画像：system 里可能有一段「关于用户」，用它调整称呼与沟通方式。
        if (settings.enableMemory) {
            systemPrompt += "\n\n【用户画像】如果 system 里带有「【关于用户 · 稳定画像】」，那是从长期记忆与工作日记归纳出的稳定信息（称呼、技术背景、偏好、沟通风格、禁忌）。据此调整称呼与表达方式，不要重复追问画像里已经写明的事；但画像可能滞后，与用户当前说法冲突时一律以用户最新说法为准，并顺手用 memory 工具更新过时条目。"
        }
        // 手机操作：教 AI 用「低轮次」的 op，避免 dump → 想 → action 的来回。
        // 用户的原话是「AI 工作看起来像残疾人，希望更流畅、更少轮次」。
        if ("ui" !in settings.disabledTools) {
            systemPrompt += """

【手机屏幕操作 · 用最少的轮次做完】
你在手机上操作 App 时，每一轮都要一次完整的模型往返，来回十次就慢得没法用。所以遵守这几条：

1. **要值不要树**：只想知道「屏幕上有什么内容」（读消息、读列表、读价格、读标题）时用 ui(op=query)，配合 fields 只取你需要的字段。例：读最近 20 条微信消息 → ui(op=query, resource_id=":id/message_tv", fields=["text"], max_results=20)。**不要**为了读内容先 dump 整棵树，几千个节点既慢又费 token。
2. **action 免 node_id**：ui(op=action, action="click", text=net.xinkong.furagent.shared.i18n.Localization.t("ui.sign_in")) 直接点，不用先 find 拿 id。同一屏要连续操作多个元素时才值得先 dump/find 拿 id。
3. **不要用固定 sleep 试探**：页面跳转、加载、弹窗之后用 ui(op=wait) 等条件——text 出现/消失、package_name 切换、stable_ms 界面稳定。这比「等两秒再 dump 看看」既快又准。
4. **多步合并成 batch**：点击 → 等待 → 输入 → 再点，这种确定的流程用 ui(op=batch, steps=[...]) 一次提交，本地顺序执行，只回汇总。不要一步一往返。
5. **只在陌生界面 dump 一次**：不知道界面结构时 dump 一次摸清，之后就转 query/action/wait。同一界面反复 dump 是浪费。
6. **别把自己读进去**：FurAgent 自己的悬浮面板和确认弹窗也在窗口里。做精准取值时用 package_name 限定目标 App（如 package_name="com.tencent.mm"），避免把面板上的文字当成页面内容。
7. 界面上标 (invisible) 的元素当前不可见，先等它可见再操作；标 {gN} 的同组节点通常并列（列表行、Tab）。

目标：一个「打开 App → 找到入口 → 填表 → 提交」的任务，控制在 3~5 轮内完成。
"""
        }
        // Termux：与 execute_shell 是两条通道，AI 容易选错，这里写清分工。
        if ("termux" !in settings.disabledTools) {
            systemPrompt += $$"""

【Termux 环境 · 什么时候用它】
独立 Linux 通道 `termux`（不在常驻工具里，先 tool_search 加载）。规则：
- 跑 python/git/node/gcc/apt → 用 `termux`，直接写程序名，不拼绝对路径；
- 改系统设置/读状态/am·pm → 用 `execute_shell`（Shizuku，shell 身份）；
- 两条通道删除拦截是同一套，别试图互相绕过。
用户说 termux 用不了 → 第一步 `termux(op=status)`，按它的诊断原文处理，不要靠猜。没装服务端 → `termux(op=setup)` 给用户一行命令执行一次即可，别反复尝试自动拉起。命令超时调大 `timeout_ms`；`pkg install`/`curl` 卡住先查 Termux 后台联网限制（设置→应用→Termux），本地命令断网照常能跑，不必换通道。
"""
        }
        // 用户本轮有新输入时，系统先判定旧清单是不是上轮遗留；
        // 是则注入「终止旧清单 + 重新规划」，而不是无条件续跑。
        val resume = PlanTasks.resumePrompt(history.map { it.role to it.content })
        if (resume.isNotBlank()) systemPrompt += "\n\n" + resume

        // 工作日记：写入规范 + 最近两天日记回注，让跨天任务能接上进度。
        // 用户在设置里禁用 diary 工具后不再注入，避免要求 AI 调用不存在的工具。
        if ("diary" !in settings.disabledTools) {
            systemPrompt += "\n\n" + DiaryProtocol.RULES
            val recentDiary = try {
                DiaryStore.recentForPrompt(context.filesDir)
            } catch (_: Exception) {
                ""
            }
            val diaryPrompt = DiaryProtocol.toPrompt(recentDiary)
            if (diaryPrompt.isNotBlank()) systemPrompt += "\n\n" + diaryPrompt
        }
    }

    // 被轮次截断丢掉的整段旧对话，用压缩模型压成事实总结，
    // 作为紧跟 system prompt 的下一条 system 消息注入（而不是直接丢掉）。
    val compactForThisTurn = compactProfileFor(settings, profile)
    val turnsForCompact = maxTurns.coerceAtLeast(1)
    val droppedForCompact = truncatedPrefix(
        history = history,
        maxTurns = turnsForCompact,
        minKeep = minOf(MIN_KEEP_MESSAGES, turnsForCompact * 2),
        roleOf = { it.role },
        typeOf = { it.type }
    )
    val conversationDigest = if (droppedForCompact.size >= 4 && compactForThisTurn != null) {
        // 本地模型（Ollama 等）可能没有独立 Key，回退用主模型的 Key
        val compactKey = compactForThisTurn.apiKey.ifBlank { profile.apiKey }
        val digest = compactConversation(
            compactForThisTurn.copy(apiKey = compactKey), droppedForCompact,
            history.firstOrNull()?.id ?: "session"
        )
        if (digest.isBlank()) {
            AgentLogger.log("SYS", "[压缩] 会话级压缩未产出摘要，本轮旧对话按轮次截断处理")
        }
        digest
    } else ""

    // 会话级压缩也记一笔完整记录：面板能展开看「旧对话被压成了什么」，
    // 而不是只显示一句「已压缩」。
    if (conversationDigest.isNotBlank()) {
        val raw = droppedForCompact.sumOf { it.content.length }
        ContextTraceStore.noteCompaction(
            CompactionRecord(
                summary = conversationDigest,
                savedChars = (raw - conversationDigest.length).coerceAtLeast(0),
                source = "conversation",
                trigger = "truncation",
                atMillis = System.currentTimeMillis()
            )
        )
    }

    val messages = JSONArray()
    messages.put(JSONObject().apply {
        put("role", "system")
        put("content", systemPrompt)
    })
    if (conversationDigest.isNotBlank()) {
        messages.put(JSONObject().apply {
            put("role", "system")
            put("content", conversationDigest)
        })
        AgentLogger.log("SYS", "[压缩] 已注入会话摘要 ${conversationDigest.length} 字")
    }
    // 压缩触发：不再只在「已经塞满」时才压，而是按上一轮实际用量提前收紧预算。
    // 「立即压缩」是用户手动强制，优先级最高。
    val forceCompact = ContextUsageStore.consumeCompactRequest()
    val compactDecision = CompactionPolicy.decide(
        settings.contextTokenBudgetK, ContextUsageStore.current().ratio, forceCompact
    )
    if (compactDecision.reason.isNotBlank()) AgentLogger.log("SYS", "[压缩] ${compactDecision.reason}")
    buildHistoryMessages(
        history, maxTurns, messages, supportsVision,
        budgetKTokens = compactDecision.effectiveBudgetK,
        profile = profile,
        compactProfile = compactForThisTurn,
        compactionTrigger = compactDecision.trigger
    )

    // 与桌面端一致：thinkingLevel 优先，否则只要模型支持就主动关闭。
    // 不再依赖 settings.disableThinking（默认 false 会导致什么都不发，
    // 而 DeepSeek 官方 API 默认开思考，返回 reasoning_content 触发 null 坑）。
    if (settings.thinkingLevel == ThinkingLevel.OFF && !profile.supportsDisableThinking) {
        AgentLogger.log("SYS", "当前模型 [${profile.name}] 不支持关闭深度思考，将使用服务端默认行为")
    }
    val toolFailureStreak = mutableMapOf<String, Int>()
    val maxLoops = settings.maxToolCallLoops.coerceAtLeast(1)
    // 任务清单自动续跑计数：防止模型反复输出同一份未完成清单导致死循环。
    var planContinueCount = 0

    // 跨轮次累积"已通过 tool_search / tool_load 加载过"的工具名。
    // 每次 API 请求的 tools 数组 = 核心工具 + 已加载工具 + 元工具。
    val loadedToolNames = mutableSetOf<String>()

    // 真实 token 用量：OpenAI 兼容流式默认不返回 usage，需要显式请求。
    // 部分中转/本地模型不认 stream_options 会 400，命中后本会话自动降级不再发送。
    var requestStreamUsage = true

    // 工作日记：本轮是否已写、是否已提醒、执行了多少个「真干活」的工具。
    // 用户要求「每完成一个任务写一次日记」，这条靠系统兜底而不是靠模型自觉。
    var diaryWritten = false
    var diaryNudged = false
    var workToolCalls = 0

    repeat(maxLoops) { loopIndex ->
        currentCoroutineContext().ensureActive()
        recorder?.beginTurn()

        onEvent(AgentEvent(
            "thinking",
            net.xinkong.furagent.shared.i18n.Localization.t(
                if (loopIndex == 0) "ui.thinking" else "ui.continue_thinking"
            )
        ))
        AgentLogger.log("REQUEST", "第 ${loopIndex + 1} 轮（已加载额外工具 ${loadedToolNames.size} 个）")

        val promptTokens = estimateMessagesTokens(messages)

        // 每轮重新构建 tools（loadedToolNames 会变化）
        val availableTools = if (workMode.toolsEnabled) {
            ToolRegistry.getToolsWithLoaded(settings, loadedToolNames)
        } else {
            JSONArray()
        }

        // 上报本轮上下文用量（输入区右下角面板订阅这个值）。
        val measured = ContextUsageMeter.measure(
            messages = messages,
            tools = availableTools,
            budgetK = settings.contextTokenBudgetK,
            sessionId = ""
        )
        ContextUsageStore.report(measured)

        // 上下文回溯埋点：本轮到底注入了哪些段、加载了哪些工具、丢了什么。
        // 之前只有五段估算数字，用户看到「已用 60%」却无从查起。
        ContextTraceStore.report(
            ContextTrace(
                sessionId = history.firstOrNull()?.id ?: "session",
                atMillis = System.currentTimeMillis(),
                loopIndex = loopIndex,
                entries = listOf(
                    ContextTraceEntry(
                        "系统提示词", "system",
                        messages.optJSONObject(0)?.optString("content", "")?.length ?: 0,
                        measured.systemTokens,
                        messages.optJSONObject(0)?.optString("content", "")?.take(80).orEmpty()
                    ),
                    ContextTraceEntry(
                        "工具定义", "tools",
                        availableTools.toString().length,
                        measured.toolsTokens + measured.connectorTokens + measured.skillTokens,
                        "核心工具 + 本轮已加载 ${loadedToolNames.size} 个"
                    ),
                    ContextTraceEntry(
                        "对话消息", "messages",
                        (0 until messages.length()).sumOf { i ->
                            messages.optJSONObject(i)?.optString("content", "")?.length ?: 0
                        },
                        measured.messagesTokens,
                        "共 ${messages.length()} 条消息"
                    )
                ),
                loadedTools = loadedToolNames.sorted(),
                dropped = buildList {
                    if (conversationDigest.isNotBlank()) {
                        add("轮次截断的旧对话已压成 ${conversationDigest.length} 字摘要回注")
                    }
                    val c = ContextUsageStore.lastCompaction.value
                    if (c.compacted) add("工具过程压缩，省 ${c.savedChars} 字符")
                },
                estimated = ApiTokenUsage(promptTokens, 0, promptTokens, "estimate")
            )
        )

        val isAnthropic = ApiProtocol.normalize(profile.protocol) == ApiProtocol.ANTHROPIC

        val body = if (isAnthropic) {
            // Anthropic Messages 协议：消息结构、工具定义、system 位置都不同，
            // 由 AnthropicCompat 统一转换。思考强度/惩罚参数 Anthropic 不支持，忽略。
            AnthropicCompat.buildRequestBody(
                model = profile.model,
                openAiMessages = messages,
                openAiTools = availableTools,
                temperature = profile.temperature,
                stream = true
            )
        } else {
            JSONObject().apply {
                put("model", profile.model)
                put("messages", messages)
                put("tools", availableTools)
                // 温度从 profile 读，默认 0.1（Agent 场景要稳定调工具）
                put("temperature", profile.temperature)
                // 惩罚参数：只在非默认值时发送。
                // 很多中转站/本地模型不认这两个字段，无脑发送可能直接 400。
                if (profile.presencePenalty != 0.0) put("presence_penalty", profile.presencePenalty)
                if (profile.frequencyPenalty != 0.0) put("frequency_penalty", profile.frequencyPenalty)
                put("stream", true)
            }
        }
        if (!isAnthropic) {
            if (settings.thinkingLevel != ThinkingLevel.OFF) {
                // 主动开启思考（全局设置），优先级高于全局关闭开关
                applyEnableThinking(body, profile.baseUrl, settings.thinkingLevel)
            } else if (profile.supportsDisableThinking) {
                applyDisableThinking(body, profile.baseUrl)
            }
            // 让服务端在流末尾回一个 usage-only chunk，拿到真实 token 而非估算。
            if (requestStreamUsage) {
                body.put("stream_options", JSONObject().put("include_usage", true))
            } else {
                body.remove("stream_options")
            }
        }

        val response: okhttp3.Response
        var retryCount = 0
        try {
            response = httpWithRetry(
                onRetry = { code, attempt, maxAttempts, waitMs ->
                    retryCount = attempt
                    val hint = if (code == 0) {
                        "网络异常，${waitMs / 1000}s 后重试（$attempt/$maxAttempts）…"
                    } else {
                        ApiErrorInfo
                            .retryHint(code, attempt, maxAttempts, waitMs)
                    }
                    onEvent(AgentEvent("thinking", hint))
                },
                buildRequest = {
                    val builder = Request.Builder()
                        .url(profile.baseUrl)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("Accept", "text/event-stream")
                    if (isAnthropic) {
                        // Anthropic 用 x-api-key，不是 Bearer
                        builder.addHeader("x-api-key", profile.apiKey)
                        builder.addHeader("anthropic-version", AnthropicCompat.API_VERSION)
                    } else {
                        builder.addHeader("Authorization", "Bearer ${profile.apiKey}")
                    }
                    builder
                        .post(body.toString().toRequestBody("application/json".toMediaType()))
                        .build()
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AgentLogger.log("ERR", "网络请求失败：${e.message}")
            onEvent(AgentEvent("thinking", ""))
            // 不走 assistant_text，避免占 AI 聊天气泡
            onError("网络请求失败 · ${e.message ?: "未知错误"}")
            return ""
        }

        if (!response.isSuccessful) {
            // okhttp 5.x：body 是 non-null
            val errStr = response.use { it.body.string() }
            // 部分中转/本地模型不认 stream_options，直接 400，且错误体往往只写
            // "Invalid parameter" 不带字段名，靠文案匹配会漏判导致一直 400。
            // 改为首次 400 就无条件去掉该字段重跑一轮；若仍 400，
            // requestStreamUsage 已置 false，下一轮会走正常报错分支，不会死循环。
            if (response.code == 400 && requestStreamUsage && !isAnthropic) {
                requestStreamUsage = false
                AgentLogger.log("SYS", "当前接口不支持 stream_options，已降级；本会话改用估算用量")
                onEvent(AgentEvent("thinking", "接口不支持精确用量统计，已自动降级并重试…"))
                return@repeat
            }
            AgentLogger.log("ERR", "HTTP ${response.code}: $errStr")
            onEvent(AgentEvent("thinking", ""))
            // 简短文案：`HTTP 429 · 用量配额已用尽`
            onError(ApiErrorInfo.format(response.code, errStr))
            return ""
        }

        val contentBuilder = StringBuilder()
        val reasoningBuilder = StringBuilder()
        var toolCalls: MutableMap<Int, ToolCallAccumulator> = mutableMapOf()
        var finishReason = ""
        var apiUsage: ApiUsage? = null

        try {
            // okhttp 5.x：body 是 non-null，去掉多余的 ?.
            response.body.source().use { source ->
                val onContentCb: (String) -> Unit = { content ->
                    contentBuilder.append(content)
                    onStreamChunk(content)
                }
                val onReasoningCb: (String) -> Unit = { r ->
                    reasoningBuilder.append(r)
                    onEvent(AgentEvent("reasoning", r))
                }
                val onParseErrorCb: (String, String) -> Unit = { cls, data ->
                    AgentLogger.log(
                        "ERR",
                        "SSE 单行 JSON 解析失败：$cls，行：${data.take(150)}"
                    )
                }
                val parsed = if (isAnthropic) {
                    AnthropicCompat.parseSseStream(
                        readLine = { source.readUtf8Line() },
                        onContent = onContentCb,
                        onReasoning = onReasoningCb,
                        onParseError = onParseErrorCb
                    )
                } else {
                    parseSseStream(
                        readLine = { source.readUtf8Line() },
                        onContent = onContentCb,
                        onReasoning = onReasoningCb,
                        onParseError = onParseErrorCb
                    )
                }
                toolCalls = parsed.toolCalls
                finishReason = parsed.finishReason
                apiUsage = parsed.apiUsage
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AgentLogger.log("ERR", "SSE 解析失败：${e.message}")
            onEvent(AgentEvent("thinking", ""))
            val msg = "流式解析失败：${e.message ?: "未知错误"}"
            onEvent(AgentEvent("assistant_text", msg))
            return msg
        } finally {
            AgentSession.clearCall()
            try { response.close() } catch (_: Exception) { }
        }

        val contentStr = contentBuilder.toString()

        val completionTokens = estimateCompletionTokens(contentBuilder, toolCalls)
        // 服务端返回 usage 就以真实值记账并推送回溯面板，否则退回本地估算。
        val real = apiUsage
        if (real != null) {
            TokenStats.add(
                real.promptTokens.toLong(),
                real.completionTokens.toLong(),
                real.totalTokens.toLong()
            )
            ContextTraceStore.noteApiUsage(
                history.firstOrNull()?.id ?: "session",
                real.promptTokens, real.completionTokens, real.protocol
            )
        } else {
            TokenStats.add(
                promptTokens.toLong(),
                completionTokens.toLong(),
                (promptTokens + completionTokens).toLong()
            )
        }

        val hasFakeToolCall = FAKE_TOOL_PATTERN.containsMatchIn(contentStr)
        if (toolCalls.isEmpty() && hasFakeToolCall) {
            AgentLogger.log("ERR", "检测到伪造工具调用文本，已拦截并重试")
            messages.put(JSONObject().apply {
                put("role", "user")
                put("content", "（系统纠正）你的上一条回复里出现了 \"[工具调用]\" 之类的文本。" +
                        "请不要在正文中书写这类字样。需要执行操作时必须使用 tools 字段调用工具；" +
                        "不需要则用自然语言回答。")
            })
            onEvent(AgentEvent("thinking", "检测到伪造工具调用，重试中..."))
            return@repeat
        }

        if (toolCalls.isEmpty()) {
            onEvent(AgentEvent("thinking", ""))
            val finalText = contentStr.ifBlank { "（AI 无回复）" }

            // 硬推进：清单还有未完成项时，系统不允许本轮结束，
            // 追加进度消息让模型继续执行下一项（不依赖模型自律）。
            val openTasks = PlanTasks.parse(finalText)
            val hasOpen = PlanTasks.hasPending(openTasks)
            // 模型在请示 / 缺信息时即使带了清单也不能续跑，否则会吞掉请示。
            val waitingForUser = PlanTasks.isWaitingForUser(finalText)
            if (hasOpen && !waitingForUser &&
                planContinueCount < PlanTasks.MAX_AUTO_CONTINUE &&
                loopIndex < maxLoops - 1
            ) {
                planContinueCount++
                // 先把本轮回复放回上下文，再追加系统续跑指令，保持对话结构完整。
                messages.put(JSONObject().apply {
                    put("role", "assistant")
                    put("content", finalText)
                })
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", PlanTasks.continuePrompt(openTasks))
                })
                onEvent(AgentEvent("assistant_text", finalText, reasoning = reasoningBuilder.toString()))
                AgentLogger.log("SYS", "[任务] 清单未完成，自动续跑第 $planContinueCount 次")
                return@repeat
            }

            // 达上限但仍有未完成项：必须让用户知道，不能静默当成功结束。
            if (hasOpen && !waitingForUser) {
                onEvent(AgentEvent(
                    "thinking",
                    "任务清单还有未完成项，但已达到自动续跑上限（${PlanTasks.MAX_AUTO_CONTINUE} 次）。" +
                        "已停止自动推进，你可以回复「继续」接着做。"
                ))
            }

            // 硬约束：本轮真干了活却没写日记，系统拦一次让模型补上。
            if (!diaryWritten && !diaryNudged && workToolCalls >= 1) {
                diaryNudged = true
                messages.put(JSONObject().apply {
                    put("role", "assistant")
                    put("content", finalText)
                })
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", DiaryProtocol.NUDGE)
                })
                onEvent(AgentEvent("assistant_text", finalText, reasoning = reasoningBuilder.toString()))
                AgentLogger.log("SYS", "[日记] 本轮未写工作日记，已拦截并提醒一次")
                return@repeat
            }

            onEvent(AgentEvent("assistant_text", finalText, reasoning = reasoningBuilder.toString()))
            onEvent(AgentEvent("final", finalText))
            return finalText
        }

        if (contentStr.isNotBlank()) {
            onEvent(AgentEvent("assistant_text", contentStr))
        }

        // 本轮 reasoning 作为独立消息落库（先于工具调用）。
        // 这样历史会话里能看到「思考过程 → 工具调用 → 思考过程 → ...」的完整过程。
        if (reasoningBuilder.isNotEmpty()) {
            onEvent(AgentEvent("reasoning_msg", reasoningBuilder.toString()))
        }

        // 截断检测：arguments 不是合法 JSON 说明输出被 max_tokens 截断。
        // 之前半截 JSON 解析失败后静默降级成空参数，工具收到空参数，
        // 表现为「只执行了一部分」，而模型不知道发生了什么会反复重试。
        val truncated = toolCalls.filterValues { acc ->
            val a = acc.arguments.toString().trim()
            a.isNotEmpty() && try {
                JSONObject(a); false
            } catch (_: Exception) { true }
        }
        if (truncated.isNotEmpty()) {
            val detail = truncated.entries.joinToString("\n") { (idx, acc) ->
                "· ${acc.name.ifBlank { "(未命名)" }}（第 ${idx + 1} 个）：参数 ${acc.arguments.length} 字符"
            }
            AgentLogger.log("ERR", "工具参数被截断（finish_reason=$finishReason）：${truncated.keys}")
            onEvent(AgentEvent("thinking", ""))
            val msg = "输出被截断了，工具参数不完整，已阻止执行。\n\n" +
                    "原因：${if (finishReason == "length") "达到 max_tokens 上限" else "流意外结束"}\n" +
                    "受影响：\n$detail\n\n" +
                    "处理建议：\n" +
                    "1. 把大文件拆成多次写入（先写骨架，再用 append=true 追加）\n" +
                    "2. 减少单次输出的代码量\n" +
                    "3. 到设置里调大该模型的 max_tokens"
            onEvent(AgentEvent("assistant_text", msg))
            onEvent(AgentEvent("final", msg))
            return msg
        }

        // 给每个 tool_call 算一个稳定的 id
        val callIds = mutableMapOf<Int, String>()
        toolCalls.toSortedMap().forEach { (idx, acc) ->
            val stableId = acc.id.ifBlank {
                "${acc.name.ifBlank { "tool" }}_${loopIndex}_$idx"
            }
            callIds[idx] = stableId
        }

        val cleanAssistant = JSONObject().apply {
            put("role", "assistant")
            put("content", contentStr.ifBlank { "" })
            put("tool_calls", JSONArray().apply {
                toolCalls.toSortedMap().forEach { (idx, acc) ->
                    put(JSONObject().apply {
                        put("id", callIds[idx])
                        put("type", "function")
                        put("function", JSONObject().apply {
                            put("name", acc.name)
                            put("arguments", acc.arguments.toString())
                        })
                    })
                }
            })
        }
        messages.put(cleanAssistant)

        // 并行化改造 工具执行
        //   1. 先按顺序把 tool_call 占位 emit 出去（保持 UI 顺序）
        //   2. 判断是否含元工具：含则整体串行（元工具会改 loadedToolNames）
        //   3. 否则并行执行，用 supervisorScope 保证单个失败不取消整批
        //   4. 结果按 idx 收集后，串行收尾（emit tool_result + 失败计数 + messages.put）
        //   5. vision drain 移到循环外，只做一次
        val sortedCalls = toolCalls.toSortedMap().toList()
        val hasMetaTool = sortedCalls.any {
            it.second.name == "tool_search" || it.second.name == "tool_load" ||
                it.second.name == "reexecute" ||
                it.second.name == net.xinkong.furagent.shared.util.AskUserContract.TOOL_NAME
        }

        // 1. 推 tool_call 占位
        // 并行可见性 并行批次给同批调用写同一个 parallelGroup，
        // UI 据此把同批条目収进「并行 N」分组，用户能看出这几个是一起跑的。
        val parallelTag = if (!hasMetaTool && sortedCalls.size > 1) {
            "pg_${System.currentTimeMillis()}_$loopIndex"
        } else ""
        sortedCalls.forEach { (idx, acc) ->
            val stableId = callIds[idx]!!
            val args = try {
                JSONObject(sanitizeJsonControlChars(acc.arguments.toString()))
            } catch (_: Exception) { JSONObject() }
            val friendlyName = ToolRegistry.displayName(acc.name)
            onEvent(AgentEvent(
                "tool_call", "$friendlyName\n${args.toString(2)}", acc.name, stableId,
                parallelGroup = parallelTag
            ))
        }

        // 2/3. 执行（串行或并行）
        val results = LinkedHashMap<Int, String>()
        if (hasMetaTool || sortedCalls.size <= 1) {
            // 串行路径：含元工具或只有一个工具
            sortedCalls.forEach { (idx, acc) ->
                currentCoroutineContext().ensureActive()
                // 用户已点停止就不再执行后续工具
                if (cancelled()) {
                    AgentLogger.log("TOOL", "已取消，跳过工具 ${acc.name}")
                    return@forEach
                }
                val args = try {
                    JSONObject(sanitizeJsonControlChars(acc.arguments.toString()))
                } catch (e: Exception) {
                    AgentLogger.log("ERR", "工具 ${acc.name} 参数解析失败：${e.javaClass.simpleName}: ${e.message}")
                    JSONObject()
                }
                AgentLogger.log("TOOL", "调用（串行）：${acc.name}")
                results[idx] = runOneToolForAgent(acc.name, args, context, settings, loadedToolNames, messages)
            }
        } else {
            // 并行路径
            AgentLogger.log(
                "TOOL",
                "并行执行 ${sortedCalls.size} 个工具：${sortedCalls.map { it.second.name }}"
            )
            val executed = supervisorScope {
                sortedCalls.map { (idx, acc) ->
                    async {
                        // 并行分支也要查，否则点停止后仍会全部跑完
                        if (cancelled()) {
                            AgentLogger.log("TOOL", "已取消，跳过工具 ${acc.name}")
                            return@async idx to "失败：用户已停止"
                        }
                        val args = try {
                            JSONObject(sanitizeJsonControlChars(acc.arguments.toString()))
                        } catch (e: Exception) {
                            AgentLogger.log("ERR", "工具 ${acc.name} 参数解析失败：${e.javaClass.simpleName}: ${e.message}")
                            JSONObject()
                        }
                        val r = try {
                            runOneToolForAgent(acc.name, args, context, settings, loadedToolNames, messages)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            AgentLogger.log(
                                "ERR",
                                "并行工具 ${acc.name} 抛出异常：${t.javaClass.simpleName}: ${t.message}"
                            )
                            "执行异常：${t.javaClass.simpleName}: ${t.message}"
                        }
                        idx to r
                    }
                }.awaitAll()
            }
            executed.forEach { (idx, r) -> results[idx] = r }
        }

        // 4. 串行收尾
        sortedCalls.forEach { (idx, acc) ->
            currentCoroutineContext().ensureActive()

            val stableId = callIds[idx]!!
            val args = try {
                JSONObject(sanitizeJsonControlChars(acc.arguments.toString()))
            } catch (_: Exception) { JSONObject() }
            val friendlyName = ToolRegistry.displayName(acc.name)
            val rawResult = results[idx] ?: "失败：工具未执行"

            onEvent(AgentEvent("tool_result", rawResult, acc.name, stableId, parallelGroup = parallelTag))
            // 执行路径采集：成功与失败都记，失败点就是「弯路」。
            recorder?.step(acc.name, args.toString(), rawResult)

            // 日记状态跟踪：写成功才算写过；元工具/查询类不算「干活」。
            if (acc.name == "diary") {
                if (args.optString("op").lowercase() == "write" && !isToolFailure(rawResult)) {
                    diaryWritten = true
                }
            } else if (acc.name !in NON_WORK_TOOLS) {
                workToolCalls++
            }

            // 失败重试计数（元工具跳过）
            if (acc.name !in setOf("tool_search", "tool_load")) {
                val sig = toolSignature(acc.name, args)
                if (isToolFailure(rawResult)) {
                    val streak = (toolFailureStreak[sig] ?: 0) + 1
                    toolFailureStreak[sig] = streak
                    AgentLogger.log("ERR", "工具 ${acc.name} 失败第 $streak 次（签名：${sig.take(80)}）")
                    if (streak >= TOOL_FAILURE_STREAK_LIMIT) {
                        AgentLogger.log("ERR", "工具连续失败 $TOOL_FAILURE_STREAK_LIMIT 次，中断循环")
                        onEvent(AgentEvent("thinking", ""))
                        val msg = "我连续 $TOOL_FAILURE_STREAK_LIMIT 次用相同参数调用" +
                                "「$friendlyName」都失败了，停止重试。\n\n" +
                                "最后一次错误：${rawResult.take(300)}"
                        onEvent(AgentEvent("assistant_text", msg))
                        onEvent(AgentEvent("final", msg))
                        return msg
                    }
                } else {
                    toolFailureStreak.remove(sig)
                }
            }

            messages.put(JSONObject().apply {
                put("role", "tool")
                put("tool_call_id", stableId)
                put("content", rawResult)
            })
        }

        // 5. vision drain：本轮所有工具跑完后统一 drain 一次（对齐桌面端）
        val pending = VisionHelper.drainPendingImages()
        if (pending.isEmpty()) {
            // nothing
        } else if (supportsVision) {
            messages.put(
                VisionHelper.buildMultiModalUserMessage(
                    "以下是我刚获取的图片，请基于图片内容继续。",
                    pending
                )
            )
            onEvent(AgentEvent("thinking", "已附加 ${pending.size} 张图片"))
        } else {
            AgentLogger.log(
                "SYS",
                "模型 [${profile.name}] 不支持 vision，已丢弃 ${pending.size} 张待附加图片"
            )
        }
    }

    onEvent(AgentEvent("thinking", ""))
    val finalMsg = "已达到工具调用最大轮数（$maxLoops），请重试"
    onEvent(AgentEvent("assistant_text", finalMsg))
    return finalMsg
}