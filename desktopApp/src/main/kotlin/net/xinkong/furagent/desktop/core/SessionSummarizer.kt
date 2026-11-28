package net.xinkong.furagent.desktop.core

import net.xinkong.furagent.shared.memory.SessionSummarySignals.MAX_PATHS_CHARS
import net.xinkong.furagent.shared.util.SummaryStateStore
import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.data.Session
import net.xinkong.furagent.shared.util.AnthropicCompat
import net.xinkong.furagent.shared.util.ApiProtocol
import net.xinkong.furagent.shared.util.DateFormats
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 会话摘要器。
 *
 * 目标：把"历史会话在聊什么"压成一句 20-30 字的标签，存进长期记忆，
 * 让新会话的模型知道"用户之前聊过什么"。
 *
 * 设计（混合方案）：
 *   1. 本地信号提取（零成本守门员）：
 *      - 工具名（tool_call 首行）
 *      - 修改的文件路径
 *      - 执行的命令
 *      - 中文 2-4 字 n-gram 词频（过滤停用词）
 *   2. 信号太弱 → 跳过，不调 LLM
 *   3. 信号够强 → 调"摘要模型"生成一句标签
 *      - 成功 → 存长期记忆（带 sessionId，幂等覆盖）
 *      - 失败 → 跳过，不存
 *
 * 触发：每次 App 启动时异步跑一次（不阻塞 UI）。
 * 脏标记：每个会话根据 session_summary_state.json 里记录的
 *         updatedAt / messageCount 判断是否变化；未变则跳过。
 *         效果上等价于"增量扫描"——只有新消息的会话才会重新摘要，
 *         老会话原样保留，不浪费 LLM 调用。
 */
object SessionSummarizer {


    private const val TAG = "Summary"

    /** 摘要模型单次请求超时（秒） */
    private const val TIMEOUT_SECONDS = 30L

    /** 会话太短（消息数少于此）不值得摘要 */
    private const val MIN_MESSAGES = 6

    /** 本地信号太弱（有效词数少于此）就跳过 */
    private const val MIN_SIGNAL_WORDS = 3

    /** 涉及文件压缩后的总字符上限（防止路径吃掉太多 token） */

    /** 每次最多处理多少个会话（防止首次运行卡太久） */
    private const val MAX_SESSIONS_PER_RUN = 20

    /** 摘要标签前缀，用于识别"这是会话摘要" */
    private const val SUMMARY_PREFIX = "[会话摘要]"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    // 脏标记状态（记录每个会话上次摘要时的 updatedAt / messageCount）

    private fun stateStore() = SummaryStateStore(
        File(DesktopPaths.stateDir(), "session_summary_state.json")
    ) { msg -> DesktopLogger.warn(TAG, msg) }

    // 入口：启动时异步跑一次

    /**
     * App 启动时调用。内部异步，不阻塞调用方。
     * 若未配置摘要模型，直接返回。
     * 通过脏标记过滤，只有新消息的会话才会重新摘要。
     */
    suspend fun runOnStartup(settings: DesktopSettings) {
        val profileId = settings.summaryProfileId
        if (profileId.isBlank()) {
            DesktopLogger.info(TAG, "未配置摘要模型，跳过会话摘要")
            return
        }
        val profile = settings.profiles.firstOrNull { it.id == profileId }
        if (profile == null) {
            DesktopLogger.warn(TAG, "摘要模型 $profileId 不存在，跳过")
            return
        }

        withContext(Dispatchers.IO) {
            try {
                val sessions = DesktopSessionStore.list()
                if (sessions.isEmpty()) return@withContext

                val state = stateStore().load()
                var processed = 0
                var summarized = 0

                // 脆弱解构清理 显式字段访问，不依赖 SessionMeta 字段位置顺序。
                for ((id, _, _, updatedAt, messageCount) in sessions) {
                    if (processed >= MAX_SESSIONS_PER_RUN) break
                    // 脏标记：没变化就跳过
                    val prev = state[id]
                    if (prev != null && prev[0] == updatedAt && prev[1] == messageCount.toLong()) {
                        continue
                    }
                    processed++

                    val session = DesktopSessionStore.load(id) ?: continue
                    val result = summarizeOne(session, settings, profile)
                    if (result != null) {
                        summarized++
                        // 幂等覆盖：先删同 sessionId 的旧摘要，再存新的
                        MemoryStore.removeBySessionId(id)
                        MemoryStore.addSessionSummary(id, result.first, result.second)
                    }
                    // 无论成功与否都记脏标记，避免反复重试同一个失败会话
                    state[id] = longArrayOf(updatedAt, messageCount.toLong())
                }

                stateStore().save(state)
                DesktopLogger.info(TAG, "会话摘要完成：处理 $processed 个，成功 $summarized 个")
            } catch (e: Exception) {
                DesktopLogger.error(TAG, "会话摘要异常：${e.describe}")
            }
        }
    }

