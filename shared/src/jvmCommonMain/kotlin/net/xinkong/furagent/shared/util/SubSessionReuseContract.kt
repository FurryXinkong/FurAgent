package net.xinkong.furagent.shared.util

/**
 * 子代理复用（session_id 续跑）的双端统一判定（纯函数，可单测）。
 *
 * 解决的问题：桌面端和手机端各自写了一遍「session_id 是否有效」的分支，
 * 结果一边找不到会话就明确报错，另一边静默新建了一个失忆的新 agent，
 * 主代理还以为自己追问成功了。判定逻辑只有一份，两端只负责执行。
 *
 * 这是纯函数：所有外部状态（会话是否存在、父会话 id、是否正在跑）
 * 都通过 lambda 注入，便于单测覆盖全部分支。
 */
object SubSessionReuseContract {

    const val REASON_NOT_FOUND = "sub-session not found"
    const val REASON_NOT_SUB_SESSION = "not a sub-session"
    const val REASON_RUNNING = "sub-session is still running"

    sealed interface Decision {
        /** session_id 为空：调用方新建一个子会话。 */
        data object CreateNew : Decision

        /** 合法续跑：带上这个子会话的全部历史继续。 */
        data class Reuse(val parentId: String) : Decision

        /** 非法续跑：reason 是机器可读原因，message() 生成给模型的回执。 */
        data class Reject(val reason: String) : Decision
    }

    /**
     * @param isRunning 同时承担原子占位职责：返回 true 表示已有别的调用方占住了这个 id。
     *                  调用方应在启动成功后释放占位，失败时同样释放。
     */
    fun decide(
        sessionId: String,
        exists: (String) -> Boolean,
        parentIdOf: (String) -> String?,
        isRunning: (String) -> Boolean
    ): Decision {
        if (sessionId.isBlank()) return Decision.CreateNew
        if (!exists(sessionId)) return Decision.Reject(REASON_NOT_FOUND)
        val parentId = parentIdOf(sessionId) ?: return Decision.Reject(REASON_NOT_SUB_SESSION)
        if (isRunning(sessionId)) return Decision.Reject(REASON_RUNNING)
        return Decision.Reuse(parentId)
    }

    /** Machine-readable, English protocol text sent back to the main agent. */
    fun message(reject: Decision.Reject, id: String): String = when (reject.reason) {
        REASON_NOT_FOUND ->
            "Sub-session $id not found. Call sub_session(op=list) for reusable ids, or omit session_id to start a new agent."
        REASON_NOT_SUB_SESSION ->
            "$id is a main conversation, not a sub-session. Omit session_id to start a new agent."
        REASON_RUNNING ->
            "Sub-session $id is still running. Call wait_sub_agents(ids=$id) first, then retry with session_id=$id."
        else -> "Cannot reuse sub-session $id: ${reject.reason}"
    }
}
