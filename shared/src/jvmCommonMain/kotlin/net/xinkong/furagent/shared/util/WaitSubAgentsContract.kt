package net.xinkong.furagent.shared.util

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * 「等待子代理完成」工具 wait_sub_agents 的共享契约与纯算法（双端唯一真相源）。
 *
 * 背景：此前 AI 派完子代理后只能靠 sleep 猜一个等待时长——猜短了结果还没好，
 * 猜长了白白浪费时间。本工具让 AI 一次性阻塞等到快照里的子代理全部结束（或超时），
 * 结束语义明确、可中断、绝不无限等待。
 *
 * 平台无关：两端只需提供「当前运行中的子代理 id 快照」回调 [runningIds]，
 * 算法本身在 shared 实现，可单测。
 */
object WaitSubAgentsContract {
    const val TOOL_NAME = "wait_sub_agents"
    const val DEFAULT_TIMEOUT_MS = 120_000L
    const val MAX_TIMEOUT_MS = 300_000L
    private const val POLL_INTERVAL_MS = 100L

    val DESCRIPTION: String =
        "Blocks until the selected sub-agents finish. Use this after dispatching sub-sessions instead of sleep or repeated sub_session polling. " +
        "Parameters: timeout_ms (milliseconds, default 120000, max 300000) and optional ids (comma-separated sub-session ids; omit to wait for all agents running at the moment of the call). " +
        "Returns immediately when nothing is running. On timeout it lists the still-running ids; fetch completed results with sub_session(op=result, id=)."

    fun parametersSchema(): String =
        """{"type":"object","properties":{"timeout_ms":{"type":"integer","description":"Timeout in milliseconds, default 120000, max 300000"},"ids":{"type":"string","description":"Optional comma-separated sub-session ids; omit to wait for all agents running at call time"}}}"""

    /**
     * 解析并夹紧超时值：非法/缺省 → 默认；超过上限 → 上限；下限 1000ms。
     * 抽成纯函数便于单测。
     */
    fun clampTimeout(rawMs: Long?): Long =
        when {
            rawMs == null || rawMs <= 0L -> DEFAULT_TIMEOUT_MS
            rawMs > MAX_TIMEOUT_MS -> MAX_TIMEOUT_MS
            rawMs < 1_000L -> 1_000L
            else -> rawMs
        }

    /** 解析 ids 参数：逗号分隔，去空白、去空项；空串返回空集（表示等全部）。 */
    fun parseIds(raw: String?): Set<String> =
        raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    /**
     * 等待结果。
     * @param finished 已在超时前全部完成的目标 id（快照里消失的）
     * @param stillRunning 超时后仍在运行的目标 id
     * @param timedOut 是否因超时返回（false=全部正常结束）
     */
    data class WaitResult(
        val finished: Set<String>,
        val stillRunning: Set<String>,
        val timedOut: Boolean
    ) {
        val allDone: Boolean get() = !timedOut && stillRunning.isEmpty()
    }

    /**
     * 纯挂起等待算法。用 withTimeoutOrNull 保证绝不无限阻塞；
     * 只等待调用瞬间快照里的目标 id，等待期间新派生的子代理不计入（避免被无限续期）。
     *
     * @param runningIds 返回当前运行中的子代理 id 集合（平台提供快照）
     * @param onlyIds 若非空，只等待这些 id；否则等待调用瞬间快照里的全部
     */
    suspend fun awaitAll(
        timeoutMs: Long,
        onlyIds: Set<String> = emptySet(),
        runningIds: () -> Set<String>
    ): WaitResult {
        val runningAtStart = runningIds()
        // 指定了 ids 时，这些 id 就是目标——即使已经跑完（不在快照里）也算目标，
        // 否则会得到"No sub-agent is running"而误导 AI 以为子代理没启动。
        val targets = onlyIds.ifEmpty { runningAtStart }
        if (targets.isEmpty()) {
            return WaitResult(emptySet(), emptySet(), timedOut = false)
        }
        // 调用瞬间就已不在运行快照里的指定 id：视为已完成，无需等待。
        val alreadyDone = targets - runningAtStart
        val pending = targets - alreadyDone
        if (pending.isEmpty()) {
            return WaitResult(finished = targets, stillRunning = emptySet(), timedOut = false)
        }

        val completed = withTimeoutOrNull(timeoutMs.milliseconds) {
            while (runningIds().any { it in pending }) {
                delay(POLL_INTERVAL_MS.milliseconds)
            }
            true
        }

        val still = if (completed == true) {
            emptySet()
        } else {
            runningIds().intersect(targets)
        }
        return WaitResult(
            finished = (targets - still) + alreadyDone,
            stillRunning = still,
            timedOut = completed != true
        )
    }

    /** Generate the tool result sent back to the model (English protocol). */
    fun resultText(result: WaitResult): String = when {
        result.finished.isEmpty() && result.stillRunning.isEmpty() && !result.timedOut ->
            "No sub-agent is running; no wait was needed."
        result.allDone ->
            "All ${result.finished.size} sub-agent(s) finished: ${result.finished.joinToString(", ")}. " +
            "Fetch each final result with sub_session(op=result, id=)."
        result.timedOut ->
            "Timed out waiting for sub-agents. Finished: ${result.finished.size}; still running: " +
            "${result.stillRunning.size} (${result.stillRunning.joinToString(", ")}). " +
            "Fetch finished results with sub_session(op=result, id=); call this tool again only if you still need the rest."
        else ->
            "Wait ended. Still running: ${result.stillRunning.joinToString(", ")}."
    }
}
