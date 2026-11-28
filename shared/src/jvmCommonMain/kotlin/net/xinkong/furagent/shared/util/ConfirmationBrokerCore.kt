package net.xinkong.furagent.shared.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineName
import kotlin.time.Duration.Companion.milliseconds

/**
 * 权限确认协调器的共享核心（双端唯一真相源）。
 *
 * 队列、超时清理、跨端联动协议必须两端严格一致，否则会出现
 * 「一端确认已关、另一端弹窗还在」这类状态不一致。
 *
 * 平台差异通过构造参数注入：
 * - [Pending] 的状态槽（Compose State / StateFlow）
 * - rememberKey 的作用域（Android 仅 key / Desktop session+key）
 * - 子会话策略（Android 快速拒绝 / Desktop 转主窗口显示）
 */
abstract class ConfirmationBrokerCore<P : Any>(
    /** 子会话是否直接快速拒绝（Android=true，Desktop=false）。 */
    private val rejectSubSession: Boolean,
    /** 镜像项超时协程的作用域；可注入会话级 scope 以便统一取消。 */
    private val timeoutScope: CoroutineScope = GlobalScope
) {
    companion object {
        const val SUBSESSION_COROUTINE_NAME = "FurAgentSubSession"
    }

    data class Answer(val approved: Boolean, val remember: Boolean = false)

    protected class Entry<P>(
        val confirm: P,
        val deferred: CompletableDeferred<Answer>,
        val scopeKey: String,
        val rememberKey: String,
        val requestId: String = "",
        val fromPeer: Boolean = false
    ) {
        /** 镜像项超时任务；提前回答时取消，避免空转到 300 秒。 */
        var timeoutJob: Job? = null
    }

    var onRequestToPeer: ((requestId: String, title: String, message: String, rememberKey: String) -> Unit)? = null
    var onAnswerToPeer: ((requestId: String, approved: Boolean, remember: Boolean) -> Unit)? = null

    protected val lock = Any()
    protected val queue = ArrayDeque<Entry<P>>()
    protected val remembered = mutableSetOf<String>()

    /** 把当前队首推给 UI；null 表示清空。平台层负责线程切换。 */
    protected abstract fun publishPending(confirm: P?)

    /** 当前 UI 显示的待答项（跨端回答时判断是否正在展示）。 */
    protected abstract fun currentPending(): P?

    /** 从待答项取标题/正文（用于 wasShowing 精确比对）。 */
    protected abstract fun titleOf(confirm: P): String
    protected abstract fun messageOf(confirm: P): String

    /** 构造待答项：加子会话标题前缀。 */
    protected abstract fun createPending(title: String, message: String, rememberKey: String): P

    /** 生成 remember 白名单 key（可含会话 id）。 */
    protected open fun rememberKeyFor(scopeId: String, rememberKey: String): String = rememberKey

    /** 当前会话 id（Desktop 用于白名单 key，需在协程上下文中读取）。 */
    protected open suspend fun currentScopeId(): String = ""

    protected open fun logInfo(message: String) {}
    protected open fun logError(message: String) {}

    fun clearSession() = synchronized(lock) {
        remembered.clear()
        queue.forEach { it.timeoutJob?.cancel() }
    }

    suspend fun request(title: String, message: String, rememberKey: String = ""): Boolean {
        val sid = currentScopeId()
        val scopeKey = rememberKeyFor(sid, rememberKey)
        val fromSub = currentCoroutineContext()[CoroutineName]?.name == SUBSESSION_COROUTINE_NAME
        val displayTitle = if (fromSub) "子代理 · $title" else title
        logInfo("[确认] 请求：$displayTitle")

        if (!fromSub && rememberKey.isNotEmpty() &&
            synchronized(lock) { remembered.contains(scopeKey) }
        ) {
            logInfo("[确认] 本次会话已记住允许，跳过弹窗：$displayTitle")
            return true
        }
        if (fromSub && rejectSubSession) {
            logInfo("[确认] 子代理请求无人工确认入口，已快速拒绝：$displayTitle")
            return false
        }

        val requestId = java.util.UUID.randomUUID().toString()
        val entry = Entry(createPending(displayTitle, message, rememberKey), CompletableDeferred(),
            scopeKey, rememberKey, requestId)
        val toPublish: P?
        synchronized(lock) {
            val wasEmpty = currentPending() == null
            queue.addLast(entry)
            toPublish = if (wasEmpty) entry.confirm else null
        }
        if (toPublish != null) publishPending(toPublish)

        try { onRequestToPeer?.invoke(requestId, displayTitle, message, rememberKey) }
        catch (e: Exception) { logInfo("[确认] 同步请求给对端失败：${e.message}") }

        val awaited = try {
            withTimeoutOrNull(300_000L.milliseconds) { entry.deferred.await() }
        } finally {
            synchronized(lock) {
                if (queue.remove(entry)) publishPending(queue.firstOrNull()?.confirm)
                entry.timeoutJob?.cancel()
            }
        }
        val timedOut = awaited == null
        val answer = awaited ?: Answer(false)

        if (answer.approved && answer.remember && entry.rememberKey.isNotEmpty()) {
            synchronized(lock) { remembered.add(entry.scopeKey) }
        }
        if (timedOut) {
            try { onAnswerToPeer?.invoke(requestId, false, false) }
            catch (e: Exception) { logInfo("[确认] 超时回传对端失败：${e.message}") }
        }
        if (!answer.approved) {
            logError("[确认] ${if (timedOut) "超时" else "拒绝"}：$displayTitle")
        } else {
            logInfo("[确认] 用户允许：$displayTitle")
        }
        return answer.approved
    }

    fun resolve(approved: Boolean, remember: Boolean = false) {
        val head: Entry<P>?
        synchronized(lock) {
            // 只处理用户真正看到的那一项：状态槽可能滞后一帧，用 title/message 精确比对。
            // 不匹配时不动队列，避免批准一个从未展示的条目（尤其 remember=true 会静默授权）。
            val showing = currentPending()
            val match = if (showing != null) {
                queue.firstOrNull { titleOf(it.confirm) == titleOf(showing) && messageOf(it.confirm) == messageOf(showing) }
            } else queue.firstOrNull()
            head = match?.let { if (queue.remove(it)) it else null }
            head?.timeoutJob?.cancel()
            publishPending(queue.firstOrNull()?.confirm)
        }
        if (head != null && head.deferred.isActive) {
            head.deferred.complete(Answer(approved, remember))
            if (head.requestId.isNotBlank()) {
                try { onAnswerToPeer?.invoke(head.requestId, approved, remember) }
                catch (e: Exception) { logInfo("[确认] 回答同步给对端失败：${e.message}") }
            }
        }
    }

    fun onPeerRequest(requestId: String, title: String, message: String, rememberKey: String) {
        val entry = Entry(createPending(title, message, rememberKey), CompletableDeferred(),
            rememberKeyFor("", rememberKey), rememberKey, requestId, true)
        synchronized(lock) {
            val wasEmpty = currentPending() == null
            queue.addLast(entry)
            if (wasEmpty) publishPending(entry.confirm)
        }
        entry.timeoutJob = timeoutScope.launch {
            delay(300_000.milliseconds)
            val stale = synchronized(lock) {
                if (queue.remove(entry)) {
                    publishPending(queue.firstOrNull()?.confirm)
                    true
                } else false
            }
            if (stale && entry.deferred.isActive) {
                entry.deferred.complete(Answer(false))
                logInfo("[确认] 对端确认请求超时清理：$requestId")
            }
        }
        logInfo("[确认] 收到对端确认请求：$title")
    }

    fun onPeerAnswer(requestId: String, approved: Boolean, remember: Boolean) {
        val entry: Entry<P>?
        val wasShowing: Boolean
        synchronized(lock) {
            entry = queue.firstOrNull { it.requestId == requestId }
            wasShowing = entry != null && currentPending()?.let {
                titleOf(it) == titleOf(entry.confirm) && messageOf(it) == messageOf(entry.confirm)
            } == true
            if (entry != null) {
                queue.remove(entry)
                entry.timeoutJob?.cancel()
                if (wasShowing) publishPending(queue.firstOrNull()?.confirm)
            }
        }
        if (entry != null && entry.deferred.isActive) {
            entry.deferred.complete(Answer(approved, remember))
            logInfo("[确认] 对端已回答（${if (approved) "允许" else "拒绝"}）：$requestId")
        }
    }
}
