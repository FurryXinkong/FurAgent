package net.xinkong.furagent.desktop.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.shared.util.ConfirmationBrokerCore

/**
 * 权限确认协调器（桌面端）。
 *
 * 队列/超时/跨端联动在 [ConfirmationBrokerCore]，本类只提供 StateFlow 状态槽
 * 与平台策略（子会话转主窗口显示、rememberKey 按会话隔离）。
 */
object DesktopConfirmation : ConfirmationBrokerCore<DesktopConfirmation.PendingConfirm>(rejectSubSession = false) {

    const val SUBSESSION_COROUTINE_NAME = ConfirmationBrokerCore.SUBSESSION_COROUTINE_NAME

    data class PendingConfirm(
        val title: String,
        val message: String,
        val rememberKey: String = ""
    )

    private val _pending = MutableStateFlow<PendingConfirm?>(null)
    val pending: StateFlow<PendingConfirm?> = _pending.asStateFlow()

    override fun publishPending(confirm: PendingConfirm?) { _pending.value = confirm }
    override fun currentPending(): PendingConfirm? = _pending.value
    override fun titleOf(confirm: PendingConfirm): String = confirm.title
    override fun messageOf(confirm: PendingConfirm): String = confirm.message
    override fun createPending(title: String, message: String, rememberKey: String): PendingConfirm =
        PendingConfirm(title, message, rememberKey)
    override suspend fun currentScopeId(): String = currentSessionId()
    override fun rememberKeyFor(scopeId: String, rememberKey: String): String = "$scopeId\u0000$rememberKey"
}
