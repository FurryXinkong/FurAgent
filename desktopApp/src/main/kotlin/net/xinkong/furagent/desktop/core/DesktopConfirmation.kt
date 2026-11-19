package net.xinkong.furagent.desktop.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * 桌面端确认协调器。
 *
 * 每个请求各自持有 CompletableDeferred，UI 依次弹窗，
 * resolve 只完成队首，完成后自动把下一个设为 pending。
 *
 * 线程模型：request 在协程（可能多线程）调用；resolve 在 UI 线程调用。
 * 队列用 synchronized 保护，保证两者互斥。
 */
object DesktopConfirmation {

    /**
     * 子会话（后台子代理）协程名。该上下文里的确认请求没人能点，
     * 会一直排队到 300s 超时，表现为「子会话卡住 5 分钟」。
     */
    const val SUBSESSION_COROUTINE_NAME = "FurAgentSubSession"

    data class PendingConfirm(
        val title: String,
        val message: String,
        /** 非空时 UI 显示「本次会话不再提醒」复选框。 */
        val rememberKey: String = ""
    )

    /** 用户选择：是否批准 + 是否勾选了「本次会话不再提醒」。 */
    data class Answer(val approved: Boolean, val remember: Boolean = false)

    /**
     * 跨端确认联动：任一端发起的确认同步到对端，任一端回答两端一起关。
     * 回调由上层注入桥接层，避免本对象依赖网络层。
     */
    var onRequestToPeer: ((requestId: String, title: String, message: String, rememberKey: String) -> Unit)? = null
    var onAnswerToPeer: ((requestId: String, approved: Boolean, remember: Boolean) -> Unit)? = null

    private class Entry(
        val confirm: PendingConfirm,
        val deferred: CompletableDeferred<Answer>,
        val sessionId: String,
        val rememberKey: String,
        val requestId: String = "",
        val fromPeer: Boolean = false
    )

    private val _pending = MutableStateFlow<PendingConfirm?>(null)
    val pending: StateFlow<PendingConfirm?> = _pending.asStateFlow()

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()

    /**
     * 会话级「本次不再提醒」白名单：key = sessionId + "\u0000" + rememberKey。
     * 只对写文件这类可回滚操作使用；删除/命令/脚本等调用点不传 rememberKey，
     * 因此永远不会进白名单，始终强制确认。
     * 会话 id 本身就隔离了不同会话；clearSession() 供新建会话时显式清理。
     */
    private val sessionApproved = mutableSetOf<String>()

    /** 会话切换/新建时调用，清掉上一会话的免打扰记录。 */
    fun clearSession() = synchronized(lock) { sessionApproved.clear() }

    /** 把队首推给 UI（调用方需持有 lock）。 */
    private fun publishHeadLocked() {
        _pending.value = queue.firstOrNull()?.confirm
    }

    /**
     * 挂起等待用户响应。超时或拒绝返回 false。
     *
     * @param rememberKey 非空时启用「本次会话不再提醒」：同会话同 key 批准并勾选后，
     *        后续同 key 请求直接放行，不再弹窗。仅用于可回滚的写操作。
     */
    suspend fun request(title: String, message: String, rememberKey: String = ""): Boolean {
        val sid = currentSessionId()
        if (rememberKey.isNotEmpty() &&
            synchronized(lock) { sessionApproved.contains("$sid\u0000$rememberKey") }
        ) {
            return true
        }
        // 子代理在后台独立协程里跑，但确认弹窗本来就是全局队列 + 主窗口订阅，
        // 直接转到主会话弹窗即可（用户能点）。这里只给标题标注来源，
        // 避免用户不知道是谁在请求。
        val fromSub = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.CoroutineName]?.name ==
                SUBSESSION_COROUTINE_NAME
        val requestId = java.util.UUID.randomUUID().toString()
        val displayTitle = if (fromSub) "子代理 · $title" else title
        val entry = Entry(
            PendingConfirm(displayTitle, message, rememberKey),
            CompletableDeferred(), sid, rememberKey, requestId
        )
        synchronized(lock) {
            queue.addLast(entry)
            // 只有当前没有正在展示的确认时，才把队首推给 UI
            if (_pending.value == null) publishHeadLocked()
        }
        // 跨端：同步请求给对端（手机走实时通知，电脑走弹窗）
        try { onRequestToPeer?.invoke(requestId, displayTitle, message, rememberKey) }
        catch (_: Exception) { }

