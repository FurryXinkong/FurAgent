package net.xinkong.furagent.shared.events

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.ArrayDeque

/**
 * 统一完成事件总线（进程内）。
 *
 * 双端完成钩子只调用 [publish]；出站分发器、MCP 镜像、UI 各自订阅 [events]，
 * 保证「同一事件一次发布，多消费方消费」。eventId 去重防止双钩子重复推送。
 */
object AgentEventBus {
    private const val MAX_BUFFER = 256
    private val _events = MutableSharedFlow<AgentCompletionEvent>(
        replay = 32,
        extraBufferCapacity = MAX_BUFFER
    )
    val events: SharedFlow<AgentCompletionEvent> = _events.asSharedFlow()

    private val seen = ArrayDeque<String>()
    private val seenSet = HashSet<String>()

    /** 返回 true 表示事件被接受；重复 eventId 返回 false。 */
    @Synchronized
    fun publish(event: AgentCompletionEvent): Boolean {
        if (!seenSet.add(event.eventId)) return false
        seen.addLast(event.eventId)
        if (seen.size > MAX_BUFFER) {
            seenSet.remove(seen.removeFirst())
        }
        return _events.tryEmit(event)
    }

    /** 供 MCP / API 查询最近事件（含 replay 窗口）。 */
    fun recent(limit: Int = 30): List<AgentCompletionEvent> =
        _events.replayCache.takeLast(limit.coerceIn(1, 100))
}
