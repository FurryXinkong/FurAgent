package net.xinkong.furagent.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 上下文回溯（可观测性）。
 *
 * 与 [ContextUsage] 的分工：
 *   - ContextUsage 回答「这一轮占了多少上下文预算」（五个分段的估算 token）。
 *   - ContextTrace 回答「这一轮到底往请求里塞了什么、丢了什么、用了哪些工具、
 *     服务端实际报了多少 token」。
 *
 * 之前只有前者，用户看到 60% 却完全不知道是哪来的；压缩丢了什么也查不到。
 * 现在把「注入了哪些段 / 估算 token / 工具选择 / 压缩丢弃 / API 真实用量」
 * 做成一条可回溯记录，双端共用同一个面板展示。
 *
 * 纯 Kotlin（commonMain）：不读文件、不取系统时间，全部由 Agent 埋点时传入。
 */

/** 服务端返回的真实 token 用量（source=api）或本地估算（source=estimate）。 */
data class ApiTokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    /** openai / anthropic / estimate */
    val source: String = "estimate",
    /** 是否来自 API 响应的 usage 字段（true 表示不是估算） */
    val real: Boolean = false
)

/** 本轮注入的一段上下文。 */
data class ContextTraceEntry(
    val label: String,
    /** system / messages / tools / memory / diary / kb / digest / dropped */
    val category: String,
    val chars: Int,
    val tokens: Int,
    /** 前若干字符，面板里点开能看到「到底注入了什么」 */
    val preview: String = ""
)

/** 一次压缩的完整记录：压了什么、省了多少、正文是什么。 */
data class CompactionRecord(
    /** 压缩摘要正文（可展开查看，确认关键事实没被压丢） */
    val summary: String = "",
    val savedChars: Int = 0,
    /** tool_process（一轮内的工具过程）/ conversation（整段旧对话） */
    val source: String = "",
    /** budget（预算主动触发）/ truncation（轮次截断）/ manual（用户点立即压缩） */
    val trigger: String = "",
    val atMillis: Long = 0L
) {
    val sourceLabel: String
        get() = when (source) {
            "tool_process" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_compaction_tool_process")
            "conversation" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_compaction_conversation")
            else -> source.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.context") }
        }

    val triggerLabel: String
        get() = when (trigger) {
            "budget" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_trigger_budget")
            "truncation" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_trigger_truncation")
            "manual" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_trigger_manual")
            else -> trigger.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_trigger_auto") }
        }
}

data class ContextTrace(
    val sessionId: String = "",
    val atMillis: Long = 0L,
    val loopIndex: Int = 0,
    val entries: List<ContextTraceEntry> = emptyList(),
    /** 本轮通过 tool_search / tool_load 加载、出现在 tools 数组里的工具名 */
    val loadedTools: List<String> = emptyList(),
    /** 被压缩 / 轮次截断丢弃的内容摘要 */
    val dropped: List<String> = emptyList(),
    /** 最近一次压缩的完整记录（正文可展开） */
    val compaction: CompactionRecord? = null,
    /** 请求前的本地估算 */
    val estimated: ApiTokenUsage = ApiTokenUsage(),
    /** 服务端 usage（没有就 null，面板显示估算回退） */
    val apiUsage: ApiTokenUsage? = null,
    val cumulativePromptTokens: Long = 0L,
    val cumulativeCompletionTokens: Long = 0L,
    val apiCallCount: Int = 0
) {
    val totalTracedTokens: Int get() = entries.sumOf { it.tokens }
    val hasRealUsage: Boolean get() = apiUsage?.real == true
}

/**
 * 全局回溯总线：Agent 每轮 report 一次，收到 API usage 后 noteApiUsage 补一次，
 * UI 订阅 state。累计值跨轮保留（不随 report 清零）。
 */
object ContextTraceStore {
    private val _state = MutableStateFlow(ContextTrace())
    val state: StateFlow<ContextTrace> = _state.asStateFlow()

    private var cumPrompt = 0L
    private var cumCompletion = 0L
    private var apiCalls = 0

    fun current(): ContextTrace = _state.value

    /**
     * 每轮请求前调用。累计值由 store 回填，避免 Agent 侧重复记账。
     *
     * 会话切换时自动清零累计：双端传入的 sessionId 在同一会话内稳定，
     * 换了会话就从头统计，否则「会话累计」会把上个会话的开销一直带过来。
     */
    fun report(trace: ContextTrace) {
        val prev = _state.value
        if (prev.sessionId.isNotBlank() && trace.sessionId.isNotBlank() &&
            prev.sessionId != trace.sessionId
        ) {
            cumPrompt = 0L
            cumCompletion = 0L
            apiCalls = 0
        }
        _state.value = trace.copy(
            // 压缩记录由 noteCompaction 单独维护：report 每轮都会重写整个 trace，
            // 若这里不保留，面板上的「压缩摘要」会在下一次 report 时凭空消失。
            compaction = trace.compaction ?: prev.compaction,
            cumulativePromptTokens = cumPrompt,
            cumulativeCompletionTokens = cumCompletion,
            apiCallCount = apiCalls
        )
    }

    /**
     * 记录一次压缩。双端 Agent 在压缩完成后调用。
     *
     * 与 [ContextUsageStore.noteCompaction] 的分工：那个只记「省了多少字符」给胶囊用，
     * 这里记完整正文，供面板展开查看。
     */
    fun noteCompaction(record: CompactionRecord) {
        val prev = _state.value
        _state.value = prev.copy(compaction = record)
    }

    /**
     * 收到服务端 usage 时调用：累加真实 token，并把本轮记录从「估算」升级成「真实」。
     * 返回 (累计 prompt, 累计 completion)。
     */
    fun noteApiUsage(
        sessionId: String,
        prompt: Int,
        completion: Int,
        source: String
    ): Pair<Long, Long> {
        if (prompt <= 0 && completion <= 0) return cumPrompt to cumCompletion
        cumPrompt += prompt.coerceAtLeast(0).toLong()
        cumCompletion += completion.coerceAtLeast(0).toLong()
        apiCalls++
        val prev = _state.value
        _state.value = prev.copy(
            sessionId = sessionId.ifBlank { prev.sessionId },
            apiUsage = ApiTokenUsage(
                promptTokens = prompt.coerceAtLeast(0),
                completionTokens = completion.coerceAtLeast(0),
                totalTokens = prompt.coerceAtLeast(0) + completion.coerceAtLeast(0),
                source = source,
                real = true
            ),
            cumulativePromptTokens = cumPrompt,
            cumulativeCompletionTokens = cumCompletion,
            apiCallCount = apiCalls
        )
        return cumPrompt to cumCompletion
    }

    /** 新会话开始：累计清零，避免把上个会话的开销算进来。 */
    fun resetSession() {
        cumPrompt = 0L
        cumCompletion = 0L
        apiCalls = 0
        _state.value = ContextTrace()
    }
}
