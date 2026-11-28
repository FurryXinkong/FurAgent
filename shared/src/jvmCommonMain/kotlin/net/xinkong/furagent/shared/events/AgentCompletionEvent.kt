package net.xinkong.furagent.shared.events

import org.json.JSONObject

/**
 * FurAgent 统一完成事件（领域事件）。
 *
 * 设计要点：
 *  - 一次 Agent 轮次 = 一个事件，eventId 由 sessionId + turnId + type 组成，天然幂等。
 *  - 双端共用同一模型：桌面 Main.kt / 手机 AgentRunner.kt 在会话结束时发布。
 *  - 结果正文只放最后一条 assistant 文本，避免把整个历史推给外部。
 *
 * 协议语言保持英文（见项目约定：给 AI 的协议一律英文）；本类注释中文仅给开发者。
 */
data class AgentCompletionEvent(
    val eventId: String,
    val type: String,
    val sessionId: String,
    val status: String,
    val finalText: String,
    val turnId: String = "",
    val error: String = "",
    val toolCount: Int = 0,
    val startedAt: Long = 0L,
    val finishedAt: Long = System.currentTimeMillis(),
    val platform: String = "desktop",
    val metadata: JSONObject = JSONObject()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("event_id", eventId)
        put("type", type)
        put("session_id", sessionId)
        put("turn_id", turnId)
        put("status", status)
        put("final_text", finalText)
        put("error", error)
        put("tool_count", toolCount)
        put("started_at", startedAt)
        put("finished_at", finishedAt)
        put("platform", platform)
        put("metadata", metadata)
    }

    companion object {
        const val TYPE_COMPLETED = "task.completed"
        const val TYPE_FAILED = "task.failed"
        const val TYPE_CANCELLED = "task.cancelled"

        /** turnId 用轮次序号，taskSessionId + token 保证同一会话多轮不互相覆盖。 */
        fun make(
            sessionId: String,
            turnId: String,
            status: String,
            finalText: String,
            error: String = "",
            toolCount: Int = 0,
            startedAt: Long = 0L,
            platform: String = "desktop",
            metadata: JSONObject = JSONObject()
        ): AgentCompletionEvent {
            val type = when (status) {
                STATUS_FAILED -> TYPE_FAILED
                STATUS_CANCELLED -> TYPE_CANCELLED
                else -> TYPE_COMPLETED
            }
            return AgentCompletionEvent(
                eventId = "$sessionId|$turnId|$type",
                type = type,
                sessionId = sessionId,
                turnId = turnId,
                status = status,
                finalText = finalText,
                error = error,
                toolCount = toolCount,
                startedAt = startedAt,
                platform = platform,
                metadata = metadata
            )
        }

        const val STATUS_SUCCESS = "success"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"

        fun fromJson(o: JSONObject): AgentCompletionEvent? = try {
            AgentCompletionEvent(
                eventId = o.optString("event_id", ""),
                type = o.optString("type", TYPE_COMPLETED),
                sessionId = o.optString("session_id", ""),
                turnId = o.optString("turn_id", ""),
                status = o.optString("status", STATUS_SUCCESS),
                finalText = o.optString("final_text", ""),
                error = o.optString("error", ""),
                toolCount = o.optInt("tool_count", 0),
                startedAt = o.optLong("started_at", 0L),
                finishedAt = o.optLong("finished_at", 0L),
                platform = o.optString("platform", "desktop"),
                metadata = o.optJSONObject("metadata") ?: JSONObject()
            ).takeIf { it.eventId.isNotBlank() }
        } catch (_: Throwable) { null }
    }
}
