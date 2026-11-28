package net.xinkong.furagent.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import net.xinkong.furagent.data.PendingConfirm
import net.xinkong.furagent.shared.util.ConfirmationBrokerCore

/**
 * 权限确认协调器（手机端）。
 *
 * 队列/超时/跨端联动在 [ConfirmationBrokerCore]，本类只提供 Compose State 状态槽
 * 与平台策略（子会话快速拒绝、rememberKey 会话内有效）。
 */
object ConfirmationBroker : ConfirmationBrokerCore<PendingConfirm>(rejectSubSession = true) {

    const val SUBSESSION_COROUTINE_NAME = ConfirmationBrokerCore.SUBSESSION_COROUTINE_NAME

    private var _pending by mutableStateOf<PendingConfirm?>(null)
    val pending: PendingConfirm? get() = _pending

    override fun publishPending(confirm: PendingConfirm?) {
        GlobalScope.launch(Dispatchers.Main) { _pending = confirm }
    }
    override fun currentPending(): PendingConfirm? = _pending
    override fun titleOf(confirm: PendingConfirm): String = confirm.title
    override fun messageOf(confirm: PendingConfirm): String = confirm.message
    override fun createPending(title: String, message: String, rememberKey: String): PendingConfirm =
        PendingConfirm(title, message, rememberKey)
    override fun logInfo(message: String) { AgentLogger.log("SYS", message) }
    override fun logError(message: String) { AgentLogger.log("ERR", message) }
}
