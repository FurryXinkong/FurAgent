package net.xinkong.furagent.desktop.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 后台 / MCP 操作改数据后，通知主 UI 与各页面即时刷新的事件总线。
 *
 * 为什么需要：MCP Server 跑在 HttpServer worker 线程，直接改文件（会话/设置/记忆等）
 * 后 Compose 的 state 不会自动更新——用户会看到"MCP 明明改了，客户端却毫无反应"。
 * 参照 TaskScheduler.agentResults / HotkeyBus 的 tryEmit 模式：
 * emit 非挂起、线程安全，可在任意线程调用。
 */
object UiRefreshBus {
    sealed interface RefreshEvent {
        /** 会话变更：刷新侧栏列表；sessionId 非空且等于当前会话时重读消息 */
        data class Sessions(val sessionId: String? = null) : RefreshEvent
        /** 设置变更：重读 settings 并更新 Compose state */
        data object Settings : RefreshEvent
        /** 记忆 / 日记 / 知识库：对应页面 refreshKey++ */
        data object Memory : RefreshEvent
        data object Diary : RefreshEvent
        data object Knowledge : RefreshEvent
    }

    private val _events = MutableSharedFlow<RefreshEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<RefreshEvent> = _events.asSharedFlow()

    /** 线程安全、非挂起，可在 MCP HttpServer worker 线程直接调用。 */
    fun post(event: RefreshEvent) {
        _events.tryEmit(event)
    }
}
