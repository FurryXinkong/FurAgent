package net.xinkong.furagent.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 设置变更通知（手机端）。
 *
 * AI 通过 settings 工具改了 SharedPreferences 后，Compose 里的 settings state
 * 仍是旧快照。这里发一个信号，让 MainActivity 重读并刷新界面/运行时。
 * 与桌面端 UiRefreshBus.RefreshEvent.Settings 同语义。
 */
object SettingsRefreshBus {
    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val events: SharedFlow<Unit> = _events.asSharedFlow()

    /** 非挂起，可在任意线程（工具 IO 线程）调用。 */
    fun post() { _events.tryEmit(Unit) }
}
