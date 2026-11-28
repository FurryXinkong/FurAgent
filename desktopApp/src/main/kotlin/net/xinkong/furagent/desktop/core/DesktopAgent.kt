package net.xinkong.furagent.desktop.core

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.data.SessionSampling

import kotlinx.coroutines.*
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.EnvDetector
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.desktop.tools.EditSessionTracker
import net.xinkong.furagent.desktop.tools.PhoneTools
import net.xinkong.furagent.shared.*
import net.xinkong.furagent.shared.prompt.AgentPrompts
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.tools.ToolSchemaCompact
import net.xinkong.furagent.shared.util.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds

object DesktopAgent {

    // 不是 const：末尾要插入 shared 的 AgentPrompts 常量，避免两端手抄分叉。
    private val SYSTEM_PROMPT = """
You are FurAgent, running on the user's computer. Current time {TIME}. Local tools (files/commands/system/screen) and phone-bridge tools are available; usage is described in each tool's `description`.

${net.xinkong.furagent.shared.prompt.AgentPrompts.TOOL_DISCOVERY}

${net.xinkong.furagent.shared.prompt.AgentPrompts.REEXECUTE}

${net.xinkong.furagent.shared.prompt.AgentPrompts.CONTENT_HANDLES}

[Rules]
1 Executing an operation requires calling a tool — never merely claim in text that it is done.
2 The rules for tool success/failure, user rejection, and dangerous-operation confirmation are in [Tool Result Interpretation] and [Dangerous Operations & Confirmation] at the end — follow them strictly.
3 For multi-step tasks follow the system-provided task-list protocol: emit a ```tasks code block at the end of your reply; do not substitute a "1. 2. 3." numbered list, or the system cannot parse progress.
4 When the user gives a URL and wants its content → fetch the body directly, don't rely only on search snippets.
5 To view an image use view_image; to get the time use time(op=now).

[Batching] Follow [Parallel Tool Calls] in the behavior guidance for the full rules. On desktop: batch independent read_file / execute_command / list_files together; submit all code edits in one code_edit call instead of probing serially.

${net.xinkong.furagent.shared.prompt.AgentPrompts.SUB_AGENTS}

[Paths] ~ home; Desktop ~/Desktop; Downloads ~/Downloads; Documents ~/Documents; Pictures ~/Pictures.
Output directories (under ~/.furagent/, organized by domain): temp/screenshots / temp/downloads / assets/generated (images) / exports / data (memory & sessions) / state / logs / scripts.
File operations default to the home directory; whether system directories are writable depends on OS permissions.

[Working Directory] execute_command default cwd is the app launch directory (repo root in dev, exe directory when packaged), not home and not the project directory. For relative paths, cd first or use absolute paths.

${net.xinkong.furagent.shared.prompt.AgentPrompts.NEEDS_USER_DECISION}

${net.xinkong.furagent.shared.prompt.AgentPrompts.failureHandling(TOOL_FAILURE_STREAK_LIMIT, "ask the user to decide")}

${net.xinkong.furagent.shared.prompt.AgentPrompts.CONTEXT_COMPACTION}

${net.xinkong.furagent.shared.prompt.AgentPrompts.MEMORY}

${net.xinkong.furagent.shared.prompt.AgentPrompts.DIAGRAM}

${net.xinkong.furagent.shared.prompt.AgentPrompts.BEHAVIOR}

${net.xinkong.furagent.shared.prompt.AgentPrompts.BEHAVIOR_DESKTOP}

[Reply] Be concise and direct, use no emoji, and wrap code blocks with ```language. The response language is determined by the system-level language instruction appended at the end of this prompt.
"""

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val VISION_TOOLS = setOf("screenshot", "view_image")

    /** 图片编码前的字节上限。与 DesktopTools.viewImage 的 5MB 对齐。 */
    private const val MAX_IMAGE_BYTES = 5L * 1024 * 1024



    /* 用量监控 单轮 prompt token 超过该值就打 warn 日志（不改变行为）。 */
    private const val PROMPT_TOKEN_WARN_THRESHOLD = 60_000

    /* 失败计数 同一工具同一参数连续失败达到此值则中断循环。 */
    private const val TOOL_FAILURE_STREAK_LIMIT = 3

    /**
     * 重复调用拦截阈值。
     *
     * 与 TOOL_FAILURE_STREAK_LIMIT 的区别：
     *   - 失败计数只看「失败」的结果，成功但无进展的重复拦不住；
     *   - 重复计数不看成败，同签名连续 N 次就拦。
     *
     * 真实案例：模型把 code_edit 的 files 参数写成顶层 path，
     * 每次都被 schema 拒（返回「未提供 files」），但模型不换方式，
     * 机械重试十几次，每次都要重发完整上下文。
     */
    private const val TOOL_REPEAT_LIMIT = 3

    // NON_WORK_TOOLS 已统一到 AgentConstants（双端口径一致）。

    /**
     * API 请求最大重试次数（429 / 5xx / 网络异常）。
     * 提到类级别是因为错误展示处也要用到（告诉用户“已重试 N 次”）。
     */
    private const val API_MAX_RETRIES = 3