    /**
     * 会话删除后，摘要本体由 DesktopSessionStore.delete 级联清掉，
     * 但 session_summary_state.json 里的脏标记会变成孤儿键（永久累积、无限增长）。
     * 删除会话 / 清空会话后调用本方法，把已不存在会话的标记清掉。
     */
    fun pruneState() {
        try {
            val alive = DesktopSessionStore.list().map { it.id }.toHashSet()
            val state = stateStore().load()
            if (state.isEmpty()) return
            val before = state.size
            state.keys.retainAll(alive)
            if (state.size != before) {
                stateStore().save(state)
                DesktopLogger.info(TAG, "清理孤儿摘要状态 ${before - state.size} 条")
            }
        } catch (e: Exception) {
            DesktopLogger.warn(TAG, "清理摘要状态失败：${e.message}")
        }
    }

    // 单个会话摘要

    private fun summarizeOne(
        session: Session,
        settings: DesktopSettings,
        profile: DesktopModelProfile
    ): Pair<String, String>? {
        if (session.messages.size < MIN_MESSAGES) {
            DesktopLogger.debug(TAG, "会话 ${session.id} 消息太少（${session.messages.size} < $MIN_MESSAGES），跳过")
            return null
        }

        val messages = session.messages.map {
            net.xinkong.furagent.shared.memory.SessionMessageFacts.Message(it.role, it.type, it.content)
        }
        var signals = net.xinkong.furagent.shared.memory.SessionSummarySignals.extractSignals(messages)
        // 守门员：看总信号量（工具 + 路径 + 命令 + 高频词），不是只看中文词。
        // 纯代码调试会话可能没有中文正文，但工具/路径很丰富，恰恰最该摘要。
        // 旧实现漏算 commands：纯命令会话（execute_command 跑多次）会被跳过。
        val signalCount = signals.tools.size + signals.paths.size +
                signals.commands.size + signals.words.size
        if (signalCount < MIN_SIGNAL_WORDS) {
            DesktopLogger.debug(TAG, "会话 ${session.id} 信号太弱（$signalCount 项），跳过")
            return null
        }

        // 摘要模型必须看到会话里的真实结论句；只有词频统计会逼出模板套话。
        val facts = net.xinkong.furagent.shared.memory.SessionSummarySignals.extractFacts(messages)
        signals = signals.copy(facts = facts)
        val prompt = net.xinkong.furagent.shared.memory.SessionSummarySignals.buildSummaryPrompt(signals)
        DesktopLogger.debug(TAG, "会话 ${session.id} 信号：工具=${signals.tools} 路径=${signals.paths.take(3)} 词=${signals.words}")
        val raw = callSummaryModel(settings, profile, prompt) ?: return null
        val label = raw.trim().replace("\n", " ").take(130)
        if (label.isBlank()) return null
        // R2：推测型摘要不落盘为事实记忆——先守门，再存储。
        val verdict = net.xinkong.furagent.shared.memory.SummaryGuard.check(label)
        if (!verdict.accepted) {
            DesktopLogger.warn(TAG, "会话 ${session.id} 摘要被质量门控拒绝：${verdict.reason}｜$label")
            return null
        }
        DesktopLogger.info(TAG, "会话 ${session.id} 摘要结果：$label")

        val date = DateFormats.formatDate(session.updatedAt)
        val content = "$SUMMARY_PREFIX[$date] $label"
        // 构造摘要详情 JSON，供 UI 展示“摘要怎么来的”
        val detail = try {
            JSONObject().apply {
                put("tools", JSONArray(signals.tools))
                put("paths", JSONArray(signals.paths))
                put("commands", JSONArray(signals.commands))
                put("words", JSONArray(signals.words))
                put("facts", JSONArray(signals.facts))
                put("prompt", prompt)
                put("raw", raw.trim())
                put("messageCount", session.messages.size)
            }.toString()
        } catch (_: Exception) { "" }
        return content to detail
    }