        val awaited = withTimeoutOrNull(300_000L.milliseconds) { entry.deferred.await() }
        val timedOut = awaited == null
        val answer = awaited ?: Answer(false)
        // 超时后 entry 仍在队列，需移除并推进到下一个（正常 resolve 路径已移除，这里不会重复处理）。
        synchronized(lock) {
            if (queue.remove(entry)) publishHeadLocked()
        }
        // 批准 + 勾选 + 有 key 才写入白名单，且会话 id 用入队时捕获的值（协程上下文稳定）。
        if (answer.approved && answer.remember && entry.rememberKey.isNotEmpty()) {
            synchronized(lock) { sessionApproved.add("${entry.sessionId}\u0000${entry.rememberKey}") }
        }
        // 超时=拒绝，回传对端关闭镜像确认/通知，避免对端白等满 300s
        if (timedOut) {
            try { onAnswerToPeer?.invoke(requestId, false, false) } catch (_: Exception) { }
        }
        return answer.approved
    }

    /**
     * UI 层调用，回传用户选择。只完成队首，并推进到下一个。
     *
     * 超时边界：request 的 withTimeoutOrNull 超时后会自己把 entry 从队列移除，
     * 但若 resolve 恰好也在同一时刻执行，removeFirstOrNull 可能拿到的是
     * 下一个 entry（或 null）。这里在锁内完成「移除 + complete」，
     * 并检查 deferred 是否还 active，避免给已超时的请求补一个迟到的结果。
     */
    fun resolve(approved: Boolean, remember: Boolean = false) {
        val head = synchronized(lock) {
            val h = queue.removeFirstOrNull()
            if (h != null) publishHeadLocked()
            h
        }
        // 已超时/已取消的 deferred 不再 complete，避免调用方拿到两次结果
        if (head != null && head.deferred.isActive) {
            head.deferred.complete(Answer(approved, remember))
            if (head.requestId.isNotBlank()) {
                try { onAnswerToPeer?.invoke(head.requestId, approved, remember) }
                catch (_: Exception) { }
            }
        }
    }

    // ============ 跨端联动入口（由桥接层调用）============

    /** 收到对端确认请求：入本地队列显示。 */
    fun onPeerRequest(requestId: String, title: String, message: String, rememberKey: String) {
        val entry = Entry(PendingConfirm(title, message, rememberKey), CompletableDeferred(), "", rememberKey, requestId, true)
        synchronized(lock) {
            queue.addLast(entry)
            if (_pending.value == null) publishHeadLocked()
        }
        // 镜像项超时清理：本地 request() 的计时只管本地 entry。对端掉线不发 ANSWER 时，
        // 镜像项会永久堵住确认队列，必须自己清理。
        kotlinx.coroutines.GlobalScope.launch {
            kotlinx.coroutines.delay(300_000)
            val stale = synchronized(lock) {
                if (queue.remove(entry)) {
                    publishHeadLocked()
                    true
                } else false
            }
            if (stale && entry.deferred.isActive) {
                entry.deferred.complete(Answer(false))
            }
        }
    }

    /** 收到对端回答：按 requestId 精确 resolve，两端一起关。 */
    fun onPeerAnswer(requestId: String, approved: Boolean, remember: Boolean) {
        val entry: Entry?
        val wasShowing: Boolean
        synchronized(lock) {
            entry = queue.firstOrNull { it.requestId == requestId }
            wasShowing = entry != null && _pending.value?.let {
                it.title == entry.confirm.title && it.message == entry.confirm.message
            } == true
            if (entry != null) {
                queue.remove(entry)
                if (wasShowing) publishHeadLocked()
            }
        }
        if (entry != null && entry.deferred.isActive) {
            entry.deferred.complete(Answer(approved, remember))
        }
    }
}
