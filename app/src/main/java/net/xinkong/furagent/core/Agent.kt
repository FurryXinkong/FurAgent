package net.xinkong.furagent.core

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.data.SessionSampling

import android.content.Context
import kotlinx.coroutines.*
import net.xinkong.furagent.data.*
import net.xinkong.furagent.shared.*
import net.xinkong.furagent.shared.prompt.AgentPrompts
import net.xinkong.furagent.shared.playbook.PathRecorder
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.tools.ToolSchemaCompact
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

${net.xinkong.furagent.shared.prompt.AgentPrompts.TOOL_DISCOVERY}
${net.xinkong.furagent.shared.prompt.AgentPrompts.REEXECUTE}

${net.xinkong.furagent.shared.prompt.AgentPrompts.CONTENT_HANDLES}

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

[Batching] Follow [Parallel Tool Calls] in the behavior guidance for the full rules. On this phone: batch independent read_file / list_files / file_op(create) together; file_op(op=edit) overwrites the whole file, so send edits to different files as parallel calls in one message.

${net.xinkong.furagent.shared.prompt.AgentPrompts.SUB_AGENTS}

[Paths] Aliases: sdcard/internal storage/root → /sdcard; Downloads → /sdcard/Download; Images → /sdcard/DCIM; Documents → /sdcard/Documents; Music → /sdcard/Music.
Output directories (under /sdcard/FurAgent/): downloads / images (generated) / temp / screenshots (kept as long as the chat record exists; deleted records are cleaned) / scripts / exports (falls back to the app-private directory when no external-storage permission). Unless the user specifies another path.

[Working Directory] execute_shell runs via Shizuku; default cwd is / (root), not /sdcard and not the user's directory. For relative paths, cd first or use absolute paths.

${net.xinkong.furagent.shared.prompt.AgentPrompts.NEEDS_USER_DECISION}

${net.xinkong.furagent.shared.prompt.AgentPrompts.failureHandling(TOOL_FAILURE_STREAK_LIMIT, "follow the system permission request")}

${net.xinkong.furagent.shared.prompt.AgentPrompts.CONTEXT_COMPACTION}

${net.xinkong.furagent.shared.prompt.AgentPrompts.MEMORY}

