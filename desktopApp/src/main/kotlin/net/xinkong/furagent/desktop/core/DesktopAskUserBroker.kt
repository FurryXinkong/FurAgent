package net.xinkong.furagent.desktop.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.shared.util.AskUserBrokerCore
import net.xinkong.furagent.shared.util.AskUserContract.Request

/** 结构化问答协调器（桌面端）。队列逻辑在 [AskUserBrokerCore]，本类只提供 StateFlow 状态槽。 */
object DesktopAskUserBroker : AskUserBrokerCore() {

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    override fun publishPending(request: Request?) { _pending.value = request }
    override fun currentPending(): Request? = _pending.value
}
