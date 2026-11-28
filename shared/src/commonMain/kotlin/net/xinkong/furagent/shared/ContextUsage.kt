package net.xinkong.furagent.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 上下文用量快照。
 *
 * 与消息列表底部的「累计开销」不同，这里统计的是**当前这一轮请求会占用多少上下文**
 * （系统提示词 + 工具定义 + 历史消息），并按 WorkBuddy 的五类口径拆分，
 * 供输入区右下角的「上下文用量」面板展示。
 *
 * 纯 Kotlin，commonMain 可用，不依赖平台 API。
 */
data class ContextUsage(
    val systemTokens: Int = 0,
    val toolsTokens: Int = 0,
    val messagesTokens: Int = 0,
    val connectorTokens: Int = 0,
    val skillTokens: Int = 0,
    /** 预算上限，单位千 token；<=0 表示不限，展示时退回默认窗口。 */
    val budgetK: Int = 100,
    val sessionId: String = ""
) {
    val used: Int get() = systemTokens + toolsTokens + messagesTokens + connectorTokens + skillTokens
    val budget: Int get() = if (budgetK > 0) budgetK * 1000 else DEFAULT_WINDOW
    val ratio: Float get() = (used.toFloat() / budget.coerceAtLeast(1)).coerceIn(0f, 1f)

    /** 某一类占「预算上限」的比例，用于明细右侧的百分比。 */
    fun windowPercent(part: Int): Float =
        (part.toFloat() / budget.coerceAtLeast(1)).coerceIn(0f, 1f)

    companion object {
        /**
         * 用量档位：面板文字与右下角小胶囊共用这一份判定。
         *
         * 旧实现有三份 when：这里的 level 属性（没人调用）、面板内重写一份、
         * 胶囊再写死 0.85/0.65。用户把压缩阈值调到 50% 时，面板标「即将压缩」
         * 但胶囊仍按 85% 才变红——同一个数字两种颜色。这里收口成单一函数，
         * 由调用方传入当前设定的阈值（0..1）。
         */
        fun levelKey(ratio: Float, compactRatio: Float): String = when {
            ratio >= compactRatio.coerceIn(CompactionPolicy.MIN_RATIO, CompactionPolicy.MAX_RATIO) ->
                "ui.ctx_level_near_compaction"
            ratio < 0.35f -> "ui.ctx_level_ample"
            ratio < 0.65f -> "ui.ctx_level_moderate"
            else -> "ui.ctx_level_high"
        }

        /** 未设置预算时用于展示的默认上下文窗口（128K）。 */
        const val DEFAULT_WINDOW: Int = 128_000
    }
}

/**
 * 全局用量总线：Agent 每轮上报，UI 订阅；压缩由端侧注册的执行器完成。
 *
 * P2 #3：用量按会话隔离。每个会话保留自己最后一次上报的快照，
 * 切换会话时立即恢复到该会话的快照（没有则清零），避免展示别的会话的百分比；
 * 旧会话的异步 report 也不会覆盖当前会话的数字。
 */
object ContextUsageStore {
    private val _state = MutableStateFlow(ContextUsage())
    val state: StateFlow<ContextUsage> = _state.asStateFlow()

    /** 当前界面对应的会话；report 只在该会话匹配时更新可见状态。 */
    private val _activeSessionId = MutableStateFlow("")

    /** 每个会话最近一次用量快照（内存中，切回会话即可恢复）。 */
    private val _bySession = MutableStateFlow<Map<String, ContextUsage>>(emptyMap())

    /**
     * 用户在面板上手动设定的预算（全局设置，非按会话）。
     *
     * 为什么单独记：Agent 每轮循环都会 report 一次用量，而它手里的 settings 是
     * runTurn 启动时捕获的快照。用户拖动滑块只更新了当前设置、改不到那个旧快照，
     * 于是下一轮 report 就把新预算覆盖回旧值——表现为「滑块拉多高都会弹回去」。
     * 这里记住用户设定，report 时强制盖回去，彻底和 Agent 的旧快照解耦。
     * null = 用户没动过，完全信任 report 带来的 settings 值。
     */
    private var userBudgetK: Int? = null

    /**
     * 进程重启恢复：用量快照与用户预算原先都只在内存里，重启即归零，
     * 压缩决策因此拿不到上次比值，请求视图退回全量历史——表现为
     * 「上下文缓存炸了」。实现由端侧注入，commonMain 不碰平台 API。
     */
    private var persistence: ContextStatePersistence? = null

    fun initPersistence(p: ContextStatePersistence?) {
        persistence = p
        val saved = p?.loadUsage() ?: return
        _bySession.value = saved.bySession
        userBudgetK = saved.userBudgetK
        val sid = saved.activeSessionId
        if (sid.isNotBlank()) {
            _activeSessionId.value = sid
            _state.value = saved.bySession[sid] ?: ContextUsage(sessionId = sid)
        }
    }

