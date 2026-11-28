package net.xinkong.furagent.shared.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.xinkong.furagent.shared.util.AskUserContract.Request
import org.json.JSONArray
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * 结构化问答协调器的共享核心（双端唯一真相源）。
 *
 * 队列、超时、对端联动的语义必须两端一致，否则会出现「一端提问、另一端永远关不掉」。
 * UI 状态槽（Compose State / StateFlow）与日志由平台层注入。
 */
abstract class AskUserBrokerCore(
    /** 镜像项超时协程的作用域；可注入会话级 scope 以便统一取消。 */
    private val timeoutScope: CoroutineScope = GlobalScope
) {

    protected class Entry(
        val request: Request,
        val deferred: CompletableDeferred<String>,
        val requestId: String = ""
    ) {
        /** 镜像项超时任务；提前回答时取消。 */
        var timeoutJob: Job? = null
    }

    /** 把当前待答项推给 UI；null 表示清空。平台层负责线程切换。 */
    protected abstract fun publishPending(request: Request?)

    /** 当前 UI 正在显示的待答项（用于精确关闭对端回答）。 */
    protected abstract fun currentPending(): Request?

    /** 队列清空时平台层的附加动作（如 Android 清草稿）。 */
    protected open fun onQueueCleared() {}

    /** 平台日志。 */
    protected open fun logInfo(message: String) {}

    var onRequestToPeer: ((requestId: String, header: String, question: String, optionsJson: String) -> Unit)? = null
    var onAnswerToPeer: ((requestId: String, answer: String) -> Unit)? = null

    protected val lock = Any()
    protected val queue = ArrayDeque<Entry>()

    suspend fun ask(request: Request): String {
        val requestId = java.util.UUID.randomUUID().toString()
        val entry = Entry(request, CompletableDeferred(), requestId)
        val toPublish: Request?
        synchronized(lock) {
            val wasEmpty = queue.isEmpty()
            queue.addLast(entry)
            toPublish = if (wasEmpty) request else null
        }
        if (toPublish != null) publishPending(toPublish)
        val optionsJson = JSONArray().apply { request.options.forEach { put(it) } }.toString()
        try { onRequestToPeer?.invoke(requestId, request.header, request.question, optionsJson) }
        catch (_: Exception) { }
        logInfo("[问答] 等待用户回答：${request.question.take(80)}")
        val answer = withTimeoutOrNull(300.seconds) { entry.deferred.await() }
            ?: TIMEOUT_ANSWER
        synchronized(lock) {
            queue.remove(entry)
            entry.timeoutJob?.cancel()
            publishPending(queue.firstOrNull()?.request)
        }
        onQueueCleared()
        return answer
    }

    fun answer(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        val head: Entry?
        synchronized(lock) {
            head = queue.removeFirstOrNull()
            publishPending(queue.firstOrNull()?.request)
        }
        if (head != null) {
            head.timeoutJob?.cancel()
            onQueueCleared()
            if (head.deferred.isActive) {
                head.deferred.complete(trimmed)
                if (head.requestId.isNotBlank()) {
                    try { onAnswerToPeer?.invoke(head.requestId, trimmed) } catch (_: Exception) { }
                }
            }
        }
    }

    fun onPeerRequest(requestId: String, header: String, question: String, optionsJson: String) {
        val options = try {
            val arr = JSONArray(optionsJson)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (_: Exception) { emptyList() }
        val request = Request(header, question, options)
        val entry = Entry(request, CompletableDeferred(), requestId)
        synchronized(lock) {
            val wasEmpty = queue.isEmpty()
            queue.addLast(entry)
            if (wasEmpty) publishPending(request)
        }
        // 镜像项超时清理，避免对端掉线时永久堵住问答队列
        entry.timeoutJob = timeoutScope.launch {
            delay(300_000.milliseconds)
            val stale: Boolean
            synchronized(lock) {
                stale = queue.remove(entry)
                if (stale) publishPending(queue.firstOrNull()?.request)
            }
            if (stale && entry.deferred.isActive) {
                entry.deferred.complete("用户未在规定时间内回答，请跳过这个问题。")
                onQueueCleared()
            }
        }
    }

    fun onPeerAnswer(requestId: String, answer: String) {
        val entry: Entry?
        val wasShowing: Boolean
        synchronized(lock) {
            entry = queue.firstOrNull { it.requestId == requestId }
            wasShowing = entry != null && currentPending() == entry.request
            if (entry != null) {
                queue.remove(entry)
                entry.timeoutJob?.cancel()
                if (wasShowing) publishPending(queue.firstOrNull()?.request)
            }
        }
        if (entry != null && entry.deferred.isActive) {
            entry.deferred.complete(answer)
            onQueueCleared()
        }
    }

    companion object {
        const val TIMEOUT_ANSWER =
            "用户未在规定时间内回答，请跳过这个问题，用你认为最合理的方式继续。"
    }
}
