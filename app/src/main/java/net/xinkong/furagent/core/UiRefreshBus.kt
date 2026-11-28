package net.xinkong.furagent.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * UI 刷新通知（手机端），与桌面端 UiRefreshBus 同语义。
 *
 * 后台同步 / AI 工具改了数据后，Compose 里的 state 仍是旧快照：
 * 数据写进磁盘了但界面不刷，用户看到的就是「电脑那边的会话/记忆没同步过来」。
 * 这里发信号让 MainActivity 重读对应数据源。
 */
object UiRefreshBus {
    sealed interface RefreshEvent {
        /** 会话变更：刷新会话列表；sessionId 非空且等于当前会话时重读消息 */
        data class Sessions(val sessionId: String? = null) : RefreshEvent
        data object Settings : RefreshEvent
        data object Memory : RefreshEvent
        data object Diary : RefreshEvent
        data object Knowledge : RefreshEvent
    }

    private val _events = MutableSharedFlow<RefreshEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<RefreshEvent> = _events.asSharedFlow()

    /** 非挂起，可在任意线程（工具 IO / 同步线程）调用。 */
    fun post(event: RefreshEvent) { _events.tryEmit(event) }
}