    suspend fun runTurn(
        settings: DesktopSettings,
        history: List<ChatMessage>,
        onUpdate: (List<ChatMessage>) -> Unit,
        onThinking: (String) -> Unit,
        /**
         * 错误回调 API 错误（HTTP 错误码 / 网络异常）。
         *
         * 与 onThinking 分开：错误要渲染成状态小气泡并保留到下次发消息，
         * 而 thinking 在任务结束时会被清空。也不走 onUpdate（不进 AI 聊天气泡）。
         */
        onError: (String) -> Unit = {},
        onReasoning: (String) -> Unit,
        onStream: (String) -> Unit,
        onStreamCommit: () -> Unit,
        /** 会话专用提示词：非空时追加到系统提示词末尾（每轮实时读取） */
        sessionPrompt: String = "",
        /** 会话级采样覆盖；null 字段继承模型档位默认值。 */
        sampling: SessionSampling? = null,
        /**
         * 子会话限轮 传非空时覆盖 settings.maxToolCallLoops。
         *
         * 为什么需要：子代理是被派出去干活的，它跑 100 轮也不会自己停下来，
         * 主会话设多少轮它就跑多少轮，然后全部烧掉。子会话必须有独立的硬上限。
         */
        maxLoopsOverride: Int? = null,
        /**
         * 会话 id：通过协程上下文（SessionIdElement）传给内部所有工具调用。
         * 多会话并发时，不同 runTurn 各自的 sessionId 互不干扰，工具归属正确，
         * 停止时按会话精确取消。
         * 空串表示「不归属任何会话」（如子会话收尾总结）。
         */
        sessionId: String = "",
        /**
         * 覆盖本轮使用的模型。传 null 用 settings.currentProfile()。
         *
         * 子代理用它切到「子代理模型」，避免跟主对话抢同一个贵模型。
         */
        profileOverride: DesktopModelProfile? = null,
        /**
         * 取一条排队的用户补充消息并注入到工具循环之间（仅主会话传，子代理留空）。
         *
         * 用户在 AI 回答期间发送的消息会排队。它必须在“当前这一轮回答完成后”
         * 立即让 AI 看到，而不是等整个 runTurn（可能几十轮工具循环 + 自动续跑）结束。
         * 用 suspend 回调，以便切回主线程安全读写 Compose 状态；返回 null 表示无排队消息。
         */
        takeQueuedUserMessage: (suspend () -> Pair<String, List<String>>?)? = null,
        /** 中断续写前缀：非空时作为 assistant prefill 注入，模型接半句话继续写。 */
        continuationPrefix: String = "",
        /**
         * 执行路径采集器：记录本轮成功/失败的工具序列，稳定后固化为 Playbook 经验。
         * 与移动端 runTurn 的 recorder 参数对齐；主动唤醒/事件工作台也传它，
         * 这样「agent 自己干的活」同样能沉淀成可复用经验。
         */
        recorder: net.xinkong.furagent.shared.playbook.PathRecorder? = null,
        /**
         * 是否允许本轮调用工具。false 时 tools 数组为空，模型没有任何工具可用，
         * 只能纯文字回答。
         *
         * 为什么需要：外部通道（QQ 群聊等）不可信对象发来的请求不能碰本机能力
         * （读文件 / 跑命令 / 控制屏幕）。在桥接层做前置拒绝只能防住守规矩的客户端，
         * 真正可靠的是在服务端把工具从请求里抽走——模型看不到就不会调。
         */
        allowTools: Boolean = true,
        /**
         * 是否允许本轮读取用户的记忆类资料（长期记忆 / 用户画像 / 记忆地图 /
         * 项目画像 / 知识库检索 / 执行路径 Playbook）。
         *
         * 为什么需要：QQ 群聊这类「多个陌生人共用一条通道」的场景，用户明确要求
         * 「群聊不提供任何记忆，只给当前会话内容」。记忆里全是他的身份、项目、
         * 家庭与工作细节，一旦注入群聊上下文，模型就可能在不该提的场合说出来。
         * 与 allowTools 一样，这必须在服务端抽掉——桥接层挑着传参数不可靠。
         *
         * 与群组隔离(groupId)的区别：groupId 只把记忆按群分区，仍然读得到该群的记忆；
         * allowMemory=false 是彻底不读任何记忆文件，连全局/画像都不读。
         */
        allowMemory: Boolean = true
    ): List<ChatMessage> = withContext(Dispatchers.IO + SessionIdElement(sessionId)) {
        var current = history

        // 用户发消息 → 作息引擎被叫醒（模式 A 的唯一入口）。
        // 定时任务和作息自身发起的轮次不算用户活动，否则它会自己把自己叫醒。
        if (!sessionId.startsWith("schedule_") &&
            !net.xinkong.furagent.desktop.wake.WakeEngine.inWakePass
        ) {
            runCatching { net.xinkong.furagent.desktop.wake.WakeEngine.onUserMessage() }
        }

        val profile = profileOverride ?: settings.currentProfile()
        if (profile == null) {
            val err = ChatMessage(role = "assistant", content = "请先在设置里配置模型")
            val newList = current + err
            onUpdate(newList)
            return@withContext newList
        }

        val apiKeyResult = ApiKeyResolver.resolve(settings, profile)
        if (apiKeyResult !is ApiKeyResolver.Result.Found) {
            val reason = (apiKeyResult as ApiKeyResolver.Result.NotFound).message
            val err = ChatMessage(
                role = "assistant",
                content = "无法获取 API Key：$reason\n\n${ApiKeyResolver.guideText()}"
            )
            val newList = current + err
            onUpdate(newList)
            return@withContext newList
        }
        val effectiveApiKey = apiKeyResult.key

        DesktopLogger.info("Agent", "开始对话 model=${profile.name} / ${profile.model} (key来源：${apiKeyResult.source})")

        PendingImages.clear()
        // 会话开始 清空 code_edit 计数器
        EditSessionTracker.reset()

        val supportsVision = profile.supportsVision

        // 工作模式固定为执行：任务规划交给 AI 自主判断。
        val lastUserText = history.lastOrNull { it.role == "user" }?.content.orEmpty()
        DesktopLogger.info("Agent", "[模式] 本轮=执行")

        // 背景资料本轮一律注入（记忆/知识库/画像/地图/项目/路径）。
        // 原先用 InjectionPolicy 在"闲聊轮"跳过这些注入，已移除：
        // 它只能省几次本地读盘与字符串拼接（检索本身每轮都要跑），
        // 却靠寒暄词表穷举判定，真实句子面前必漏——
        // "你好 帮我解决xxx"会被误判为闲聊而丢掉全部背景，误判代价远高于收益。

        // 混合检索预热：开了向量检索时先算好「词面 + 语义」融合结果，
        // 之后同步的 MemoryStore / renderForPrompt 直接读缓存。失败安静退回 BM25。
        val rootDir = DesktopPaths.dataDir()
        val embCfg = net.xinkong.furagent.shared.knowledge.EmbeddingConfigStore.load(rootDir)
        if (embCfg.usable && lastUserText.isNotBlank()) {
            val ok = try {
                net.xinkong.furagent.shared.knowledge.KnowledgeIndex
                    .warmup(rootDir, lastUserText, embCfg)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            DesktopLogger.info(
                "Agent",
                "[检索] 混合检索${if (ok) "已启用（向量+词面融合）" else "退回 BM25"}"
            )
        }

        // 被轮次截断丢掉的整段旧对话，用压缩模型压成事实总结，
        // 作为紧跟 system prompt 的下一条 system 消息注入（而不是直接丢掉）。
        val compactProfile = compactProfileFor(settings, profile)

        // 用户画像：把长期记忆与导入资料蒸馏成常驻「关于你」，每轮注入 system prompt。
        // 素材无变化时沿用旧画像；素材变化后立即重算（UserProfile 内部判断）。
        // 闲聊轮跳过：这一步会调用压缩模型，纯寒暄不该付这笔钱。
        try {
            val profileCfg = compactProfile.let {
                OneShotConfig(
                    baseUrl = it.baseUrl,
                    apiKey = it.apiKey.ifBlank { effectiveApiKey },
                    model = it.model,
                    protocol = it.protocol,
                    maxTokens = 1600,
                    temperature = 0.2,
                    timeoutSeconds = 60
                )
            }
            val r = net.xinkong.furagent.shared.profile.UserProfile
                .maybeRefresh(rootDir, profileCfg)
            if (r.refreshed) DesktopLogger.info("Agent", "[画像] ${r.reason}（${r.chars} 字）")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 画像归纳失败不影响本轮对话，旧画像继续用
        }
        // 压缩决策先算：上下文宽裕（用量 < 60%）时关闭轮次截断与会话摘要，
        // history 完整保留 —— 12k/100k 这种用量根本不需要压缩，
        // 摘要反而每轮变化、破坏 KV 缓存前缀，还白调一次压缩模型。
        // 压缩摘要跨轮持久生效：请求视图 = 摘要 + 边界之后的所有消息，
        // 不再出现「压缩那轮 6k、不压缩那轮退回完整历史 725k」的横跳。
        val cleanHistory = current.filterNot { it.type == ConversationCompactor.SUMMARY_TYPE }
        val active = ConversationCompactor.activeView(sessionId, cleanHistory)
        val baseView = active?.let { listOf(ConversationCompactor.summaryMessage(it.digest)) + it.tail }
            ?: cleanHistory

        val lastRatio = ContextUsageStore.current().ratio
        val compactRatio = CompactionPolicy.normalize(settings.compactRatioPercent)

        // 压缩输入 = 上轮摘要（若有）+ 边界后的消息；用量到阈值且有旧内容可压时才重压。
        // 摘要一旦生成即落盘，后续每轮由 activeView 持续复用。
        val compactInput = ConversationCompactor.compactionInput(active, cleanHistory)
        val split = ConversationCompactor.splitForCompaction(compactInput, keep = AgentConstants.RECENT_KEEP_MESSAGES)
        // 单次判定同时驱动日志与执行：旧实现先 decide() 打印「达到阈值触发压缩」，
        // 再用 shouldCompact 判定（多一个 split 条件），无旧内容可压时日志空报。
        val shouldCompact = CompactionPolicy.shouldCompact(compactRatio, lastRatio) && split.shouldCompact
        if (shouldCompact) {
            DesktopLogger.info("Agent", "[压缩] ${CompactionPolicy.decide(compactRatio, lastRatio, false).reason}")
        }

        val conversationDigest = if (shouldCompact) {
            ContextUsageStore.withCompacting {
                compactConversation(
                    settings, compactProfile, split.toSummarize, sessionId, effectiveApiKey,
                    boundaryId = ConversationCompactor.boundaryOf(sessionId, split)
                )
            }
        } else ""

        // 压缩只重写「发给模型的请求视图」，绝不删 UI 聊天记录：人是人，看消息不花 token。
        var requestView = baseView
        if (conversationDigest.isNotBlank()) {
            requestView = listOf(ConversationCompactor.summaryMessage(conversationDigest)) + split.kept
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
            DesktopLogger.info(
                "Agent",
                "[压缩] ${split.toSummarize.size} 条旧消息 → 1 条摘要 + 最近 ${split.kept.size} 条原消息（仅请求视图，UI 历史不动）"
            )
        }

        val messages = JSONArray()
        val dynamicParts = mutableListOf<String>()
        // resumePrompt 也依赖 history，属于动态内容，走 dynamicOut。
        val resumePrompt = PlanTasks.resumePrompt(history.map { it.role to it.content })
        if (resumePrompt.isNotBlank()) dynamicParts.add(resumePrompt)
        messages.put(JSONObject().apply {
            put("role", "system")
            put(
                "content",
                buildSystemPrompt(
                    settings, sessionPrompt,
                    "", // planPrompt 走 dynamicOut
                    history.lastOrNull { it.role == "user" }?.content.orEmpty(),
                    PlanTasks.latestForUi(history.map { it.content }),
                    dynamicParts,
                    groupId = currentGroupId(),
                    allowMemory = allowMemory
                )
            )
        })

        // 用请求视图构建模型上下文：压缩后只有摘要 + 最近 N 条，旧原消息不发给模型。
        // UI 的 current 历史完整保留，二者彻底分离。
        buildHistoryMessages(requestView, messages, settings, supportsVision)

        // 动态上下文统一放在 history 之后：system + history 是不变前缀，只有这里每轮变，
        // KV 缓存能命中前面整段（30k+ tokens），不再从第 1 条就断。
        val envSection = try {
            EnvDetector.buildPromptSection()
        } catch (e: Exception) {
            DesktopLogger.warn("Agent", "环境检测注入失败：${e.message}")
            ""
        }
        if (envSection.isNotBlank()) dynamicParts.add("【环境信息】\n$envSection")
        if (dynamicParts.isNotEmpty()) {
            val ctxBlock = "【本轮上下文】\n" + dynamicParts.joinToString("\n\n")
            // 追加到当前 user 消息，避免连续两条 user（Anthropic 严格交替会 400）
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

        // 中断续写：半句话作为 assistant prefill 放最后一条，模型原样接着写。
        if (continuationPrefix.isNotBlank()) {
            messages.put(JSONObject().apply {
                put("role", "assistant")
                put("content", net.xinkong.furagent.shared.data.MessageContinuation.prefill(continuationPrefix))
            })
            DesktopLogger.info("Agent", "[续写] 已注入 assistant prefill ${continuationPrefix.length} 字")
        }

        // 跨轮次累积"已加载工具"
        // 并行工具分支里多个 async 共享这些容器；普通 LinkedHashMap/HashSet 在
        // 遍历 keys 时被另一协程 put 会抛 ConcurrentModificationException。
        val loadedToolNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        // 真实 token 用量：OpenAI 兼容流式默认不返回 usage，需要显式请求。
        // 部分中转/本地模型不认 stream_options 会 400，命中后本会话自动降级不再发送。
        var requestStreamUsage = true

        // 失败计数 同一工具同一参数连续失败 3 次则中断（与手机端 Agent.kt 一致）。
        // 签名忽略翻页/数量类参数，避免模型只改 limit/offset 就绕过计数。
        val toolFailureStreak = java.util.concurrent.ConcurrentHashMap<String, Int>()
        // 重复调用计数：同签名连续出现次数（不看成败）。
        // 与 toolFailureStreak 分开维护：失败计数在成功时清零，
        // 而重复计数只在「签名变了」时清零。
        val toolRepeatStreak = java.util.concurrent.ConcurrentHashMap<String, Int>()
        var lastToolSig: String? = null

        val maxLoops = (maxLoopsOverride ?: settings.maxToolCallLoops).coerceAtLeast(1)
        // 工作日记：本轮是否已写、是否已提醒、执行了多少个「真干活」的工具。
        // 「每完成一个任务写一次日记」靠系统兜底，不依赖模型自觉。
        var diaryWritten = false
        var diaryNudged = false
        var workToolCalls = 0
        // 日记是豁免的过程记录、写在最后：正文正常落地不暂存，避免「显示→消失→再出现」的闪烁。
        // 写完 diary 即本轮最后一步，系统直接结束，不再让模型输出收尾语。

        repeat(maxLoops) { loopIndex ->
            recorder?.beginTurn()
            // 每轮开头检查取消。用户点“停止”后 currentAgentJob.cancel()
            // 会在这里抛出 CancellationException，立即终止循环，不再继续请求/调工具。
            currentCoroutineContext().ensureActive()

            // 排队的用户补充消息：在上一轮回答完成后立即注入，让 AI 在本轮就能看到。
            // 关键：队列消息要等的是“这一轮回答”，不是整个 runTurn（几十轮工具循环）。
            // 第一轮不注入——用户本轮消息已在 history 里，无需重复。
            if (loopIndex > 0 && takeQueuedUserMessage != null) {
                val q = takeQueuedUserMessage.invoke()
                if (q != null) {
                    val userMsg = ChatMessage(
                        role = "user", content = q.first, imagePaths = q.second,
                        timestamp = System.currentTimeMillis()
                    )
                    current = current + userMsg
                    messages.put(buildMessageObject(userMsg, settings, supportsVision))
                    onUpdate(current)
                    // 立即落盘并清空流式缓冲：排队消息必须马上可见、可追溯，
                    // 否则用户从历史会话打开时看不到自己中途发的这条消息。
                    onStreamCommit()
                    DesktopLogger.info("Agent", "[队列] 注入排队的用户消息：${q.first.take(40)}")
                }
            }

            onThinking(if (loopIndex == 0) "思考中…" else "继续思考…")

            // 每轮重建 tools（loadedToolNames 会变化）。
            // allowTools=false 时直接给空数组：模型看不到任何工具，不可能发起调用。
            val tools = if (allowTools) {
                buildToolsArray(settings, supportsVision, loadedToolNames)
            } else {
                JSONArray()
            }

            // 上报本轮上下文用量（输入区右下角面板订阅这个值）。
            val measured = ContextUsageMeter.measure(
                messages = messages,
                tools = tools,
                budgetK = settings.contextTokenBudgetK,
                sessionId = sessionId
            )
            ContextUsageStore.report(measured)

            // 上下文回溯埋点：本轮到底注入了哪些段、加载了哪些工具、丢了什么。
            // 单次估算供上下文展示与用量告警共用，避免每轮三次全量扫描 messages。
            val estimatedPromptTokens = estimateMessagesTokens(messages)
            ContextTraceStore.report(
                ContextTrace(
                    sessionId = sessionId,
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
                            tools.toString().length,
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
                    estimated = ApiTokenUsage(
                        estimatedPromptTokens, 0,
                        estimatedPromptTokens, source = "estimate"
                    )
                )
            )

            // 用量监控 每轮请求前估算 prompt token，超阈值告警，便于定位烧钱点。
            val promptTokens = estimatedPromptTokens
            if (promptTokens > PROMPT_TOKEN_WARN_THRESHOLD) {
                DesktopLogger.warn(
                    "Agent",
                    "上下文偏大：约 $promptTokens tokens（${messages.length()} 条消息），" +
                            "本轮将按此计费，建议检查是否有大结果未落盘"
                )
            }

            DesktopLogger.info(
                "Agent",
                "第 ${loopIndex + 1} 轮（tools=${tools.length()}，已加载额外工具 ${loadedToolNames.size} 个，" +
                        "prompt≈$promptTokens tokens）"
            )

            // 会话覆盖优先于模型档位：同一档位在不同会话里可以有不同手感。
            val temperature = sampling?.temperature ?: profile.temperature
            val presencePenalty = sampling?.presencePenalty ?: profile.presencePenalty
            val frequencyPenalty = sampling?.frequencyPenalty ?: profile.frequencyPenalty

            val isAnthropic =
                ApiProtocol.normalize(profile.protocol) ==
                        ApiProtocol.ANTHROPIC

            val body = if (isAnthropic) {
                // Anthropic Messages 协议：消息结构、工具定义、system 位置都不同，
                // 由 AnthropicCompat 统一转换。思考强度/惩罚参数 Anthropic 不支持，忽略。
                AnthropicCompat.buildRequestBody(
                    model = profile.model,
                    openAiMessages = messages,
                    openAiTools = tools,
                    temperature = temperature,
                    stream = true
                )
            } else {
                JSONObject().apply {
                    put("model", profile.model)
                    put("messages", messages)
                    put("tools", tools)
                    // 会话覆盖优先；默认回落到模型档位（Agent 场景要稳定调工具）
                    put("temperature", temperature)
                    // 惩罚参数：只在非默认值时发送（部分中转站不认，无脑发会 400）
                    if (presencePenalty != 0.0) put("presence_penalty", presencePenalty)
                    if (frequencyPenalty != 0.0) put("frequency_penalty", frequencyPenalty)
                    put("stream", true)
                }
            }
            // 按模型能力强制关闭/开启思考（与手机端 Agent.kt 一致）
            // Anthropic 协议不支持这些字段，跳过
            if (!isAnthropic) {
                if (settings.thinkingLevel != ThinkingLevel.OFF) {
                    applyEnableThinking(body, profile, settings.thinkingLevel)
                } else {
                    applyDisableThinking(body, profile)
                }
                // 让服务端在流末尾回一个 usage-only chunk，拿到真实 token 而非估算。
                if (requestStreamUsage) {
                    body.put("stream_options", JSONObject().put("include_usage", true))
                } else {
                    body.remove("stream_options")
                }
            }

            val requestBuilder = Request.Builder()
                .url(profile.baseUrl)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "text/event-stream")
            if (isAnthropic) {
                // Anthropic 用 x-api-key，不是 Bearer
                requestBuilder.addHeader("x-api-key", effectiveApiKey)
                requestBuilder.addHeader(
                    "anthropic-version",
                    AnthropicCompat.API_VERSION
                )
            } else {
                requestBuilder.addHeader("Authorization", "Bearer $effectiveApiKey")
            }
            val request = requestBuilder
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()

            // 带指数退避的重试：只重试可恢复错误（429/5xx/网络异常）
            val response = try {
                executeWithRetry(request, onThinking)
            } catch (e: Exception) {
                DesktopLogger.error("Agent", "网络请求失败（已重试）：${e.describe}")
                onThinking("")
                // 不走 onUpdate，避免占 AI 聊天气泡
                onError("网络请求失败 · ${e.message}")
                return@withContext current
            }

            if (!response.isSuccessful) {
                val errStr = try {
                    response.use { it.body.string() }
                } catch (e: Exception) {
                    DesktopLogger.error("Agent", "读取错误响应体失败：${e.message}")
                    ""
                }
                // 部分中转/本地模型不认 stream_options，直接 400，且错误体往往只写
                // "Invalid parameter" 不带字段名，靠文案匹配会漏判导致一直 400。
                // 改为首次 400 就无条件去掉该字段重跑一轮；若仍 400，
                // requestStreamUsage 已置 false，下一轮会走正常报错分支，不会死循环。
                if (response.code == 400 && requestStreamUsage && !isAnthropic) {
                    requestStreamUsage = false
                    DesktopLogger.warn("Agent", "当前接口不支持 stream_options，已降级；本会话改用估算用量")
                    onThinking("接口不支持精确用量统计，已自动降级并重试…")
                    return@repeat
                }
                DesktopLogger.error("Agent", "API 错误 ${response.code}：${errStr.take(200)}")
                onThinking("")
                // 简短文案：`HTTP 429 · 用量配额已用尽`
                // 不走 onUpdate，避免占 AI 聊天气泡
                onError(
                    ApiErrorInfo
                        .format(response.code, errStr)
                )
                return@withContext current
            }

            val contentBuilder = StringBuilder()
            val reasoningBuilder = StringBuilder()
            var toolCalls: MutableMap<Int, ToolCallAccumulator> = mutableMapOf()
            var finishReason = ""

            try {
                // 流式读取放到可取消包装里：
                // readUtf8Line() 是阻塞读，协程取消不会中断它。
                // 取消时主动 response.close()，让阻塞读抛异常退出。
                withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()[Job]
                    val handle = job?.invokeOnCompletion { cause ->
                        if (cause is CancellationException) {
                            try { response.close() } catch (_: Exception) { }
                        }
                    }
                    try {
                        response.body.source().use { source ->
                            val onContentCb: (String) -> Unit = { content ->
                                contentBuilder.append(content)
                                onStream(content)
                            }
                            val onReasoningCb: (String) -> Unit = { r ->
                                reasoningBuilder.append(r)
                                onReasoning(r)
                            }
                            val onParseErrorCb: (String, String) -> Unit = { cls, data ->
                                DesktopLogger.warn("Agent", "SSE 单行 JSON 解析失败：$cls，行：${data.take(120)}")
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
                            // 真实 usage 到手就替换估算，并推到回溯面板。
                            parsed.apiUsage?.let { u ->
                                ContextTraceStore.noteApiUsage(
                                    sessionId, u.promptTokens, u.completionTokens, u.protocol, u.cachedTokens
                                )
                                val hit = if (u.promptTokens > 0) u.cachedTokens * 100 / u.promptTokens else 0
                                DesktopLogger.info(
                                    "Agent",
                                    "Token usage: prompt=${u.promptTokens}, cached=${u.cachedTokens} ($hit%), completion=${u.completionTokens}"
                                )
                            }
                        }
                    } finally {
                        handle?.dispose()
                    }
                }
            } catch (e: CancellationException) {
                // 用户取消：向上传播，不当作错误处理
                throw e
            } catch (e: Exception) {
                DesktopLogger.error("Agent", "SSE 流式解析失败：${e.describe}")
                onThinking("")
                // 解析错误不再作为 assistant 回复落库进会话历史，
                // 与网络/API 错误一致，交给 onError 走状态气泡路径。
                onError("流式解析失败 · ${e.message}")
                return@withContext current
            }

            val contentStr = contentBuilder.toString()
            val mergedStr = net.xinkong.furagent.shared.data.MessageContinuation
                .merge(continuationPrefix, contentStr)

            if (toolCalls.isEmpty()) {
                onThinking("")
                val final = mergedStr.ifBlank { "(无回复)" }

                // 硬约束：本轮真干了活却没写日记，系统拦一次让模型补上。
                // 正文先正常落地（它已经是给用户的答复），不再暂存——暂存的副作用是
                // 已显示的消息突然消失、补写后又冒出来，用户看到「a 没了→b 又没了」的闪烁。
                if (!diaryWritten && !diaryNudged && workToolCalls >= 1) {
                    diaryNudged = true
                    current = current + ChatMessage(
                        role = "assistant", content = final, type = "text",
                        reasoning = reasoningBuilder.toString()
                    )
                    onUpdate(current)
                    onStreamCommit()
                    messages.put(JSONObject().apply {
                        put("role", "assistant")
                        put("content", final)
                    })
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put("content", DiaryProtocol.NUDGE)
                    })
                    DesktopLogger.info("Agent", "[日记] 本轮未写工作日记，正文已落地，补写日记后即结束")
                    return@repeat
                }

                // 正文正常落地一次，不再用暂存值覆盖（覆盖会让先显示的内容闪回/消失）。
                current = current + ChatMessage(
                    role = "assistant", content = final, type = "text",
                    reasoning = reasoningBuilder.toString()
                )
                onUpdate(current)
                onStreamCommit()
                DesktopLogger.info("Agent", "对话结束")
                // 一轮正常结束后刷新余额：只认用户填的接口地址，留空什么都不做。
                // 失败只在 BalanceMonitor 内部记账，不影响这一轮已经完成的回答。
                runCatching {
                    val resolvedKey =
                        (ApiKeyResolver.resolve(settings, profile) as? ApiKeyResolver.Result.Found)?.key.orEmpty()
                    net.xinkong.furagent.shared.balance.BalanceMonitor.refreshAfterTurn(
                        profileId = profile.id,
                        apiKey = resolvedKey,
                        url = profile.balanceUrl
                    )
                }
                return@withContext current
            }

            if (mergedStr.isNotBlank()) {
                current = current + ChatMessage(
                    role = "assistant", content = mergedStr, type = "text"
                )
                onUpdate(current)
                onStreamCommit()
            }

            // 本轮 reasoning 作为独立消息落库（先于工具调用）。
            // 这样历史会话里能看到「思考过程 → 工具调用 → 思考过程 → ...」的完整过程。
            if (reasoningBuilder.isNotEmpty()) {
                current = current + ChatMessage(
                    role = "assistant", content = reasoningBuilder.toString(), type = "reasoning"
                )
                onUpdate(current)
                // 清空实时缓冲 本轮思考已落库成独立 reasoning 消息，
                // 必须把运行时缓冲一并清掉。之前只有“无工具调用 + 有正文”才走
                // onStreamCommit，所以“只有思考 + 工具调用”的轮次缓冲从不清：
                // 最后一条工作过程会把旧思考一直悬着，越积越长，
                // 既与已保存的消息重复，又看不到最新的思考。
                onStreamCommit()
            }

            // 截断检测：finish_reason=length 或 arguments 不是合法 JSON，
            // 说明模型输出被 max_tokens 截断，参数是半截的。
            //
            // 之前没有这个检查：半截 JSON 传给 JSONObject() 解析失败后
            // 静默降级成空对象，工具收到空参数，表现为「只执行了一部分」
            // 或「未提供 path」，而模型完全不知道发生了什么，会反复重试。
            val truncated = toolCalls.filterValues { acc ->
                val a = acc.arguments.toString().trim()
                a.isNotEmpty() && try {
                    JSONObject(a); false
                } catch (_: Exception) { true }
            }
            if (truncated.isNotEmpty()) {
                val detail = truncated.entries.joinToString("\n") { (idx, acc) ->
                    "· ${acc.name.ifBlank { "(未命名)" }}（第 ${idx + 1} 个）：参数 ${acc.arguments.length} 字符，结尾：" +
                            acc.arguments.toString().takeLast(60).replace('\n', ' ')
                }
                DesktopLogger.error(
                    "Agent",
                    "工具参数被截断（finish_reason=$finishReason）：${truncated.keys}"
                )
                onThinking("")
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
                current = current + ChatMessage(role = "assistant", content = msg, type = "text")
                onUpdate(current)
                onStreamCommit()
                return@withContext current
            }

            // 给每个 tool_call 算一个稳定的 id（三处统一）
            val callIds = mutableMapOf<Int, String>()
            val toolCallsForApi = JSONArray().apply {
                toolCalls.toSortedMap().forEach { (idx, acc) ->
                    val callId = acc.id.ifBlank { "call_${loopIndex}_$idx" }
                    callIds[idx] = callId
                    put(JSONObject().apply {
                        put("id", callId)
                        put("type", "function")
                        put("function", JSONObject().apply {
                            put("name", acc.name)
                            put("arguments", acc.arguments.toString())
                        })
                    })
                }
            }
            messages.put(JSONObject().apply {
                put("role", "assistant")
                put("content", contentStr.ifBlank { "" })
                put("tool_calls", toolCallsForApi)
            })

            // 工具并行执行：
            //   - 元工具（tool_search / tool_load）会改 loadedToolNames，必须串行；
            //   - 只要本轮含元工具，就整体串行（保守，避免竞态）；
            //   - 否则并行执行，UI 更新仍按原顺序串行，保证展示顺序稳定。
            val sortedCalls = toolCalls.toSortedMap().toList()
            val hasMetaTool = sortedCalls.any {
                it.second.name == "tool_search" || it.second.name == "tool_load" ||
                    it.second.name == "reexecute" ||
                    it.second.name == AskUserContract.TOOL_NAME
            }

            // 先按顺序把 tool_call 占位消息推给 UI（保持展示顺序）
            // 并行可见性 并行批次给同批调用写同一个 parallelGroup，
            // UI 据此把同批条目収进「并行 N」分组，用户能看出这几个是一起跑的。
            val parallelTag = if (!hasMetaTool && sortedCalls.size > 1) {
                "pg_${System.currentTimeMillis()}_$loopIndex"
            } else ""
            sortedCalls.forEach { (idx, acc) ->
                val callId = callIds[idx] ?: "call_${loopIndex}_$idx"
                current = current + ChatMessage(
                    role = "tool", content = "${friendlyName(acc.name)}\n${prettyJson(acc.arguments.toString())}",
                    type = "tool_call", toolCallId = callId, parallelGroup = parallelTag
                )
            }
            onUpdate(current)

            // 执行（并行或串行），结果按 idx 收集
            val results = LinkedHashMap<Int, Pair<ToolResult, Long>>()
            // 工作过程实时化
            // 原来所有工具跑完才把结果一次性追加进历史、一次性 onUpdate，
            // 所以磨刀那一段时间 UI 完全不动；等它跑完又“刷”地一下全出来。
            // 现在每个工具一结束就立即往历史里追一条并刷 UI。
            val uiLock = Any()
            fun reportToolResult(idx: Int, r: ToolResult, durationMs: Long) {
                val callId = callIds[idx] ?: "call_${loopIndex}_$idx"
                synchronized(uiLock) {
                    results[idx] = r to durationMs
                    current = current + ChatMessage(
                        role = "tool", content = r.output,
                        type = "tool_result", toolCallId = callId,
                        durationMs = durationMs, parallelGroup = parallelTag
                    )
                    // 在锁内调用 onUpdate：onUpdate 是快照覆盖语义，并行工具时若在锁外
                    // 调用，先完成的工具可能后到达 UI，把后完成工具追加的消息覆盖掉。
                    onUpdate(current)
                }
            }

            if (hasMetaTool || sortedCalls.size <= 1) {
                sortedCalls.forEach { (idx, acc) ->
                    // 每个工具执行前检查取消
                    currentCoroutineContext().ensureActive()
                    val argsJson = acc.arguments.toString()
                    val startMs = System.currentTimeMillis()
                    onThinking(ToolRunStatus.encode(friendlyName(acc.name), argsJson, startMs))
                    DesktopLogger.info("Agent", "调用工具（串行）：${acc.name}")
                    val r = runOneTool(
                        acc.name, argsJson, settings, loadedToolNames,
                        toolRepeatStreak, lastToolSig,
                        messages = messages
                    )
                    lastToolSig = try {
                        toolSignature(acc.name, JSONObject(argsJson.ifBlank { "{}" }))
                    } catch (_: Exception) { null }
                    reportToolResult(idx, r, System.currentTimeMillis() - startMs)
                }
            } else {
                onThinking("正在并行执行 ${sortedCalls.size} 个工具…")
                DesktopLogger.info("Agent", "并行执行 ${sortedCalls.size} 个工具：${sortedCalls.map { it.second.name }}")
                //   1) 用 supervisorScope 替代 coroutineScope：单个子协程失败不再取消整批；
                //   2) 每个 async 内部 try/catch 兜底，把异常（含 CancellationException 之外的
                //      一切 Throwable）转成 ToolResult.fail，保证子协程永不向外抛异常，
                //      awaitAll 一定能正常返回，不会出现“某个工具卡住导致整批 awaitAll 挂起”。
                //   3) 注意：CancellationException 必须原样重抛，否则会吞掉用户的中断信号。
                val executed = supervisorScope {
                    sortedCalls.map { (idx, acc) ->
                        async {
                            // 并行分支也要检查取消。
                            // 之前只在串行路径和收尾阶段检查，并行时用户点停止后
                            // 所有分支仍会全部跑完（工具副作用已发生）。
                            currentCoroutineContext().ensureActive()
                            // 实时阶段 并行时也告诉 UI 现在跑哪个工具，
                            // 否则并行跑一大堆工具时界面一直停在“并行执行 N 个工具”。
                            val startMs = System.currentTimeMillis()
                            onThinking(ToolRunStatus.encode(friendlyName(acc.name), acc.arguments.toString(), startMs))
                            val r = try {
                                runOneTool(
                                    acc.name, acc.arguments.toString(), settings, loadedToolNames,
                                    toolRepeatStreak, lastToolSig,
                                    messages = messages
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                DesktopLogger.error(
                                    "Agent",
                                    "并行工具 ${acc.name} 抛出异常：${t.describe}"
                                )
                                ToolResult.fail("执行异常：${t.describe}")
                            }
                            // 实时 这个工具一结束就刷 UI，不等其他并行工具
                            reportToolResult(idx, r, System.currentTimeMillis() - startMs)
                            Triple(idx, r, System.currentTimeMillis() - startMs)
                        }
                    }.awaitAll()
                }
                executed.forEach { (idx, r, dur) -> results[idx] = r to dur }
                // 并行分支同样推进 lastToolSig：否则下一轮仍复用进入并行前的旧签名，
                // 「同签名连续重复」的清零判断会基于过期基准，造成误判/漏拦。
                // 不在 async 内写共享变量（避免竞态），统一在 awaitAll 之后取排序后
                // 最后一个工具更新一次，语义与串行分支「取最后一个」一致。
                lastToolSig = try {
                    val lastAcc = sortedCalls.last().second
                    toolSignature(lastAcc.name, JSONObject(lastAcc.arguments.toString().ifBlank { "{}" }))
                } catch (_: Exception) { null }
            }

            // 串行收尾：UI 更新 + messages.put + 图片附加（保持顺序，drain 只做一次）
            sortedCalls.forEach { (idx, acc) ->
                // 工具跑完后、发结果前再检查一次取消。
                // 否则用户已点停止，工具结果仍会被推给 UI（“中断像安慰人”的元凶之一）。
                currentCoroutineContext().ensureActive()
                val callId = callIds[idx] ?: "call_${loopIndex}_$idx"
                val result = results[idx]?.first ?: ToolResult.fail("工具未执行")

                // 执行路径采集：成功与失败都记，失败点就是「弯路」。
                // 与移动端 Agent.kt:1543 的 recorder.step 对齐。
                recorder?.step(acc.name, acc.arguments.toString(), result.output)

                // tool_result 已在 reportToolResult 里追加并刷过 UI，这里只补模型侧消息

                // 工具返回原样送给模型
                val annotated = ContentHandleStore.annotateIfLarge(result.output, acc.name, acc.arguments.toString(), currentSessionId())
                messages.put(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", callId)
                    put("content", annotated)
                })

                // 日记状态跟踪：写成功才算写过；元工具/查询类不算「干活」。
                if (acc.name == "diary") {
                    val op = try {
                        JSONObject(acc.arguments.toString()).optString("op")
                    } catch (_: Exception) { "" }
                    if (op.lowercase() == "write" && !isToolCallFailure(result.output, result.success)) diaryWritten = true
                } else if (acc.name !in AgentConstants.NON_WORK_TOOLS) {
                    workToolCalls++
                }

                // 失败计数 元工具跳过；同一签名连续失败 3 次则中断循环。
                if (acc.name != "tool_search" && acc.name != "tool_load") {
                    val argsObj = try { JSONObject(acc.arguments.toString()) } catch (_: Exception) { JSONObject() }
                    val sig = toolSignature(acc.name, argsObj)
                    if (isToolCallFailure(result.output, result.success)) {
                        val streak = (toolFailureStreak[sig] ?: 0) + 1
                        toolFailureStreak[sig] = streak
                        DesktopLogger.warn("Agent", "工具 ${acc.name} 失败第 $streak 次（签名：${sig.take(80)}）")
                        if (streak >= TOOL_FAILURE_STREAK_LIMIT) {
                            DesktopLogger.error("Agent", "工具连续失败 $TOOL_FAILURE_STREAK_LIMIT 次，中断循环")
                            onThinking("")
                            val msg = "我连续 $TOOL_FAILURE_STREAK_LIMIT 次用相同参数调用" +
                                    "「${friendlyName(acc.name)}」都失败了，停止重试。\n\n" +
                                    "最后一次错误：${result.output.take(300)}"
                            current = current + ChatMessage(role = "assistant", content = msg, type = "text")
                            onUpdate(current)
                            onStreamCommit()
                            return@withContext current
                        }
                    } else {
                        toolFailureStreak.remove(sig)
                    }
                }
            }

            // 写完 diary 即本轮最后一步，系统直接结束，不再让模型输出收尾语。
            // 否则模型会在下一轮吐「已记录工作日记。」这类正文：它落地成最后一条 text，
            // 被 buildChatItems 当成结果气泡，而真正的结论被当成中间回复吞进工作过程。
            if (diaryWritten) return@withContext current // diary 写完即止

            // vision 二次拦截：本轮所有工具跑完后统一 drain 一次
            val pending = PendingImages.drain()
            if (pending.isEmpty()) {
                // nothing
            } else if (supportsVision) {
                val arr = JSONArray()
                arr.put(JSONObject().apply {
                    put("type", "text")
                    put("text", "以下是我刚获取的图片，请基于图片内容继续。")
                })
                var attached = 0
                pending.forEach { p ->
                    val dataUrl = readAsDataUrl(p, settings)
                    if (dataUrl == null) {
                        DesktopLogger.warn("Agent", "图片未能附加（过大或读取失败）：$p")
                        return@forEach
                    }
                    attached++
                    arr.put(JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().put("url", dataUrl))
                    })
                }
                if (attached > 0) {
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put("content", arr)
                    })
                } else {
                    DesktopLogger.warn("Agent", "本轮 ${pending.size} 张图片全部附加失败，未注入上下文")
                    // 不静默丢弃：以一段文本把失败事实回告模型，避免模型误以为
                    // 已经看到图片。中途不能插 system 角色（见 buildHistoryMessages），
                    // 用 user 身份附带，与 attached>0 分支的 user 图片消息结构一致。
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put("content", "【系统提示】本轮获取的 ${pending.size} 张图片全部未能附加（文件过大或读取失败），你并未看到这些图片内容，请勿假设已看到；可重新截图或缩小后再试。")
                    })
                }
            } else {
                DesktopLogger.info(
                    "Agent",
                    "模型 [${profile.name}] 不支持 vision，已丢弃 ${pending.size} 张待附加图片"
                )
            }
        }

        onThinking("")
        val finalMsg = ChatMessage(
            role = "assistant",
            content = "已达到最大工具调用轮数（$maxLoops），请重试"
        )
        current = current + finalMsg
        onUpdate(current)
        current
    }

    // 构建分层 tools 数组

    /**
     * 核心工具 + 已加载工具 + 元工具（DesktopTools 侧）
     * + 已加载的手机桥接工具（PhoneTools 侧）。
     *
     * PhoneTools 目前全部走"按需"（不在 CORE_TOOL_NAMES 里），
     * 只有 AI 通过 tool_load 加载后才出现在 tools 数组里。
     */
    private fun buildToolsArray(
        settings: DesktopSettings,
        supportsVision: Boolean,
        loadedNames: Set<String>
    ): JSONArray {
        val arr = JSONArray()
        val disabled = settings.disabledTools

        // DesktopTools（含 MCP）：核心 + 已加载 + 两个元工具
        DesktopTools.getToolListWithLoaded(loadedNames).forEach { t ->
            if (t.name in disabled) return@forEach
            if (!supportsVision && t.name in VISION_TOOLS) return@forEach
            // 单个工具的 schema 坏了只跳过它，不能炸掉整个对话
            val params = try {
                JSONObject(t.paramsSchema)
            } catch (e: Exception) {
                DesktopLogger.warn(
                    "Agent",
                    "工具 ${t.name} paramsSchema 解析失败，本轮已跳过：${e.message}"
                )
                return@forEach
            }
            arr.put(ToolSchemaCompact.compact(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", t.name)
                    put("description", t.description)
                    put("parameters", params)
                })
            }))
        }

        // PhoneTools：只在已加载时出现
        PhoneTools.TOOLS.forEach { t ->
            if (t.name in disabled) return@forEach
            if (t.name !in loadedNames) return@forEach
            val params = try {
                JSONObject(t.paramsSchema)
            } catch (e: Exception) {
                DesktopLogger.warn(
                    "Agent",
                    "工具 ${t.name} paramsSchema 解析失败，本轮已跳过：${e.message}"
                )
                return@forEach
            }
            arr.put(ToolSchemaCompact.compact(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", t.name)
                    put("description", t.description)
                    put("parameters", params)
                })
            }))
        }

        return arr
    }

    /** 压缩模型：用户单独指定 → 会话摘要模型 → 主对话模型。 */
    private fun compactProfileFor(
        settings: DesktopSettings,
        main: DesktopModelProfile
    ): DesktopModelProfile =
        settings.profiles.firstOrNull { it.id == settings.compactProfileId && it.kind != "image" }
            ?: settings.profiles.firstOrNull { it.id == settings.summaryProfileId && it.kind != "image" }
            ?: main

    /**
     * 用户点「立即压缩」时当场执行一次压缩：切出旧消息 → 调压缩模型 → 产出摘要。
     * 不在这里改 UI 历史，由调用方把摘要条置顶写回、并持久化；UI 原消息一条不删。
     */
    suspend fun compactNow(
        settings: DesktopSettings,
        history: List<ChatMessage>,
        sessionId: String
    ): ManualCompactOutcome {
        val main = settings.currentProfile()
            ?: return ManualCompactOutcome(failure = ManualCompactFailure.NO_PROFILE)
        val profile = compactProfileFor(settings, main)
        val resolved = ApiKeyResolver.resolve(settings, profile)
        val key = if (resolved is ApiKeyResolver.Result.Found) resolved.key else ""
        // 空 Key 不再提前拒绝：本地模型可直连，compactConversation 还会用主对话 Key 兜底。
        val clean = history.filterNot { it.type == ConversationCompactor.SUMMARY_TYPE }
        val active = ConversationCompactor.activeView(sessionId, clean)
        val compactInput = ConversationCompactor.compactionInput(active, clean)
        val split = ConversationCompactor.splitForManualCompaction(compactInput)
        if (!split.shouldCompact) return ManualCompactOutcome(failure = ManualCompactFailure.NO_CONTENT)
        val digest = compactConversation(
            settings, profile, split.toSummarize, sessionId, key,
            boundaryId = ConversationCompactor.boundaryOf(sessionId, split),
            minSourceChars = 120
        )
        if (digest.isBlank()) {
            val detail = ConversationCompactor.lastError
            DesktopLogger.warn("Agent", "[压缩失败] ${detail ?: "unknown error"}")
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

    /** 会话级压缩：整段旧对话 → 一条 system 摘要消息。 */
    private suspend fun compactConversation(
        settings: DesktopSettings,
        profile: DesktopModelProfile,
        dropped: List<ChatMessage>,
        sessionKey: String,
        fallbackKey: String,
        boundaryId: String = "",
        minSourceChars: Int = 300
    ): String {
        // 压缩模型没单独配 Key（本地模型常见）时，用主对话已解析出来的 Key
        val resolved = ApiKeyResolver.resolve(settings, profile)
        val key = if (resolved is ApiKeyResolver.Result.Found) resolved.key
        else fallbackKey.ifBlank { "" }
        val entries = dropped
            .map {
                // 上一轮摘要必须原文进入压缩输入，formatEntry 会把 system 截断到 300 字，累积压缩会丢上下文。
                if (it.type == ConversationCompactor.SUMMARY_TYPE) it.content
                else ConversationCompactor.formatEntry(it.role, it.type, it.content)
            }
            .filter { it.isNotBlank() }
        val cfg = OneShotConfig(
            baseUrl = profile.baseUrl, apiKey = key, model = profile.model,
            protocol = profile.protocol, maxTokens = 2000, temperature = 0.2, timeoutSeconds = 60
        )
        DesktopLogger.info("Agent", "[压缩] 会话级压缩 ${dropped.size} 条旧消息，模型=${profile.name}")
        return ConversationCompactor.summarize(
            sessionKey, entries,
            llm = { s, u -> LlmOneShot.complete(cfg, s, u) },
            boundaryId = boundaryId,
            minSourceChars = minSourceChars
        )
    }


    private fun buildHistoryMessages(
        history: List<ChatMessage>,
        messages: JSONArray,
        settings: DesktopSettings,
        supportsVision: Boolean
    ) {
        var i = 0
        while (i < history.size) {
            val msg = history[i]
            when (msg.type) {
                "tool_call" -> {
                    // 把连续的一批 tool_call 合并到同一条 assistant 消息的 tool_calls 数组里。
                    // 旧实现每条 tool_call 单独 put 一条 assistant + 一条 tool，
                    // 于是「AI 说一句话 + 并行调 3 个工具」被还原成 3 条 assistant 消息，
                    // 每条 content 都回填成同一句话。后果：
                    //   1. Anthropic 协议要求 user/assistant 交替，3 条连续 assistant 直接 400；
                    //   2. content 重复 N 次，token 严重浪费；
                    //   3. 语义上模型看到的是「说了 3 遍同一句话，各调 1 个工具」。
                    // 正解：收集本批所有 tool_call，put 一条 assistant（带 N 个 tool_calls），
                    // 再 put N 条 tool 消息，与真实 API 响应结构对齐。
                    val batchCalls = mutableListOf<JSONObject>()
                    val batchResults = mutableListOf<JSONObject>()
                    // 回填 content：紧邻本批之前的 assistant text（如果有）
                    val prevText = history.getOrNull(i - 1)
                        ?.takeIf { it.type == "text" && it.role == "assistant" }
                        ?.content ?: ""
                    while (i < history.size && history[i].type == "tool_call") {
                        val cur = history[i]
                        val firstLine = cur.content.substringBefore('\n').trim()
                        val argsPart = cur.content.substringAfter('\n', "").trim()
                        val toolName = resolveToolName(firstLine)
                        val argsJson = try {
                            if (argsPart.isBlank()) "{}" else JSONObject(argsPart).toString()
                        } catch (_: Exception) { "{}" }
                        val callId = cur.toolCallId.ifBlank {
                            "call_${cur.id.replace("-", "")}"
                        }
                        batchCalls.add(JSONObject().apply {
                            put("id", callId)
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", toolName)
                                put("arguments", argsJson)
                            })
                        })
                        // 按 toolCallId 配对，不能只看位置相邻：
                        // 并行跑一批工具时历史是 [A_call, B_call, C_call, B_result, A_result, C_result]，
                        // 按位置会误判 A 未返回、B 未返回。
                        val resultMsg = history.firstOrNull {
                            it.type == "tool_result" && it.toolCallId.isNotBlank() &&
                                    it.toolCallId == callId
                        } ?: run {
                            // 兼容旧数据（没存 toolCallId）：退回位置相邻判断
                            val pos = history.indexOf(cur) + 1
                            history.getOrNull(pos)
                                ?.takeIf { it.type == "tool_result" && it.toolCallId.isBlank() }
                        }
                        if (resultMsg != null) {
                            batchResults.add(JSONObject().apply {
                                put("role", "tool")
                                put("tool_call_id", callId)
                                put("content", resultMsg.content)
                            })
                        } else {
                            batchResults.add(JSONObject().apply {
                                put("role", "tool")
                                put("tool_call_id", callId)
                                put("content", "（该工具调用未记录返回结果）")
                            })
                        }
                        i += 1
                    }
                    messages.put(JSONObject().apply {
                        put("role", "assistant")
                        put("content", prevText)
                        put("tool_calls", JSONArray().apply {
                            batchCalls.forEach { put(it) }
                        })
                    })
                    batchResults.forEach { messages.put(it) }
                }
                "tool_result" -> i += 1
                "system_note" -> i += 1
                "compaction" -> {
                    // 会话摘要：作为稳定的 system 消息注入。它位于历史最前面（压缩时置顶），
                    // 与主 system prompt 一起构成不变前缀，后续每轮命中 KV 缓存。
                    messages.put(JSONObject().apply {
                        put("role", "system")
                        put("content", msg.content)
                    })
                    i += 1
                }
                else -> {
                    val hasBody = msg.content.isNotBlank() || msg.imagePaths.isNotEmpty()
                    if (hasBody && (msg.role == "user" || msg.role == "assistant")) {
                        messages.put(buildMessageObject(msg, settings, supportsVision))
                    } else if (hasBody && msg.role == "system") {
                        // 注入给模型的系统通知（如「子代理完成」回流）此前被这里丢弃，
                        // 模型永远看不到，只能自己调 sub_session 去查。
                        // 请求中不允许中途插入 system 角色，故以 user 身份附带并标明来源。
                        val notice = "【系统通知】\n" + msg.content
                        // 防连续 user：如果最后一条已经是 user（用户刚发完消息 / 上一条 system_note 已合并），
                        // 合并进去。OpenAI 协议虽不报错但浪费 token；Anthropic 严格交替会 400。
                        val last = if (messages.length() > 0) messages.optJSONObject(messages.length() - 1) else null
                        if (last != null && last.optString("role") == "user") {
                            when (val prev = last.opt("content")) {
                                is String -> last.put("content", prev + "\n\n" + notice)
                                is JSONArray -> prev.put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", notice)
                                })
                                else -> messages.put(JSONObject().apply {
                                    put("role", "user")
                                    put("content", notice)
                                })
                            }
                        } else {
                            messages.put(JSONObject().apply {
                                put("role", "user")
                                put("content", notice)
                            })
                        }
                    }
                    i += 1
                }
            }
        }
    }

    private fun buildMessageObject(
        msg: ChatMessage,
        settings: DesktopSettings,
        supportsVision: Boolean
    ): JSONObject {
        val obj = JSONObject()
        obj.put("role", msg.role)
        if (msg.imagePaths.isEmpty() || !supportsVision) {
            obj.put("content", msg.content)
            return obj
        }
        val arr = JSONArray()
        if (msg.content.isNotBlank()) {
            arr.put(JSONObject().apply { put("type", "text"); put("text", msg.content) })
        }
        var hasImage = false
        for (path in msg.imagePaths) {
            val dataUrl = readAsDataUrl(path, settings) ?: continue
            hasImage = true
            arr.put(JSONObject().apply {
                put("type", "image_url")
                put("image_url", JSONObject().put("url", dataUrl))
            })
        }
        obj.put("content", if (hasImage || msg.content.isNotBlank()) arr else msg.content)
        return obj
    }

    // 图片 Base64 缓存。
    // 原实现每次 buildMessageObject 都会重新读文件、压缩、转 Base64。
    // 当历史里有图片时，每一轮对话（多次请求）都会重复这套极其耗 CPU 和 IO 的操作。
    //
    // LRU（accessOrder=true）：最多保留 100 张，超出自动淘汰最老的。
    // 旧实现用 ConcurrentHashMap + "size > 100 就 clear()"，会在 101 张时全部失效，
    // 导致后续任何请求都要重新读盘 + 压缩 + base64。
    // 用 synchronized 包装访问（LinkedHashMap 非线程安全）。
    private val dataUrlCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > 100
    }

    private fun readAsDataUrl(path: String, settings: DesktopSettings): String? {
        return try {
            val f = File(path)
            if (!f.exists() || !f.isFile) return null

            // 缓存 Key 包含文件路径、修改时间、压缩参数，任何一个变了都重新生成
            val cacheKey = "${f.absolutePath}_${f.lastModified()}_${settings.imageCompress}_${settings.imageCompressQuality}_${settings.imageCompressMaxDim}"
            synchronized(dataUrlCache) { dataUrlCache[cacheKey] }?.let { return it }

            val effectiveMaxDim = if (settings.imageCompress) settings.imageCompressMaxDim else 1920
            val effectiveQuality = if (settings.imageCompress) settings.imageCompressQuality else 90

            var reencodedToJpeg = false
            val bytes = if (isImageExtension(f.extension.lowercase())) {
                val compressed = compressImageBytes(f, effectiveQuality, effectiveMaxDim)
                if (compressed != null) {
                    reencodedToJpeg = true
                    compressed
                } else {
                    f.readBytes()
                }
            } else {
                f.readBytes()
            }
            if (bytes.size > MAX_IMAGE_BYTES) {
                DesktopLogger.warn(
                    "Agent",
                    "图片过大（${bytes.size} 字节 > $MAX_IMAGE_BYTES 字节）跳过：$path"
                )
                return null
            }
            val ext = path.substringAfterLast('.', "jpg").lowercase()
            // compressImageBytes 统一用 JPEG writer 重编码，得到的字节就是 JPEG；
            // 此时不能再按原扩展名声明 mime，否则 png/gif/webp 会「声明 image/png
            // 却是 JPEG 字节」。仅当压缩失败回落到原始字节（或非图片扩展名）时，
            // 才按原扩展名推断。
            val mime = if (reencodedToJpeg) "image/jpeg" else when (ext) {
                "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"
                else -> "image/jpeg"
            }
            val dataUrl = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"
            synchronized(dataUrlCache) { dataUrlCache[cacheKey] = dataUrl }
            // LRU 自动淘汰，无需手动清空
            dataUrl
        } catch (e: Exception) {
            DesktopLogger.error("Agent", "读取图片失败：$path - ${e.message}")
            null
        }
    }

    private fun isImageExtension(ext: String): Boolean =
        ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

    private fun compressImageBytes(src: File, quality: Int, maxDim: Int): ByteArray? {
        return try {
            val img = javax.imageio.ImageIO.read(src) ?: return null
            val scale = minOf(
                maxDim.toFloat() / img.width,
                maxDim.toFloat() / img.height,
                1f
            )
            val newW = (img.width * scale).toInt().coerceAtLeast(1)
            val newH = (img.height * scale).toInt().coerceAtLeast(1)
            val buffered = java.awt.image.BufferedImage(
                newW, newH, java.awt.image.BufferedImage.TYPE_INT_RGB
            )
            val g = buffered.createGraphics()
            g.setRenderingHint(
                java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR
            )
            g.drawImage(img, 0, 0, newW, newH, null)
            g.dispose()

            val bos = java.io.ByteArrayOutputStream()
            val writers = javax.imageio.ImageIO.getImageWritersByFormatName("jpg")
            if (writers.hasNext()) {
                val writer = writers.next()
                val ios = javax.imageio.ImageIO.createImageOutputStream(bos)
                writer.output = ios
                val param = writer.defaultWriteParam
                param.compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                param.compressionQuality = (quality / 100f).coerceIn(0.1f, 1f)
                writer.write(
                    null,
                    javax.imageio.IIOImage(buffered, null, null),
                    param
                )
                ios.close()
                writer.dispose()
            } else {
                javax.imageio.ImageIO.write(buffered, "jpg", bos)
            }
            bos.toByteArray()
        } catch (e: Exception) {
            DesktopLogger.warn("Agent", "压缩图片失败：${e.message}")
            null
        }
    }

    /**
     * displayName → name 反查。
     * 加 tool_search / tool_load 两个元工具映射。
     */
    private fun resolveToolName(displayOrName: String): String {
        when (displayOrName) {
            "工具搜索" -> return "tool_search"
            "加载工具" -> return "tool_load"
        }
        if (displayOrName == "tool_search" || displayOrName == "tool_load") return displayOrName
        if (DesktopTools.TOOLS.any { it.name == displayOrName }) return displayOrName
        if (PhoneTools.TOOLS.any { it.name == displayOrName }) return displayOrName
        DesktopTools.TOOLS.firstOrNull { it.displayName == displayOrName }?.let { return it.name }
        PhoneTools.TOOLS.firstOrNull { it.displayName == displayOrName }?.let { return it.name }
        return displayOrName
    }

    /**
     * 带指数退避的 HTTP 请求。
     *
     * 只重试“可恢复”错误：
     *   - 网络异常（IOException / 超时）
     *   - HTTP 429（限流）、500/502/503/504（服务端瞬时故障）
     * 不重试 4xx（除 429）——那是请求本身的问题，重试无意义。
     *
     * 退避：1s → 2s → 4s（带 ±30% 抖动，避免惊群）。
     */
    private suspend fun executeWithRetry(
        request: Request,
        onThinking: (String) -> Unit
    ): Response {
        val maxRetries = API_MAX_RETRIES
        var lastError: Exception? = null
        for (attempt in 0..maxRetries) {
            try {
                val resp = executeCancellable(httpClient.newCall(request))
                val code = resp.code
                // 429 要区分「限速」和「配额用尽」：
                //   限速 → 重试有意义
                //   配额用尽 → 重试纯浪费（要等重置或充值）
                val retryable = if (code == 429) {
                    val body = try {
                        resp.peekBody(4096).string()
                    } catch (_: Exception) { "" }
                    ApiErrorInfo.explain(429, body).retryable
                } else {
                    code == 500 || code == 502 || code == 503 || code == 504
                }
                if (!retryable || attempt == maxRetries) return resp
                // 可重试：关掉响应体，退避后重试
                resp.close()
                val baseMs = 1000L shl attempt // 1s, 2s, 4s
                val jitter = (baseMs * 0.3 * (Math.random() * 2 - 1)).toLong()
                val waitMs = (baseMs + jitter).coerceAtLeast(200L)
                DesktopLogger.warn("Agent", "API $code，第 ${attempt + 1} 次重试，等待 ${waitMs}ms")
                // 友好提示 用共享错误解释器，与安卓端文案一致
                onThinking(
                    ApiErrorInfo
                        .retryHint(code, attempt + 1, maxRetries + 1, waitMs)
                )
                delay(waitMs.milliseconds)
            } catch (e: CancellationException) {
                // 用户取消：直接向上传播，不重试
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt == maxRetries) throw e
                val baseMs = 1000L shl attempt
                val jitter = (baseMs * 0.3 * (Math.random() * 2 - 1)).toLong()
                val waitMs = (baseMs + jitter).coerceAtLeast(200L)
                DesktopLogger.warn("Agent", "网络异常（${e.javaClass.simpleName}），第 ${attempt + 1} 次重试，等待 ${waitMs}ms")
                onThinking("网络异常，${waitMs / 1000}s 后重试…")
                delay(waitMs.milliseconds)
            }
        }
        throw lastError ?: IllegalStateException("请求失败且无异常信息")
    }

    /**
     * 可取消的 OkHttp 同步调用。
     *
     * OkHttp 的 execute() 是阻塞调用，不响应协程取消。这里用
     * suspendCancellableCoroutine 包装，协程取消时主动 call.cancel()，
     * 立即中断阻塞，避免「用户点了停止但请求还在跑」。
     */
    private suspend fun executeCancellable(call: okhttp3.Call): Response =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                try {
                    val resp = call.execute()
                    if (cont.isActive) cont.resume(resp) else resp.close()
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }

    /**
     * 执行单个工具（含元工具拦截）。
     * 抽出来供串行 / 并行两条路径复用。
     */
    private suspend fun runOneTool(
        name: String,
        argsJson: String,
        settings: DesktopSettings,
        loadedToolNames: MutableSet<String>,
        repeatStreak: MutableMap<String, Int>? = null,
        lastSig: String? = null,
        /** 发给模型的 messages（含历史 tool_calls），供 reexecute 取回原始参数。 */
        messages: JSONArray
    ): ToolResult {
        // 重复调用拦截：同签名连续 N 次直接不执行，返回纠正提示。
        //
        // 为什么放在最前面：模型卡死循环时，每次重试都是完整的一轮
        // （重发全部历史 + 等模型生成），成本极高。在入口就拦掉，
        // 只花一次 tool 消息的钱。
        if (repeatStreak != null) {
            val sig = try {
                toolSignature(name, JSONObject(argsJson.ifBlank { "{}" }))
            } catch (_: Exception) {
                "$name|$argsJson"
            }
            // 并行分支下多个 async 同时进入这里：retainAll 会遍历 keys，
            // 另一协程同时 put 就会抛 ConcurrentModificationException
            //（实测 schedule / phone_status / execute_command / sub_session(status) 并行必崩，串行正常）。
            // 读-改-写 + 清理必须在同一把锁内完成。
            val streak = synchronized(repeatStreak) {
                val prev = repeatStreak[sig] ?: 0
                val next = prev + 1
                repeatStreak[sig] = next
                // 签名变了，其他签名的计数清零（只关心「连续」）
                if (lastSig != null && lastSig != sig) {
                    repeatStreak.keys.retainAll { it == sig }
                }
                next
            }
            if (streak > TOOL_REPEAT_LIMIT) {
                DesktopLogger.warn(
                    "Agent",
                    "工具 $name 同参数已重复 $streak 次，已拦截（签名：${sig.take(80)}）"
                )
                return ToolResult.fail(
                    "【已拦截】你已连续 ${streak - 1} 次用完全相同的参数调用「$name」，" +
                            "结果没有变化，再试一次也不会不同。\n\n" +
                            "必须换一种方式，例如：\n" +
                            "1. 检查参数名/结构是否写错（对照工具 schema 逐字核对）\n" +
                            "2. 换一个工具完成同样的事\n" +
                            "3. 先读文件/搜索确认现状，再决定怎么改\n" +
                            "4. 如果确实无法推进，直接告诉用户卡在哪里，不要继续重试"
                )
            }
        }
        return when (name) {
            // 元工具拦截：本地处理，不进 DesktopTools
            "tool_search" -> {
                val args = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
                val query = args.optString("query", "").trim()
                val category = args.optString("category", "").trim()
                if (query.isBlank()) {
                    ToolResult.fail("tool_search 需要 query 参数")
                } else {
                    val text = DesktopTools.searchToolsForAgent(query, category)
                    val names = parseToolNamesFromSearchResult(text)
                    names.forEach { loadedToolNames.add(it) }
                    if (names.isNotEmpty()) {
                        DesktopLogger.info(
                            "Agent",
                            "tool_search 命中 ${names.size} 个：$names，已加入本轮 tools"
                        )
                    }
                    ToolResult.ok(text)
                }
            }
            "tool_load" -> {
                val args = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
                val toolName = args.optString("name", "").trim()
                if (toolName.isBlank()) {
                    ToolResult.fail("tool_load 需要 name 参数")
                } else {
                    val text = DesktopTools.loadToolForAgent(toolName)
                    if (isToolFailure(text)) {
                        ToolResult.fail(text.trim())
                    } else {
                        loadedToolNames.add(toolName)
                        DesktopLogger.info("Agent", "tool_load 加载 $toolName 成功")
                        ToolResult.ok(text)
                    }
                }
            }
            "reexecute" -> {
                val args = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
                val resolved = ToolReplay.resolve(messages, args)
                if (!resolved.ok) {
                    ToolResult.fail(resolved.error ?: "无法重放工具调用")
                } else {
                    val target = resolved.resolved!!
                    DesktopLogger.info("Agent", "reexecute 重放 ${target.name}(${target.callId})")
                    // 递归走正常执行路径；目标不是 reexecute 自身（resolve 已排除），不会成环。
                    runOneTool(
                        target.name, target.arguments.toString(), settings, loadedToolNames,
                        repeatStreak, lastSig, messages
                    )
                }
            }
            AskUserContract.TOOL_NAME -> {
                val args = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
                val parsed = AskUserContract.parse(args)
                val req = parsed.request
                if (req == null) {
                    ToolResult.fail(parsed.error ?: "Invalid ask_user arguments")
                } else {
                    // 子代理在后台跑，没有人工确认入口：ask_user 不弹给用户、不占 300s。
                    // 决策问题升级给主代理，随子会话完成事件回灌；子代理继续其他工作。
                    val fromSub = currentCoroutineContext()[kotlinx.coroutines.CoroutineName]?.name ==
                            DesktopConfirmation.SUBSESSION_COROUTINE_NAME
                    if (fromSub) {
                        val subId = currentSessionId()
                        DesktopTools.SubSessionProgress.addDecisionRequest(
                            subId, AskUserContract.escalationText(req)
                        )
                        ToolResult.ok(AskUserContract.escalationAck(req))
                    } else {
                        val choice = DesktopAskUserBroker.ask(req)
                        ToolResult.ok(AskUserContract.answerText(req.question, choice))
                    }
                }
            }
            else -> executeTool(name, argsJson, settings)
        }
    }

    private suspend fun executeTool(
        name: String, argsJson: String, settings: DesktopSettings
    ): ToolResult {
        // 工具执行前再确认一次未取消。
        // 调用方（runOneTool）已经检查过，但元工具分支可能耗时（tool_search 扫目录），
        // 这里再兵一道，避免“用户已点停止但工具仍被执行”。
        currentCoroutineContext().ensureActive()
        if (name in settings.disabledTools) {
            DesktopLogger.warn("Agent", "拒绝调用已禁用工具：$name")
            return ToolResult.fail("工具 $name 已被禁用")
        }
        return try {
            if (name in PhoneTools.TOOLS.map { it.name }) {
                PhoneTools.execute(name, argsJson)
            } else {
                DesktopTools.execute(name, argsJson)
            }
        } catch (e: CancellationException) {
            // 取消信号必须原样上抛，不能当成工具失败
            throw e
        } catch (e: Exception) {
            DesktopLogger.error(
                "Agent",
                "工具 $name 执行抛出异常：${e.describe}\n" +
                        e.stackTrace.take(5).joinToString("\n") { "  at $it" }
            )
            ToolResult.fail("执行异常：${e.describe}")
        } catch (e: LinkageError) {
            // 类加载失败（NoClassDefFoundError 等 Error，catch Exception 接不住）：
            // 典型场景是运行中触发增量构建、build/classes 输出目录被重写的窗口期。
            // 转成工具失败回传 AI 可重试，而不是穿透协程把进程打崩
            DesktopLogger.error(
                "Agent",
                "工具 $name 类加载失败：${e.describe}\n" +
                        e.stackTrace.take(5).joinToString("\n") { "  at $it" }
            )
            ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}工具类加载失败：${e.message}（可能正在重新构建，稍后重试即可）")
        }
    }

    /**
     * 构建 system prompt。依赖本轮 query 的检索型内容不写进 system（会破坏 KV 缓存前缀），
     * 而是收集到 [dynamicOut]，由调用方放到 history 之后注入。
     */
    private fun buildSystemPrompt(
        settings: DesktopSettings,
        sessionPrompt: String = "",
        planPrompt: String = "",
        query: String = "",
        tasks: List<PlanTasks.Task> = emptyList(),
        dynamicOut: MutableList<String>? = null,
        groupId: String = "",
        /** false 时跳过一切记忆类注入（长期记忆/画像/记忆地图/项目画像/知识库/路径） */
        allowMemory: Boolean = true
    ): String {
        // 时间戳只到天
        val now = DateFormats.formatDate()
        val os = "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})"

        // 变量统一走共享 PromptVariables（与手机端/自定义模板同一套）：
        // {TIME}/{OS}/{PATHS}/{LANGUAGE}/{LANGUAGE_INSTRUCTION}/{APP_NAME}
        val pv = net.xinkong.furagent.shared.memory.PromptVariables
        val fill: net.xinkong.furagent.shared.memory.PromptVariables.Builder.() -> Unit = {
            time(now); os(os); paths("本机文件"); appName("FurAgent"); language()
        }
        val base = pv.render(
            if (settings.systemPromptMode == "replace" && settings.systemPromptFull.isNotBlank())
                settings.systemPromptFull else SYSTEM_PROMPT,
            fill
        )
        // 回答语言指令：按系统语言中文/英文，未匹配回退中文；末尾追加确保生效。
        // 若用户模板已包含 {LANGUAGE_INSTRUCTION} 的展开结果，不重复追加同一句。
        val langInstruction = pv.languageInstruction()
        var prompt = if (langInstruction in base) base else base + "\n\n" + langInstruction

        // ── 背景资料注入 ──
        // 每块都自带 isNotBlank()：检索不到内容就不占 token。
        // 做的是「按本轮 query 检索后只带相关部分」，而不是预先猜这一轮要不要带。
        if (allowMemory) run {
            // 记忆留在 system（遵循度敏感）；环境信息已挪到首条 user 消息，
            // 见 chat() 里的 envSection 处理，此处不再拼接。
            // 按本轮问题检索，而不是固定注入最近 20 条记忆。
            val mem = MemoryStore.toPromptString(query = query, groupId = groupId)
            if (mem.isNotBlank()) dynamicOut?.add(mem)
            val kbPrompt = try {
                net.xinkong.furagent.shared.knowledge.KnowledgeTools.renderForPrompt(
                    DesktopPaths.dataDir(), query, groupId = groupId
                )
            } catch (_: Exception) {
                ""
            }
            if (kbPrompt.isNotBlank()) dynamicOut?.add(kbPrompt)
            // 稳定画像：每轮常驻，优先级高于「检索命中的碎片」。没有画像时为空串。
            val profilePrompt = try {
                net.xinkong.furagent.shared.profile.UserProfile.renderForPrompt(DesktopPaths.dataDir())
            } catch (_: Exception) {
                ""
            }
            if (profilePrompt.isNotBlank()) prompt = "$prompt\n\n$profilePrompt"
            // 记忆地图：一行一个主题，补上「检索看不到全貌」的盲区。
            // 桌面端与移动端各自基于本地 memory.json 重建；地图是派生物，不需要跨端同步。
            // 顺序与移动端一致（清单 order 70 → 80）：先给全貌，再给此刻的项目细节。
            val digestPrompt = try {
                net.xinkong.furagent.shared.memory.MemoryDigest.maybeRebuild(DesktopPaths.dataDir())
                net.xinkong.furagent.shared.memory.MemoryDigest.renderForPrompt(DesktopPaths.dataDir(), groupId)
            } catch (_: Exception) {
                ""
            }
            if (digestPrompt.isNotBlank()) prompt = "$prompt\n\n$digestPrompt"
            // 项目/任务画像（工作记忆层）：只描述此刻，1 小时 TTL 自动过期。
            val projectPrompt = try {
                net.xinkong.furagent.shared.profile.ProjectProfile.renderForPrompt(
                    DesktopPaths.dataDir(), tasks
                )
            } catch (_: Exception) {
                ""
            }
            if (projectPrompt.isNotBlank()) dynamicOut?.add(projectPrompt)
            // 程序性记忆：找一条最接近的已知执行路径作为参考。
            // 桌面端只消费不采集——采集在移动端完成，经配置包同步过来。
            val pathPrompt = try {
                net.xinkong.furagent.shared.playbook.Playbook
                    .renderForPrompt(DesktopPaths.dataDir(), query)
            } catch (_: Exception) {
                ""
            }
            if (pathPrompt.isNotBlank()) dynamicOut?.add(pathPrompt)
        }

        if (settings.disabledTools.isNotEmpty()) {
            prompt += net.xinkong.furagent.shared.prompt.AgentPrompts.disabledTools(settings.disabledTools.joinToString(", "))
        }

        if (settings.systemPromptMode != "replace" && settings.systemPromptAddon.isNotBlank()) {
            prompt += "\n\n${net.xinkong.furagent.shared.prompt.AgentPrompts.USER_ADDON_HEADER}\n" + settings.systemPromptAddon
        }

        // 会话专用提示词：只作用于当前会话，追加在全局指令之后
        if (sessionPrompt.isNotBlank()) {
            prompt += "\n\n${net.xinkong.furagent.shared.prompt.AgentPrompts.SESSION_PROMPT_HEADER}\n$sessionPrompt"
        }
        val expert = ExpertPreset.fromId(settings.expertPreset).instruction
        if (expert.isNotBlank()) prompt += "\n\n$expert"

        // 任务规划交给 AI 自己判断：注入执行规范 + 回注上一轮未完成的清单进度。
        prompt += "\n\n" + PlanTasks.PROTOCOL
        prompt += "\n\n" + AgentPrompts.mcpManagement(McpManageContract.OPS_TEXT, android = false)
        if ("config_sync" !in settings.disabledTools) {
            prompt += "\n\n" + AgentPrompts.CONFIG_SYNC
        }
        if (planPrompt.isNotBlank()) dynamicOut?.add(planPrompt)
        if ("kb_search" !in settings.disabledTools) {
            prompt += "\n\n" + AgentPrompts.KB_SEARCH
        }
        // 用户画像：system 里可能有一段「关于用户」，用它调整称呼与沟通方式。
        prompt += "\n\n" + AgentPrompts.USER_PROFILE

        // 工作日记：只注入写入规范；日记正文按需通过 kb_search/diary 工具检索，不占每轮 token。
        // 用户禁用 diary 工具后不再注入，避免要求 AI 调用不存在的工具。
        if ("diary" !in settings.disabledTools) {
            prompt += "\n\n" + DiaryProtocol.RULES
        }
        return prompt
    }

    private fun friendlyName(toolName: String): String =
        DesktopTools.displayName(toolName).takeIf { it != toolName }
            ?: PhoneTools.TOOLS.firstOrNull { it.name == toolName }?.displayName
            ?: toolName

    /**
     * 按模型能力强制关闭思考。
     * 仅当 profile.supportsDisableThinking 为 true 时才加参数。
     * 具体字段分派逻辑在 shared 的 applyDisableThinking（与手机端共用）。
     * internal：供 SessionSummarizer 复用。
     */
    internal fun applyDisableThinking(
        body: JSONObject,
        profile: DesktopModelProfile
    ) {
        if (!profile.supportsDisableThinking) return
        applyDisableThinking(body, profile.baseUrl)
    }

    /**
     * 与 applyDisableThinking 对称 按模型能力主动开启思考。
     * supportsThinking=false 的模型（如 DeepSeek-V3 非思考版）不发参数，避免 API 400。
     */
    internal fun applyEnableThinking(
        body: JSONObject,
        profile: DesktopModelProfile,
        level: ThinkingLevel
    ) {
        if (!profile.supportsThinking) return
        applyEnableThinking(body, profile.baseUrl, level)
    }

    // 工具参数完整展示以保证审计链；美化解析，失败则原样返回。
    private fun prettyJson(raw: String): String = try {
        JSONObject(raw).toString(2)
    } catch (_: Exception) { raw }
}