    /**
     * 立即压缩的加载状态。点「立即压缩」到压缩完成之间为 true，
     * 面板据此显示 loading 并禁用重复点击——不再靠一个 3 秒消失的 Toast 糊弄用户。
     */
    private val _compacting = MutableStateFlow(false)
    val compacting: StateFlow<Boolean> = _compacting.asStateFlow()

    /**
     * 压缩执行器，由双端在持有 history/settings/持久化能力的界面注册。
     * commonMain 不碰平台 API，只存一个挂起回调；真正的 split + 调模型 + 写回由端侧完成。
     */
    private var compactExecutor: (suspend () -> Boolean)? = null
    fun registerCompactExecutor(executor: suspend () -> Boolean) { compactExecutor = executor }

    /**
     * 用户点「立即压缩」：当场执行压缩（含一次模型调用），全程带 loading 状态。
     * @return true 表示成功产出摘要并写入历史。
     */
    private val compactScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 用户点「立即压缩」的入口：当场在后台跑压缩，UI 通过 [compacting] 显示 loading。 */
    fun startCompact() {
        if (_compacting.value) return
        val executor = compactExecutor ?: return
        _compacting.value = true
        compactScope.launch {
            try { executor() } finally { _compacting.value = false }
        }
    }

    /**
     * 把任意一次压缩（自动压缩 / 手动压缩）包进 loading 状态，
     * 消息流据此显示灰色「正在压缩上下文…」胶囊。嵌套调用不会提前清状态。
     */
    suspend fun <T> withCompacting(block: suspend () -> T): T {
        val outer = _compacting.value
        if (!outer) _compacting.value = true
        return try {
            block()
        } finally {
            if (!outer) _compacting.value = false
        }
    }

    /**
     * 面板滑块拖动时调用：立即更新显示，并记住用户设定，
     * 使后续 Agent 每轮 report 都不会把它覆盖回旧 settings 快照里的值。
     */
    fun setBudgetK(k: Int) {
        userBudgetK = k
        _state.update { it.copy(budgetK = k) }
        val sid = _activeSessionId.value
        if (sid.isNotBlank()) {
            _bySession.update { map -> map + (sid to (map[sid] ?: ContextUsage(sessionId = sid)).copy(budgetK = k)) }
        }
        persistUsage()
    }

    fun report(usage: ContextUsage) {
        // 上报未带 sessionId 时归到当前会话，防止空 id 把缓存拼成多个桶。
        val sid = usage.sessionId.ifBlank { _activeSessionId.value }
        val normalized = if (sid == usage.sessionId) usage else usage.copy(sessionId = sid)
        // 用户手动设过预算就强制盖回去，不受 Agent 旧 settings 快照影响。
        val withBudget = userBudgetK?.let { normalized.copy(budgetK = it) } ?: normalized
        _bySession.update { it + (sid to withBudget) }
        if (_activeSessionId.value.isBlank()) _activeSessionId.value = sid
        // 旧会话的迟到上报只进自己的缓存，不覆盖当前界面。
        if (sid == _activeSessionId.value) _state.value = withBudget
        persistUsage()
    }

    /**
     * 切换会话时调用：立刻把用量切换到该会话自己的快照，没有上报过则清零。
     * 这样切到老会话也能立刻看到它真实的历史用量，而不是 0% 或上一个会话的数字。
     */
    fun resetForSession(sessionId: String) {
        _activeSessionId.value = sessionId
        _state.value = _bySession.value[sessionId] ?: ContextUsage(sessionId = sessionId)
        persistUsage()
    }

    fun current(): ContextUsage = _state.value

    private fun persistUsage() {
        persistence?.saveUsage(
            UsagePersisted(
                bySession = _bySession.value,
                activeSessionId = _activeSessionId.value,
                userBudgetK = userBudgetK
            )
        )
    }
}

/** 用量持久化载荷：只存跨进程需要恢复的事实，不存瞬时 loading 状态。 */
data class UsagePersisted(
    val bySession: Map<String, ContextUsage> = emptyMap(),
    val activeSessionId: String = "",
    val userBudgetK: Int? = null
)

/**
 * 用量与回溯的磁盘钩子。实现位于 jvmCommonMain（可写文件），
 * 双端启动时调用一次 ContextStateJvm.init(dir) 完成接线。
 */
interface ContextStatePersistence {
    fun loadUsage(): UsagePersisted
    fun saveUsage(snapshot: UsagePersisted)
    fun loadTrace(): TracePersisted
    fun saveTrace(snapshot: TracePersisted)
}

/** 把 token 数格式化成 320.1K / 1.2M。 */
fun formatTokenCount(n: Int): String {
    if (n < 1000) return n.toString()
    val k = n / 1000.0
    if (k < 1000.0) return "${(kotlin.math.round(k * 10) / 10.0)}K"
    return "${(kotlin.math.round(k / 100.0) / 10.0)}M"
}

/** 百分比字符串，保留一位小数。 */
fun formatPercent(ratio: Float): String {
    val p = (ratio * 1000).toInt() / 10.0
    return "$p%"
}
