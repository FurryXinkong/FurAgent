package net.xinkong.furagent.shared.system

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.shared.i18n.Localization
import java.util.UUID

/**
 * 双端共用的 Toast 数据层。
 *
 * 桌面与移动端各自的 `ToastBus` 只是本对象的 typealias，UI 呈现层（ToastHost/ToastItem）
 * 因平台外观差异仍各写一份，但消息模型、去重、撤销、生命周期在只有这一份实现。
 */
object FurToastBus {
    enum class Level { INFO, WARN, ERROR }

    data class Message(
        val id: String,
        val text: String,
        val level: Level,
        /** 可选动作：例如「撤销」。有 action 的提示停留更久，且不点绝不触发。 */
        val actionLabel: String? = null,
        val action: (() -> Unit)? = null,
        val timestamp: Long = System.currentTimeMillis()
    )

    private const val MAX_VISIBLE = 3

    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    fun info(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) =
        push(text, Level.INFO, actionLabel, action)
    fun warn(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) =
        push(text, Level.WARN, actionLabel, action)
    fun error(text: String) = push(text, Level.ERROR)

    /** 删除后给一次撤销机会：直接删除 + Toast 携带恢复动作。 */
    fun undo(text: String, action: () -> Unit) =
        push(text, Level.INFO, Localization.t("ui.undo"), action)

    fun push(
        text: String,
        level: Level = Level.INFO,
        actionLabel: String? = null,
        action: (() -> Unit)? = null
    ) {
        if (text.isBlank()) return
        // 5 秒内相同内容去重，避免密集报错时同一消息堆 3 条
        val now = System.currentTimeMillis()
        if (_messages.value.any { it.text == text && now - it.timestamp < 5000L }) return
        val msg = Message(UUID.randomUUID().toString(), text, level, actionLabel, action)
        _messages.value = (_messages.value + msg).takeLast(MAX_VISIBLE)
    }

    fun dismiss(id: String) {
        _messages.value = _messages.value.filterNot { it.id == id }
    }

    fun clear() {
        _messages.value = emptyList()
    }
}
