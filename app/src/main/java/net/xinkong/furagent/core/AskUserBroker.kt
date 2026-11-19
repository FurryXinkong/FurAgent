package net.xinkong.furagent.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import net.xinkong.furagent.shared.util.AskUserContract.Request
import kotlin.time.Duration.Companion.seconds

/**
 * 结构化问答协调器（手机端）。
 *
 * 与权限/操作确认（ConfirmationBroker / PermissionRequestBroker）刻意分开：
 * 这里是 AI 向用户提一个开放问题、给 2-4 个候选，用户点选或自己输入答案。
 * 复用同样的队列模型（并行工具可能同时提问），但传递的是答案字符串而非 Boolean。
 *
 * _pending 是 Compose State，只在主线程写；队列用 synchronized 保护。
 */
object AskUserBroker {

    /** 跨端问答联动。 */
    var onRequestToPeer: ((requestId: String, header: String, question: String, optionsJson: String) -> Unit)? = null
    var onAnswerToPeer: ((requestId: String, answer: String) -> Unit)? = null

    private class Entry(
        val request: Request,
        val deferred: CompletableDeferred<String>,
        val requestId: String = ""
    )

    private var _pending by mutableStateOf<Request?>(null)
    val pending: Request? get() = _pending

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()

    /** UI 输入区当前草稿（点选项或输入时更新，发送时一并收走）。 */
    var draft by mutableStateOf("")

    suspend fun ask(request: Request): String {
        val requestId = java.util.UUID.randomUUID().toString()
        val entry = Entry(request, CompletableDeferred(), requestId)
        val toPublish: Request?
        synchronized(lock) {
            val wasEmpty = queue.isEmpty()
            queue.addLast(entry)
            toPublish = if (wasEmpty) request else null
        }
        if (toPublish != null) {
            withContext(Dispatchers.Main) { _pending = toPublish }
        }
        val optionsJson = org.json.JSONArray().apply { request.options.forEach { put(it) } }.toString()
        try { onRequestToPeer?.invoke(requestId, request.header, request.question, optionsJson) }
        catch (_: Exception) { }
        AgentLogger.log("SYS", "[问答] 等待用户回答：${request.question.take(80)}")
        // 5 分钟无响应视为放弃；超时给明确答复让 AI 能继续，而不是永久挂起。
        val answer = withTimeoutOrNull(300.seconds) { entry.deferred.await() }
            ?: "用户未在规定时间内回答，请跳过这个问题，用你认为最合理的方式继续。"
        val removed: Boolean
        val newHead: Request?
        synchronized(lock) {
            removed = queue.remove(entry)
            newHead = queue.firstOrNull()?.request
        }
        if (removed) {
            withContext(Dispatchers.Main) { _pending = newHead; draft = "" }
        }
        return answer
    }

    /** UI 层调用：提交当前答案（选项文字或自由输入），推进队列。 */
    fun answer(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        val head: Entry?
        val newHead: Request?
        synchronized(lock) {
            head = queue.removeFirstOrNull()
            newHead = queue.firstOrNull()?.request
        }
        if (head != null) {
            _pending = newHead
            draft = ""
            if (head.deferred.isActive) {
                head.deferred.complete(trimmed)
                if (head.requestId.isNotBlank()) {
                    try { onAnswerToPeer?.invoke(head.requestId, trimmed) } catch (_: Exception) { }
                }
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
        val toPublish: Request?
        synchronized(lock) {
            val wasEmpty = queue.isEmpty()
            queue.addLast(entry)
            toPublish = if (wasEmpty) request else null
        }
        if (toPublish != null) kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main) { _pending = toPublish }
        // 镜像项超时清理，避免对端掉线时永久堵住问答队列
        kotlinx.coroutines.GlobalScope.launch {
            kotlinx.coroutines.delay(300_000)
            val stale: Boolean
            val head: Request?
            synchronized(lock) {
                stale = queue.remove(entry)
                head = queue.firstOrNull()?.request
            }
            if (stale) {
                entry.deferred.complete("用户未在规定时间内回答，请跳过这个问题。")
                kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main) { _pending = head; draft = "" }
            }
        }
    }

    /** 收到对端回答：按 requestId 精确关闭。 */
    fun onPeerAnswer(requestId: String, answer: String) {
        val entry: Entry?
        val republish: Request?
        val wasShowing: Boolean
        synchronized(lock) {
            entry = queue.firstOrNull { it.requestId == requestId }
            wasShowing = entry != null && _pending == entry.request
            if (entry != null) {
                queue.remove(entry)
                republish = queue.firstOrNull()?.request
            } else republish = null
        }
        if (wasShowing) kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main) { _pending = republish; draft = "" }
        if (entry != null && entry.deferred.isActive) entry.deferred.complete(answer)
    }
}