${net.xinkong.furagent.shared.prompt.AgentPrompts.BEHAVIOR}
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
        "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}连接失败：${e.message}"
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
    sessionPrompt: String = "",
    /** 会话级采样覆盖；null 字段继承模型档位默认值。 */
    sampling: SessionSampling? = null,
    /**
     * 中断续写前缀：非空时把它作为一条 assistant prefill 放进请求 messages 末尾，
     * 模型会接着这个半句话继续写；回来后与续写内容合并成同一条消息。
     * 传空串表示普通新回合。
     */
    continuationPrefix: String = "",
    /**
     * 运行中排队消息：每轮工具循环开头取队首注入。
     * 桌面端早已在循环间注入，手机端过去只在整轮结束后另起一轮——
     * 用户在 AI 跑长任务时补的消息要等几分钟才被看到，还会重复计费。
     * 返回 content 与 imagePaths；没有队列时返回 null。
     */
    takeQueuedUserMessage: (suspend () -> Pair<String, List<String>>?)? = null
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
                sampling = sampling,
                continuationPrefix = continuationPrefix,
                takeQueuedUserMessage = takeQueuedUserMessage,
                recorder = recorder,
                // 压缩只重写请求视图，UI 历史一条不删（人是人，看消息不花 token）。
                // 摘要条由「立即压缩」入口置顶插入；这里不再用短历史覆盖 currentHistory。
                onHistoryRewritten = { _ -> },
                onEvent = { event ->
                    mainHandler.post {
                        when (event.type) {
                            "thinking" -> onThinking(event.content)

                            "reasoning" -> onReasoning(event.content)

                            "queued_user" -> {
                                // 运行中注入的排队消息：与正常用户输入一样进历史并立即落盘。
                                currentHistory = currentHistory + ChatMessage(
                                    role = "user",
                                    content = event.content,
                                    imagePaths = event.imagePaths
                                )
                                onHistoryChanged(currentHistory)
                                onStreamCommit()
                            }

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
                                val merged = net.xinkong.furagent.shared.data.MessageContinuation
                                    .merge(continuationPrefix, event.content)
                                currentHistory = currentHistory + ChatMessage(
                                    role = "assistant",
                                    content = merged,
                                    type = "text",
                                    reasoning = event.reasoning,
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
            // 与桌面端一致：异常走灰色系统胶囊（像 QQ「消息已撤回」），
            // 不再伪装成 AI 的普通回复，也不占聊天气泡。
            currentHistory = currentHistory + ChatMessage(
                role = "system",
                type = "system_note",
                content = "本轮执行异常已中断：${e.javaClass.simpleName}: ${e.message ?: "未知错误"}"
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

/**
 * 用户点「立即压缩」时当场压缩：切出旧消息 → 调压缩模型 → 产出摘要。
 * 不改 UI 历史，由调用方置顶摘要条、原消息一条不删。
 */
suspend fun compactNow(
    settings: AppSettings,
    history: List<ChatMessage>,
    sessionId: String
): ManualCompactOutcome {
    val main = settings.currentProfile()
        ?: return ManualCompactOutcome(failure = ManualCompactFailure.NO_PROFILE)
    val profile = compactProfileFor(settings, main)
        ?: return ManualCompactOutcome(failure = ManualCompactFailure.NO_PROFILE)
    val clean = history.filterNot { it.type == ConversationCompactor.SUMMARY_TYPE }
    val active = ConversationCompactor.activeView(sessionId, clean)
    val compactInput = ConversationCompactor.compactionInput(active, clean)
    val split = ConversationCompactor.splitForManualCompaction(compactInput)
    if (!split.shouldCompact) return ManualCompactOutcome(failure = ManualCompactFailure.NO_CONTENT)
    val digest = compactConversation(
        profile.copy(), split.toSummarize, sessionId,
        boundaryId = ConversationCompactor.boundaryOf(sessionId, split),
        minSourceChars = 120
    )
    if (digest.isBlank()) {
        val detail = ConversationCompactor.lastError
        AgentLogger.log("SYS", "[压缩失败] ${detail ?: "unknown error"}")
        return ManualCompactOutcome(failure = ManualCompactFailure.LLM_FAILED, detail = detail)
    }
    val raw = split.toSummarize.sumOf { it.content.length }
    ContextTraceStore.noteCompaction(
        CompactionRecord(
            summary = digest,
            savedChars = (raw - digest.length).coerceAtLeast(0),
            source = "conversation",
            trigger = "manual",
            atMillis = System.currentTimeMillis()
        )
    )
    return ManualCompactOutcome(
        result = ManualCompactResult(digest, split.toSummarize.size, (raw - digest.length).coerceAtLeast(0))
    )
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
    sessionKey: String,
    boundaryId: String = "",
    minSourceChars: Int = 300
): String {
    val entries = dropped
        .map {
            // 上一轮摘要必须原文进入压缩输入，formatEntry 会把 system 截断到 300 字，累积压缩会丢上下文。
            if (it.type == ConversationCompactor.SUMMARY_TYPE) it.content
            else ConversationCompactor.formatEntry(it.role, it.type, it.content)
        }
        .filter { it.isNotBlank() }
    val oneShot = OneShotConfig(
        baseUrl = cfg.baseUrl, apiKey = cfg.apiKey, model = cfg.model,
        protocol = cfg.protocol, maxTokens = 2000, temperature = 0.2, timeoutSeconds = 60
    )
    AgentLogger.log("SYS", "[压缩] 会话级压缩 ${dropped.size} 条旧消息，模型=${cfg.name}")
    return ConversationCompactor.summarize(
        sessionKey, entries,
        llm = { s, u -> LlmOneShot.complete(oneShot, s, u) },
        boundaryId = boundaryId,
        minSourceChars = minSourceChars
    )
}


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
    supportsVision: Boolean
) {
    // history 由调用方压缩后传入（1 条摘要 + 最近 10 条原消息），此处不再截断。
    val recent = history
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
                            "构建历史消息时解析工具参数失败（$toolName）：${e.describe}，原始：${argsPart.take(200)}"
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
            "compaction" -> {
                // 会话摘要：作为稳定的 system 消息注入，位于历史最前面，构成不变前缀。
                messages.put(JSONObject().apply {
                    put("role", "system")
                    put("content", msg.content)
                })
                i += 1
            }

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
): ToolResult {
    return when (name) {
        "tool_search" -> {
            val query = args.optString("query", "").trim()
            val category = args.optString("category", "").trim()
            if (query.isBlank()) {
                ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}tool_search 需要 query 参数")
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
                ToolResult.ok(text)
            }
        }
        "tool_load" -> {
            val toolName = args.optString("name", "").trim()
            if (toolName.isBlank()) {
                ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}tool_load 需要 name 参数")
            } else {
                val text = ToolRegistry.loadToolForAgent(toolName, settings)
                val failed = isToolFailure(text)
                if (!failed) {
                    loadedToolNames.add(toolName)
                    AgentLogger.log("TOOL", "tool_load 加载 $toolName 成功")
                }
                if (failed) ToolResult.fail(text) else ToolResult.ok(text)
            }
        }
        "reexecute" -> {
            val resolved = ToolReplay.resolve(messages, args)
            if (!resolved.ok) {
                ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${resolved.error}")
            } else {
                val target = resolved.resolved!!
                AgentLogger.log("TOOL", "reexecute 重放 ${target.name}(${target.callId})")
                runOneToolForAgent(target.name, target.arguments, context, settings, loadedToolNames, messages)
            }
        }
        AskUserContract.TOOL_NAME -> {
            val parsed = AskUserContract.parse(args)
            val req = parsed.request
            if (req == null) {
                ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${parsed.error}")
            } else {
                // 子代理在后台跑，没有人工确认入口：ask_user 不弹给用户、不占 300s。
                // 决策问题升级给主代理，随子会话完成事件回灌；子代理继续其他工作。
                val fromSub = currentCoroutineContext()[
                    kotlinx.coroutines.CoroutineName
                ]?.name == ConfirmationBroker.SUBSESSION_COROUTINE_NAME
                if (fromSub) {
                    val subId = ToolRegistry.currentSessionId()
                    ToolRegistry.SubSessionProgress.addDecisionRequest(
                        subId, AskUserContract.escalationText(req)
                    )
                    ToolResult.ok(AskUserContract.escalationAck(req))
                } else {
                    val choice = AskUserBroker.ask(req)
                    ToolResult.ok(AskUserContract.answerText(req.question, choice))
                }
            }
        }
        else -> {
            val expansion = ContentHandleStore.expandArgs(name, args)
            if (!expansion.ok) {
                ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${expansion.error}")
            } else {
                ToolRegistry.executeTyped(name, expansion.args, context, settings)
            }
        }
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
    /* 会话级采样覆盖：由 runAgentTurn 透传，优先于模型档位默认值。 */
    sampling: SessionSampling? = null,
    /* 中断续写前缀：由 runAgentTurn 透传，作为 assistant prefill 注入请求。 */
    continuationPrefix: String = "",
    /* 执行路径采集器：由 runAgentTurn 传入，结束时统一落盘。 */
    recorder: PathRecorder? = null,
    /* 压缩成功后回传重写后的短历史，由 runAgentTurn 更新可变历史并持久化。 */
    onHistoryRewritten: (List<ChatMessage>) -> Unit = {},
    /* 运行中排队消息：见 runAgentTurn 同名参数。 */
    takeQueuedUserMessage: (suspend () -> Pair<String, List<String>>?)? = null
): String {
    // 工具执行前调用。代际不一致 = 用户已点停止。
    fun cancelled(): Boolean = cancelGen != 0L && AgentSession.isCancelled(cancelGen)

    // P2 #3：本轮开始时锁定会话 id。中途切会话后，旧会话的迟到上报会被
    // ContextUsageStore 按 id 拒绝，不会覆盖新会话的百分比。
    // 部分入口只改了 currentSessionId 没同步用量 store，重启后 store 也可能还是空 id。
    // 空 id 会让所有会话共用同一个压缩缓存键，必须回退到历史首条消息 id。
    val usageSessionId = ContextUsageStore.current().sessionId.ifBlank {
        history.firstOrNull()?.id ?: "session"
    }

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
    // 本轮场景判定：纯寒暄/确认轮跳过一切背景资料的生成与注入（不是压短，是根本不带）。
    // 背景资料本轮一律注入，由检索按 query 精准返回；
    // 不再用寒暄词表预判（会误伤"你好 帮我xxx"这类句子）。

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

    // 用户画像：把长期记忆与导入资料蒸馏成常驻「关于你」。
    // 素材无变化时沿用旧画像；素材变化后立即重算（UserProfile 内部判断），这里只负责触发。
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
    // 依赖本轮 query 的检索型内容不写进 system（每轮变化会破坏 KV 缓存前缀），
    // 收集到 dynamicParts，构建完 history 后再注入到末尾。
    val dynamicParts = mutableListOf<String>()
    var systemPrompt = pv.render(Prompts.DEFAULT_SYSTEM) {
        time(now)
        os("Android")
        paths("设备上的文件")
        appName("FurAgent")
        language()
    }
    // 回答语言指令：按系统语言输出中文/英文，未匹配回退中文（与 i18n 同一套判定）。
    // 放在末尾确保生效；若用户模板已经写过 {LANGUAGE_INSTRUCTION}，就不重复追加同一句。
    val langInstruction = pv.languageInstruction()
    if (langInstruction !in systemPrompt) systemPrompt += "\n\n" + langInstruction

    if (settings.customSystemPrompt.isNotBlank()) {
        systemPrompt += "\n\n${net.xinkong.furagent.shared.prompt.AgentPrompts.USER_ADDON_HEADER}\n" + settings.customSystemPrompt
    }

    // 会话专用提示词：与桌面端 DesktopAgent.runTurn 的 sessionPrompt 参数对齐
    if (sessionPrompt.isNotBlank()) {
        systemPrompt += "\n\n${net.xinkong.furagent.shared.prompt.AgentPrompts.SESSION_PROMPT_HEADER}\n" + sessionPrompt
    }

    if (settings.enableMemory) {
        // 场景过滤：纯寒暄/确认轮整块跳过记忆/知识库/画像/地图/项目/路径，
        // 不是把它们压短，而是根本不带——"嘿嘿我验一下"不该背着整套工作记忆。
        // 按本轮用户问题检索记忆 + 知识库资料，而不是固定注入最近 20 条。
        val memQuery = history.lastOrNull { it.role == "user" }?.content.orEmpty()
        val activeGroupId = net.xinkong.furagent.tools.ToolRegistry.currentGroupId()
        val mem = MemoryStore.toPromptString(context, query = memQuery, groupId = activeGroupId)
        if (mem.isNotBlank()) dynamicParts.add(mem)
        val kbPrompt = try {
            net.xinkong.furagent.shared.knowledge.KnowledgeTools.renderForPrompt(
                context.filesDir, memQuery, groupId = activeGroupId
            )
        } catch (_: Exception) {
            ""
        }
        if (kbPrompt.isNotBlank()) dynamicParts.add(kbPrompt)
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
            net.xinkong.furagent.shared.memory.MemoryDigest.renderForPrompt(context.filesDir, activeGroupId)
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
        if (projectPrompt.isNotBlank()) dynamicParts.add(projectPrompt)
        // 程序性记忆：找一条最接近的已知执行路径，作为「参考」而不是「指令」。
        // 匹配不到或相似度不够时返回空串，不占上下文。
        val pathPrompt = try {
            net.xinkong.furagent.shared.playbook.Playbook
                .renderForPrompt(context.filesDir, memQuery)
        } catch (_: Exception) {
            ""
        }
        if (pathPrompt.isNotBlank()) dynamicParts.add(pathPrompt)
    }

    if (settings.disabledTools.isNotEmpty()) {
        systemPrompt += net.xinkong.furagent.shared.prompt.AgentPrompts.disabledTools(settings.disabledTools.joinToString(", "))
    }

    val expert = ExpertPreset.fromId(settings.expertPreset).instruction
    if (expert.isNotBlank()) systemPrompt += "\n\n" + expert

    // 任务规划交给 AI 自己判断：注入执行规范 + 回注上一轮未完成的清单进度。
    systemPrompt += "\n\n" + PlanTasks.PROTOCOL
    // 统一绘图协议：AI 用 ```diagram 描述图，系统自动排版成方框连线图。
    systemPrompt += "\n\n" + AgentPrompts.DIAGRAM
    systemPrompt += "\n\n" + AgentPrompts.mcpManagement(McpManageContract.OPS_TEXT, android = true)
    // 双端配置同步：走已有文件通道搬运配置包，不做实时云同步。
    if ("config_sync" !in settings.disabledTools) {
        systemPrompt += "\n\n" + AgentPrompts.CONFIG_SYNC
    }
    // 用户明确要求或涉及历史事实时，先检索知识库再回答，不要凭印象猜。
    if ("kb_search" !in settings.disabledTools) {
        systemPrompt += "\n\n" + AgentPrompts.KB_SEARCH
    }
    // 用户画像：system 里可能有一段「关于用户」，用它调整称呼与沟通方式。
    if (settings.enableMemory) {
        systemPrompt += "\n\n" + AgentPrompts.USER_PROFILE
    }
    // 手机操作：教 AI 用「低轮次」的 op，避免 dump → 想 → action 的来回。
    // 用户的原话是「AI 工作看起来像残疾人，希望更流畅、更少轮次」。
    if ("ui" !in settings.disabledTools) {
        systemPrompt += "\n" + AgentPrompts.PHONE_UI
    }
    // Termux：与 execute_shell 是两条通道，AI 容易选错，这里写清分工。
    if ("termux" !in settings.disabledTools) {
        systemPrompt += "\n" + AgentPrompts.PHONE_TERMUX
    }
    // 用户本轮有新输入时，系统先判定旧清单是不是上轮遗留；
    // 是则注入「终止旧清单 + 重新规划」，而不是无条件续跑。
    val resume = PlanTasks.resumePrompt(history.map { it.role to it.content })
    if (resume.isNotBlank()) dynamicParts.add(resume)

    // 工作日记：只注入写入规范；日记正文按需通过 kb_search/diary 工具检索，不占每轮 token。
    // 用户在设置里禁用 diary 工具后不再注入，避免要求 AI 调用不存在的工具。
    if ("diary" !in settings.disabledTools) {
        systemPrompt += "\n\n" + DiaryProtocol.RULES
    }

    // 压缩摘要跨轮持久生效：请求视图 = 摘要 + 边界之后的所有消息，
    // 不再出现「压缩那轮 6k、不压缩那轮退回完整历史 725k」的横跳。
    val cleanHistory = history.filterNot { it.type == ConversationCompactor.SUMMARY_TYPE }
    val active = ConversationCompactor.activeView(usageSessionId, cleanHistory)
    val baseView = active?.let { listOf(ConversationCompactor.summaryMessage(it.digest)) + it.tail }
        ?: cleanHistory

    val lastRatio = ContextUsageStore.current().ratio
    val compactRatio = CompactionPolicy.normalize(settings.compactRatioPercent)

    // 压缩输入 = 上轮摘要（若有）+ 边界后的消息；用量到阈值且有旧内容可压时才重压。
    // 摘要一旦生成即落盘，后续每轮由 activeView 持续复用。
    val compactInput = ConversationCompactor.compactionInput(active, cleanHistory)
    val split = ConversationCompactor.splitForCompaction(compactInput, keep = AgentConstants.RECENT_KEEP_MESSAGES)
    // 单次判定同时驱动日志与执行，避免无旧内容可压时日志空报「触发压缩」。
    val shouldCompact = CompactionPolicy.shouldCompact(compactRatio, lastRatio) && split.shouldCompact
    if (shouldCompact) {
        AgentLogger.log("SYS", "[压缩] ${CompactionPolicy.decide(compactRatio, lastRatio, false).reason}")
    }

    val compactForThisTurn = compactProfileFor(settings, profile)
    val conversationDigest = if (shouldCompact && compactForThisTurn != null) {
        val compactKey = compactForThisTurn.apiKey.ifBlank { profile.apiKey }
        ContextUsageStore.withCompacting {
            compactConversation(
                compactForThisTurn.copy(apiKey = compactKey), split.toSummarize,
                usageSessionId,
                boundaryId = ConversationCompactor.boundaryOf(usageSessionId, split)
            )
        }
    } else ""

    // 压缩只重写「发给模型的请求视图」，绝不删 UI 聊天记录。
    var historyForRequest = baseView
    if (conversationDigest.isNotBlank()) {
        historyForRequest = listOf(ConversationCompactor.summaryMessage(conversationDigest)) + split.kept
        val raw = split.toSummarize.sumOf { it.content.length }
        ContextTraceStore.noteCompaction(
            CompactionRecord(
                summary = conversationDigest,
                savedChars = (raw - conversationDigest.length).coerceAtLeast(0),
                source = "conversation",
                trigger = "budget",
                atMillis = System.currentTimeMillis()
            )
        )
        AgentLogger.log("SYS", "[压缩] ${split.toSummarize.size} 条旧消息 → 1 条摘要 + 最近 ${split.kept.size} 条原消息（仅请求视图，UI 历史不动）")
    }

    val messages = JSONArray()
    messages.put(JSONObject().apply {
        put("role", "system")
        put("content", systemPrompt)
    })
    // 本轮注入用重写后的短历史（1 条摘要 + 最近 10 条）；无压缩时用原 history。
    buildHistoryMessages(historyForRequest, Int.MAX_VALUE / 4, messages, supportsVision)

    // 动态上下文放到 history 之后：system + history 是不变前缀，只有这里每轮变，
    // KV 缓存能命中前面整段，wake 每轮换唤醒词也不再拖垮缓存。
    if (dynamicParts.isNotEmpty()) {
        val ctxBlock = "【本轮上下文】\n" + dynamicParts.joinToString("\n\n")
        val last = if (messages.length() > 0) messages.optJSONObject(messages.length() - 1) else null
        if (last != null && last.optString("role") == "user") {
            when (val prev = last.opt("content")) {
                is String -> last.put("content", prev + "\n\n" + ctxBlock)
                is JSONArray -> prev.put(JSONObject().apply { put("type", "text"); put("text", "\n\n" + ctxBlock) })
                else -> messages.put(JSONObject().apply { put("role", "user"); put("content", ctxBlock) })
            }
        } else {
            messages.put(JSONObject().apply { put("role", "user"); put("content", ctxBlock) })
        }
    }

    // 中断续写：把半句话作为 assistant prefill 放最后一条。
    // 模型看到的是「自己刚说到这里」，于是原样接着写，不会重新起头。
    if (continuationPrefix.isNotBlank()) {
        messages.put(JSONObject().apply {
            put("role", "assistant")
            put("content", net.xinkong.furagent.shared.data.MessageContinuation.prefill(continuationPrefix))
        })
        AgentLogger.log("SYS", "[续写] 已注入 assistant prefill ${continuationPrefix.length} 字")
    }

    // 与桌面端一致：thinkingLevel 优先，否则只要模型支持就主动关闭。
    // 不再依赖 settings.disableThinking（默认 false 会导致什么都不发，
    // 而 DeepSeek 官方 API 默认开思考，返回 reasoning_content 触发 null 坑）。
    if (settings.thinkingLevel == ThinkingLevel.OFF && !profile.supportsDisableThinking) {
        AgentLogger.log("SYS", "当前模型 [${profile.name}] 不支持关闭深度思考，将使用服务端默认行为")
    }
    val toolFailureStreak = mutableMapOf<String, Int>()
    // 同签名重复拦截（与桌面端口径一致，共用 shared 实现）。
    // Tracker 内部加锁：并行工具分支同时进入时读-改-写仍然原子。
    val repeatGuard = ToolRepeatGuard.Tracker()
    val maxLoops = settings.maxToolCallLoops.coerceAtLeast(1)
    // 跨轮次累积"已通过 tool_search / tool_load 加载过"的工具名。
    // 每次 API 请求的 tools 数组 = 核心工具 + 已加载工具 + 元工具。
    val loadedToolNames = mutableSetOf<String>()

    // 真实 token 用量：OpenAI 兼容流式默认不返回 usage，需要显式请求。
    // 部分中转/本地模型不认 stream_options 会 400，命中后本会话自动降级不再发送。
    var requestStreamUsage = true

    // 工作日记：本轮是否已写、是否已提醒、执行了多少个「真干活」的工具。
    // 用户要求「每完成一个任务写一次日记」，这条靠系统兜底而不是靠模型自觉。
    // 日记是豁免的过程记录、写在最后：正文正常落地不暂存，避免闪烁；写完即止。
    var diaryWritten = false
    var diaryNudged = false
    var workToolCalls = 0

    repeat(maxLoops) { loopIndex ->
        currentCoroutineContext().ensureActive()
        recorder?.beginTurn()

        // 排队的用户补充消息：在上一轮回答完成后立即注入，让 AI 在本轮就能看到。
        // 关键：队列消息等的是「这一轮回答」，不是整个 runTurn（几十轮工具循环）。
        // 第一轮不注入——用户本轮消息已在 history 里，无需重复。
        if (loopIndex > 0 && takeQueuedUserMessage != null) {
            val q = takeQueuedUserMessage.invoke()
            if (q != null) {
                val userMsg = ChatMessage(
                    role = "user", content = q.first, imagePaths = q.second,
                    timestamp = System.currentTimeMillis()
                )
                if (q.second.isNotEmpty() && supportsVision) {
                    messages.put(VisionHelper.buildMultiModalUserMessage(q.first, q.second))
                } else {
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put("content", q.first)
                    })
                }
                // 走 onEvent 让 runAgentTurn 更新 currentHistory + 落盘，
                // 用户从历史会话打开时也能看到这条中途补发的消息。
                onEvent(AgentEvent("queued_user", q.first, "", "", imagePaths = q.second))
                AgentLogger.log("SYS", "[队列] 注入排队的用户消息：${q.first.take(40)}")
            }
        }

        onEvent(AgentEvent(
            "thinking",
            net.xinkong.furagent.shared.i18n.Localization.t(
                if (loopIndex == 0) "ui.thinking" else "ui.continue_thinking"
            )
        ))
        AgentLogger.log("REQUEST", "第 ${loopIndex + 1} 轮（已加载额外工具 ${loadedToolNames.size} 个）")

        val promptTokens = estimateMessagesTokens(messages)

        // 每轮重新构建 tools（loadedToolNames 会变化）
        // 分散注意力：发给模型的 tools 只保留名字/参数名/type/enum/required，
        // 冗长描述去掉，AI 需要细节时自己 tool_load。ToolRegistry 数据源不变。
        val availableTools = ToolSchemaCompact.compactAll(
            ToolRegistry.getToolsWithLoaded(settings, loadedToolNames)
        )

        // 上报本轮上下文用量（输入区右下角面板订阅这个值）。
        val measured = ContextUsageMeter.measure(
            messages = messages,
            tools = availableTools,
            budgetK = settings.contextTokenBudgetK,
            sessionId = usageSessionId
        )
        ContextUsageStore.report(measured)

        // 上下文回溯埋点：本轮到底注入了哪些段、加载了哪些工具、丢了什么。
        // 之前只有五段估算数字，用户看到「已用 60%」却无从查起。
        ContextTraceStore.report(
            ContextTrace(
                sessionId = usageSessionId,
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
                },
                estimated = ApiTokenUsage(promptTokens, 0, promptTokens, source = "estimate")
            )
        )

        // 会话覆盖优先于模型档位：同一档位在不同会话里可以有不同手感。
        val temperature = sampling?.temperature ?: profile.temperature
        val presencePenalty = sampling?.presencePenalty ?: profile.presencePenalty
        val frequencyPenalty = sampling?.frequencyPenalty ?: profile.frequencyPenalty

        val isAnthropic = ApiProtocol.normalize(profile.protocol) == ApiProtocol.ANTHROPIC

        val body = if (isAnthropic) {
            // Anthropic Messages 协议：消息结构、工具定义、system 位置都不同，
            // 由 AnthropicCompat 统一转换。思考强度/惩罚参数 Anthropic 不支持，忽略。
            AnthropicCompat.buildRequestBody(
                model = profile.model,
                openAiMessages = messages,
                openAiTools = availableTools,
                temperature = temperature,
                stream = true
            )
        } else {
            JSONObject().apply {
                put("model", profile.model)
                put("messages", messages)
                put("tools", availableTools)
                // 会话覆盖优先；默认回落到模型档位（Agent 场景要稳定调工具）
                put("temperature", temperature)
                // 惩罚参数：只在非默认值时发送。
                // 很多中转站/本地模型不认这两个字段，无脑发送可能直接 400。
                if (presencePenalty != 0.0) put("presence_penalty", presencePenalty)
                if (frequencyPenalty != 0.0) put("frequency_penalty", frequencyPenalty)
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
                usageSessionId,
                real.promptTokens, real.completionTokens, real.protocol, real.cachedTokens
            )
            val hit = if (real.promptTokens > 0) real.cachedTokens * 100 / real.promptTokens else 0
            AgentLogger.log("TOKEN", "prompt=${real.promptTokens} cached=${real.cachedTokens} ($hit%) completion=${real.completionTokens}")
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

            // 硬约束：本轮真干了活却没写日记，系统拦一次让模型补上。
            // 正文先正常落地（它已经是给用户的答复），不再暂存——暂存会让消息忽隐忽现。
            if (!diaryWritten && !diaryNudged && workToolCalls >= 1) {
                diaryNudged = true
                onEvent(AgentEvent("assistant_text", finalText, reasoning = reasoningBuilder.toString()))
                messages.put(JSONObject().apply {
                    put("role", "assistant")
                    put("content", finalText)
                })
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", DiaryProtocol.NUDGE)
                })
                AgentLogger.log("SYS", "[日记] 本轮未写工作日记，正文已落地，补写日记后即结束")
                return@repeat
            }

            // 正文只落地一次，不再用暂存值覆盖（覆盖会让先显示的消息闪回/消失）。
            onEvent(AgentEvent("assistant_text", finalText, reasoning = reasoningBuilder.toString()))
            onEvent(AgentEvent("final", finalText))
            // 一轮正常结束后刷新余额：只认接口地址，留空什么都不做。失败不影响本轮回答。
            runCatching {
                net.xinkong.furagent.shared.balance.BalanceMonitor.refreshAfterTurn(
                    profileId = profile.id,
                    apiKey = profile.apiKey,
                    url = profile.balanceUrl
                )
            }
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
            val reasonText = when (finishReason) {
                "length", "max_tokens" -> "模型单次输出达到上限，参数是半截的（finish_reason=$finishReason）"
                "tool_calls", "stop" -> "模型声明正常结束，但参数 JSON 结构损坏——已尝试修复非法转义仍无法解析"
                else -> "流异常结束（finish_reason=${finishReason.ifBlank { "空" }}）"
            }
            val msg = "工具参数无法解析，已阻止执行（没有执行任何一半的操作）。\n\n" +
                    "原因：$reasonText。\n" +
                    "受影响：\n$detail\n\n" +
                    "处理建议：\n" +
                    "1. 若上面提示 length：把大内容分批写——文件先写骨架再 append 追加；知识库分多条 kb op=add；长文本先写到文件再把路径交给工具。\n" +
                    "2. 若提示结构损坏：把工具调用重发一次即可；这是模型偶发的 JSON 转义问题，与内容大小无关。"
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
                it.second.name == AskUserContract.TOOL_NAME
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
        val results = LinkedHashMap<Int, ToolResult>()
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
                    AgentLogger.log("ERR", "工具 ${acc.name} 参数解析失败：${e.describe}")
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
                            return@async idx to ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}用户已停止")
                        }
                        val args = try {
                            JSONObject(sanitizeJsonControlChars(acc.arguments.toString()))
                        } catch (e: Exception) {
                            AgentLogger.log("ERR", "工具 ${acc.name} 参数解析失败：${e.describe}")
                            JSONObject()
                        }
                        val r = try {
                            runOneToolForAgent(acc.name, args, context, settings, loadedToolNames, messages)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            AgentLogger.log(
                                "ERR",
                                "并行工具 ${acc.name} 抛出异常：${t.describe}"
                            )
                            ToolResult.fail("执行异常：${t.describe}")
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
            val toolResult = results[idx]
                ?: ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}工具未执行")
            val rawResult = toolResult.output
            // 权威判定：success 来自工具自身，文本启发式只作为 String-only 工具的兜底。
            // 桌面端早已按 ToolResult.success 计数，手机端过去传 null 走文本猜，
            // ToolResult.fail("未提供 path") 这类没失败关键词的会被当成成功。
            val failed = isToolCallFailure(rawResult, toolResult.success)

            onEvent(AgentEvent("tool_result", rawResult, acc.name, stableId, parallelGroup = parallelTag))
            // 执行路径采集：成功与失败都记，失败点就是「弯路」。
            recorder?.step(acc.name, args.toString(), rawResult)

            // 日记状态跟踪：写成功才算写过；元工具/查询类不算「干活」。
            if (acc.name == "diary") {
                if (args.optString("op").lowercase() == "write" && !failed) {
                    diaryWritten = true
                }
            } else if (acc.name !in AgentConstants.NON_WORK_TOOLS) {
                workToolCalls++
            }

            if (acc.name !in setOf("tool_search", "tool_load")) {
                val sig = toolSignature(acc.name, args)

                // 同签名重复拦截：桌面端有、手机端过去没有。不看成败，只管连续同参数。
                // 注意并行分支可能同时进入，Tracker 内部用锁保证读-改-写原子。
                val repeatStreak = repeatGuard.record(sig)
                if (repeatStreak > ToolRepeatGuard.DEFAULT_LIMIT) {
                    AgentLogger.log("ERR", "工具 ${acc.name} 同参数已调用 $repeatStreak 次，已拦截")
                    onEvent(AgentEvent("thinking", ""))
                    val msg = ToolRepeatGuard.correctionMessage(acc.name, repeatStreak - 1)
                    onEvent(AgentEvent("assistant_text", msg))
                    return msg
                }

                // 失败重试计数（权威 success 优先）。
                if (failed) {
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
                put("content", ContentHandleStore.annotateIfLarge(rawResult, acc.name, acc.arguments.toString()))
            })
        }

        // 写完 diary 即本轮最后一步，系统直接结束，不再让模型输出收尾语。
        // 否则模型会在下一轮吐「已记录工作日记。」这类正文：它落地成最后一条 text，
        // 被 buildChatItems 当成结果气泡，而真正的结论被当成中间回复吞进工作过程。
        if (diaryWritten) return contentStr.ifBlank { "（AI 无回复）" } // diary 写完即止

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