    // 本地信号提取

    // 调用摘要模型（非流式）

    private fun callSummaryModel(
        settings: DesktopSettings,
        profile: DesktopModelProfile,
        prompt: String
    ): String? {
        // 用 ApiKeyResolver 取 Key（支持 env / 配置文件 / profile 三种来源）
        val keyResult = ApiKeyResolver.resolve(settings, profile)
        if (keyResult !is ApiKeyResolver.Result.Found) {
            DesktopLogger.warn(TAG, "摘要模型无法获取 API Key，跳过")
            return null
        }
        val apiKey = keyResult.key
        return try {
            val isAnthropic =
                ApiProtocol.normalize(profile.protocol) == ApiProtocol.ANTHROPIC

            val body = if (isAnthropic) {
                // Anthropic Messages 协议：system 在顶层、消息结构不同，
                // 由 AnthropicCompat 统一转换。旧实现直接发 OpenAI 格式，
                // 配 Anthropic 端点时必然 400，摘要功能静默失效。
                AnthropicCompat.buildRequestBody(
                    model = profile.model,
                    openAiMessages = JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", prompt)
                        })
                    },
                    openAiTools = JSONArray(),
                    temperature = 1.0,
                    maxTokens = 2000,
                    stream = false
                )
            } else {
                JSONObject().apply {
                    put("model", profile.model)
                    put("messages", JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", prompt)
                        })
                    })
                    put("temperature", 1.0)
                    put("stream", false)
                    // 推理模型会先输出 reasoning_content，max_tokens 太小会被思考吃光
                    put("max_tokens", 2000)
                }
            }
            // 按模型能力强制关闭思考（复用 DesktopAgent 的逻辑）
            // Anthropic 协议不支持这些字段，跳过
            if (!isAnthropic) {
                DesktopAgent.applyDisableThinking(body, profile)
            }

            val requestBuilder = Request.Builder()
                .url(profile.baseUrl)
                .addHeader("Content-Type", "application/json")
            if (isAnthropic) {
                // Anthropic 用 x-api-key，不是 Bearer
                requestBuilder.addHeader("x-api-key", apiKey)
                requestBuilder.addHeader("anthropic-version", AnthropicCompat.API_VERSION)
            } else {
                requestBuilder.addHeader("Authorization", "Bearer $apiKey")
            }
            val request = requestBuilder
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val resp = httpClient.newCall(request).execute()
            resp.use {
                if (!it.isSuccessful) {
                    DesktopLogger.warn(TAG, "摘要模型返回 ${it.code}，跳过")
                    return null
                }
                val text = it.body.string()
                if (isAnthropic) {
                    // Anthropic 非流式：content 是 block 数组，取所有 text 块拼接
                    val (content, _) = AnthropicCompat.parseNonStreamResponse(text)
                    DesktopLogger.debug(TAG, "摘要模型（Anthropic）返回：${content.length}字")
                    return content.takeIf { c -> c.isNotBlank() }
                }
                val o = JSONObject(text)
                val choice = o.optJSONArray("choices")?.optJSONObject(0)
                val msg = choice?.optJSONObject("message")
                val content = msg?.optString("content", "").orEmpty()
                // 推理模型（如 deepseek-v4.1-flash）正文在 content，
                // 若为空则回退 reasoning_content（思考过程，质量差但聊胜于无）
                val reasoning = msg?.optString("reasoning_content", "").orEmpty()
                val finish = choice?.optString("finish_reason", "")
                DesktopLogger.debug(
                    TAG,
                    "摘要模型返回：finish=$finish content=${content.length}字 reasoning=${reasoning.length}字"
                )
                val picked = content.ifBlank { reasoning }
                picked.takeIf { c -> c.isNotBlank() }
            }
        } catch (e: Exception) {
            DesktopLogger.warn(TAG, "摘要模型调用失败：${e.describe}")
            null
        }
    }
}
