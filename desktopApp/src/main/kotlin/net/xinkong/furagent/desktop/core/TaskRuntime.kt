package net.xinkong.furagent.desktop.core

import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.system.DesktopLogger
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 工具运行状态（统一浮层承载）。
 *
 * 单一职责：所有工具（通用 / python / execute_command / 未来新增）都通过它上报状态。
 */
object TaskRuntime {

    data class RunningTask(
        val id: String,
        val toolName: String,
        val displayName: String,
        val startedAt: Long,
        val subtitle: String = "",
        val progress: Float? = null,
        val detail: String = "",
        val output: String = "",
        val running: Boolean = true,
        val exitCode: Int? = null,
        val finishedAt: Long = 0L,
        val timedOut: Boolean = false,
        val cancelled: Boolean = false,
        /**
         * 归属会话 id。用于 stopSession 精确取消，不再误杀其他并发会话。
         * 空串 = 不属于任何会话（如定时任务），不会被任何 cancelBySession 命中。
         */
        val sessionId: String = ""
    ) {
        val elapsedMs: Long
            get() = if (running) System.currentTimeMillis() - startedAt
            else (finishedAt - startedAt).coerceAtLeast(0L)
    }

    class TaskIdElement(val id: String) : AbstractCoroutineContextElement(TaskIdElement) {
        companion object Key : CoroutineContext.Key<TaskIdElement>
    }

    private const val KEEP_FINISHED_MS = 6_000L
    private const val MAX_OUTPUT_LEN = 80_000

    private val _tasks = MutableStateFlow<List<RunningTask>>(emptyList())
    val tasks: StateFlow<List<RunningTask>> = _tasks.asStateFlow()

    private val map = ConcurrentHashMap<String, RunningTask>()
    private val cancelCallbacks = ConcurrentHashMap<String, () -> Unit>()

    /**
     * 输出累积缓冲。
     *
     * 不用 `old.output + line` 直接拼：那样每次 append 都要复制整个字符串，
     * 接近 80KB 上限时整体退化成 O(n²)。用 StringBuilder 追加是摊还 O(1)，
     * 只在超过上限时一次性裁掉前半段。
     */
    private val outputBuilders = ConcurrentHashMap<String, StringBuilder>()

    suspend fun currentId(): String? =
        currentCoroutineContext()[TaskIdElement]?.id

    fun start(
        toolName: String,
        displayName: String,
        subtitle: String = "",
        sessionId: String = ""
    ): String {
        val id = UUID.randomUUID().toString().take(8)
        map[id] = RunningTask(
            id = id,
            toolName = toolName,
            displayName = displayName,
            startedAt = System.currentTimeMillis(),
            subtitle = subtitle.take(500),
            sessionId = sessionId
        )
        refresh()
        return id
    }

    /**
     * 便捷方法：启动任务 → 在 TaskIdElement 上下文里执行 block → 结束任务。
     *
     * 相当于：
     *   val id = start(...)
     *   try { withContext(TaskIdElement(id)) { block(id) } }
     *   finally { finish(id) }
     *
     * 让 DesktopTools.execute 里的样板代码变成一行。
     */
    suspend fun <T> withTask(
        toolName: String,
        displayName: String,
        subtitle: String = "",
        sessionId: String = "",
        block: suspend (taskId: String) -> T
    ): T {
        val id = start(toolName, displayName, subtitle, sessionId)
        return try {
            withContext(TaskIdElement(id)) {
                block(id)
            }
        } finally {
            finish(id)
        }
    }

    fun registerCancel(id: String, cancel: () -> Unit) {
        cancelCallbacks[id] = cancel
    }

    fun cancel(id: String) {
        val old = map[id] ?: return
        if (!old.running) return
        try {
            cancelCallbacks[id]?.invoke()
        } catch (e: Throwable) {
            DesktopLogger.error(
                "Task",
                "取消回调 $id 抛出异常：${e.describe}"
            )
        }
        map[id] = old.copy(
            running = false,
            cancelled = true,
            exitCode = -1,
            finishedAt = System.currentTimeMillis()
        )
        cancelCallbacks.remove(id)
        refresh()
    }

    /**
     * 按会话精确取消：只杀属于该会话的正在运行工具，不影响其他并发会话。
     *
     * sessionId 为空的降级：
     *   - 桌面端 stopSession 传具体 sessionId
     *   - 定时任务的工具显式传 ""（不属于任何会话，不会被这里命中）
     *   - 空串调用只匹配 sessionId == "" 的 task，不跨会话误杀
     */
    fun cancelBySession(sessionId: String) {
        map.values
            .filter { it.running && it.sessionId == sessionId }
            .forEach { cancel(it.id) }
    }

    fun updateProgress(id: String, progress: Float?, detail: String) {
        val old = map[id] ?: return
        if (!old.running) return
        map[id] = old.copy(
            progress = progress?.coerceIn(0f, 1f),
            detail = detail.take(300)
        )
        refresh()
    }

    fun appendDetail(id: String, line: String) {
        val old = map[id] ?: return
        if (!old.running) return
        map[id] = old.copy(detail = line.take(300))
        refresh()
    }

    fun appendOutput(id: String, line: String) {
        val old = map[id] ?: return
        if (!old.running) return
        val sb = outputBuilders.getOrPut(id) { StringBuilder(old.output) }
        sb.append(line).append('\n')
        // 超过上限时裁掉前半段，保留后半段（摊还成本：每写 80KB 才裁一次）
        if (sb.length > MAX_OUTPUT_LEN) {
            sb.delete(0, sb.length - MAX_OUTPUT_LEN)
        }
        map[id] = old.copy(
            output = sb.toString(),
            detail = line.take(300)
        )
        refresh()
    }

    fun finish(id: String) {
        val old = map[id] ?: return
        if (!old.running) return
        finishWithCode(id, 0, false)
    }

    fun finishWithCode(id: String, exitCode: Int, timedOut: Boolean) {
        val old = map[id] ?: return
        if (!old.running) return
        map[id] = old.copy(
            running = false,
            exitCode = exitCode,
            timedOut = timedOut,
            finishedAt = System.currentTimeMillis()
        )
        cancelCallbacks.remove(id)
        refresh()
    }

    fun remove(id: String) {
        map.remove(id)
        cancelCallbacks.remove(id)
        outputBuilders.remove(id)
        refresh()
    }

    /**
     * 当前会话最新启动的运行任务；没有则退回全局最新运行任务。
     * 主窗口浮条与悬浮状态窗都用它挑任务，避免各自选到不同实例，
     * 出现「同一个 Python 一个显示 3:54、一个显示 2:49」的假矛盾。
     */
    fun primaryFor(sessionId: String?): RunningTask? {
        val running = _tasks.value.filter { it.running }
        if (running.isEmpty()) return null
        if (!sessionId.isNullOrBlank()) {
            running.lastOrNull { it.sessionId == sessionId }?.let { return it }
        }
        return running.lastOrNull()
    }

    fun clear() {
        map.clear()
        cancelCallbacks.clear()
        outputBuilders.clear()
        refresh()
    }

    fun tickCleanup() {
        refresh()
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        val stale = map.values.filter {
            !it.running && now - it.finishedAt > KEEP_FINISHED_MS
        }.map { it.id }
        stale.forEach {
            map.remove(it)
            outputBuilders.remove(it)
        }
        _tasks.value = map.values.sortedBy { it.startedAt }
    }
}