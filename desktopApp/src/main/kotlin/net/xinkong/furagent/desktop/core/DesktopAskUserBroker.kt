package net.xinkong.furagent.desktop.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.xinkong.furagent.shared.util.AskUserContract.Request
import kotlin.time.Duration.Companion.seconds

/** 结构化问答协调器（桌面端）。与 DesktopConfirmation 分开，传递答案字符串。 */
object DesktopAskUserBroker {

    /** 跨端问答联动：任一端提问同步到对端，任一端回答两端一起关。 */
    var onRequestToPeer: ((requestId: String, header: String, question: String, optionsJson: String) -> Unit)? = null
    var onAnswerToPeer: ((requestId: String, answer: String) -> Unit)? = null

    private class Entry(
        val request: Request,
        val deferred: CompletableDeferred<String>,
        val requestId: String = ""
    )

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()

    suspend fun ask(request: Request): String {
        val requestId = java.util.UUID.randomUUID().toString()
        val entry = Entry(request, CompletableDeferred(), requestId)
        synchronized(lock) {
            queue.addLast(entry)
            if (queue.size == 1) _pending.value = request
        }
        val optionsJson = org.json.JSONArray().apply { request.options.forEach { put(it) } }.toString()
        try { onRequestToPeer?.invoke(requestId, request.header, request.question, optionsJson) }
        catch (_: Exception) { }
        val answer = withTimeoutOrNull(300.seconds) { entry.deferred.await() }
            ?: "用户未在规定时间内回答，请跳过这个问题，用你认为最合理的方式继续。"
        synchronized(lock) {
            queue.remove(entry)
            _pending.value = queue.firstOrNull()?.request
        }
        return answer
    }

    fun answer(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        val head: Entry?
        synchronized(lock) {
            head = queue.removeFirstOrNull()
            _pending.value = queue.firstOrNull()?.request
        }
        if (head != null && head.deferred.isActive) {
            head.deferred.complete(trimmed)
            if (head.requestId.isNotBlank()) {
                try { onAnswerToPeer?.invoke(head.requestId, trimmed) } catch (_: Exception) { }
            }
        }
    }

    /** 收到对端提问：入本地队列显示。 */
    fun onPeerRequest(requestId: String, header: String, question: String, optionsJson: String) {
        val options = try {
            val arr = org.json.JSONArray(optionsJson)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (_: Exception) { emptyList() }
        val request = Request(header, question, options)
        val entry = Entry(request, CompletableDeferred(), requestId)
        synchronized(lock) {
            queue.addLast(entry)
            if (queue.size == 1) _pending.value = request
        }
        // 镜像项超时清理，避免对端掉线时永久堵住问答队列
        kotlinx.coroutines.GlobalScope.launch {
            kotlinx.coroutines.delay(300_000)
            val stale = synchronized(lock) {
                if (queue.remove(entry)) {
                    _pending.value = queue.firstOrNull()?.request
                    true
                } else false
            }
            if (stale && entry.deferred.isActive) {
                entry.deferred.complete("用户未在规定时间内回答，请跳过这个问题。")
            }
        }
    }

    /** 收到对端回答：按 requestId 精确关闭。 */
    fun onPeerAnswer(requestId: String, answer: String) {
        val entry: Entry?
        val wasShowing: Boolean
        synchronized(lock) {
            entry = queue.firstOrNull { it.requestId == requestId }
            wasShowing = entry != null && _pending.value == entry.request
            if (entry != null) {
                queue.remove(entry)
                if (wasShowing) _pending.value = queue.firstOrNull()?.request
            }
        }
        if (entry != null && entry.deferred.isActive) entry.deferred.complete(answer)
    }
}
