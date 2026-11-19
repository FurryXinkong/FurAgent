package net.xinkong.furagent.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.xinkong.furagent.data.PendingConfirm
import kotlin.time.Duration.Companion.seconds

/**
 * 权限确认协调器（队列化）。
 *
 * 为什么需要队列
 *  工具并行执行时，多个需要确认的工具（write_file / execute_shell /
 *  file_op）会同时调用 request()。单槽位实现（只有一个 pending + 一个 deferred）会：
 *    - UI 只弹一次（pending 被后到者覆盖）
 *    - 先到的请求等不到 resolve，卡到 300s 超时
 *  现在改成队列：每个请求各自持有 CompletableDeferred，UI 依次弹窗，
 *  resolve 只完成队首，完成后自动把下一个设为 pending。
 *
 * Compose State 线程约束
 *  _pending 是 mutableStateOf，只在主线程写（withContext(Dispatchers.Main)）。
 *  队列本身用 synchronized(lock) 保护，多线程并发安全。
 *
 * 超时清理
 *  300 秒无响应视为拒绝。超时后 entry 仍在队列里时移除并推进队首；
 *  正常被 resolve 的路径下 entry 已被移除，此处不会重复处理。
 */
object ConfirmationBroker {

    /**
     * 与桌面端对齐 子会话（后台子代理）协程名。
     *
     * 该上下文里没有人工确认入口，request() 会检测到此标记并快速拒绝，
     * 避免旧版「排队等到 300s 超时、子会话卡住 5 分钟」的问题。
     * 标题前缀仍保留，便于日志里区分请求来源。
     */
    const val SUBSESSION_COROUTINE_NAME = "FurAgentSubSession"

    /** 用户选择：是否批准 + 是否勾选了「本次会话不再提醒」。 */
    data class Answer(val approved: Boolean, val remember: Boolean = false)

    /**
     * 跨端确认联动（去中心化）：任一端发起的确认同步到对端，任一端回答两端一起关。
     *
     * 这里只定义回调，不直接依赖桥接层，避免循环依赖；由上层注入实现。
     * - onRequestToPeer：本地产生确认时，把请求发给对端（对端会入自己的队列并显示）。
     * - onAnswerToPeer：本地 resolve 时，把结果发给对端（对端按 requestId 关掉对应项）。
     */
    var onRequestToPeer: ((requestId: String, title: String, message: String, rememberKey: String) -> Unit)? = null
    var onAnswerToPeer: ((requestId: String, approved: Boolean, remember: Boolean) -> Unit)? = null

    private class Entry(
        val confirm: PendingConfirm,
        val deferred: CompletableDeferred<Answer>,
        val rememberKey: String,
        /** 本地发起的确认有 requestId 并同步给对端；对端镜像过来的项 requestId 相同但 fromPeer=true。 */
        val requestId: String = "",
        val fromPeer: Boolean = false
    )

    private var _pending by mutableStateOf<PendingConfirm?>(null)
    val pending: PendingConfirm? get() = _pending

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()

    /**
     * 「本次会话不再提醒」白名单：仅存 rememberKey。
     * 只对写文件这类可回滚操作使用；删除/命令/脚本等调用点不传 rememberKey，
     * 因此永远不会进白名单，始终强制确认。
     * 切/新建会话由 UI 调 clearSession() 清空。
     */
    private val remembered = mutableSetOf<String>()

    /** 会话切换/新建时调用，清掉免打扰记录。 */
    fun clearSession() = synchronized(lock) { remembered.clear() }

    suspend fun request(title: String, message: String, rememberKey: String = ""): Boolean {
        // 子会话来源标注（与桌面端 DesktopConfirmation 保持一致）
        val fromSub = kotlinx.coroutines.currentCoroutineContext()[
            kotlinx.coroutines.CoroutineName
        ]?.name == SUBSESSION_COROUTINE_NAME
        val displayTitle = if (fromSub) "子代理 · $title" else title
        AgentLogger.log("SYS", "[确认] 请求：$displayTitle")

        // 本次会话已勾选不再提醒的同类操作，直接放行（子代理不适用，仍快速拒绝）。
        if (!fromSub && rememberKey.isNotEmpty() &&
            synchronized(lock) { remembered.contains(rememberKey) }
        ) {
            AgentLogger.log("SYS", "[确认] 本次会话已记住允许，跳过弹窗：$displayTitle")
            return true
        }

        // 子代理在后台跑，UI 上没人能点这个弹窗。旧行为是入队后干等 300 秒
        // 超时才判为拒绝，表现为「子会话莫名卡住 5 分钟」。这里直接快速拒绝，
        // 让主流程立刻拿到明确的失败原因，而不是被拖死。
        // 注意：write_file 类确认本来就在 ToolRegistry 里对子会话跳过，
        // 这条只兜住 execute_shell / file_op 等仍会走到这里的分支。
        if (fromSub) {
            AgentLogger.log(
                "SYS",
                "[确认] 子代理请求无人工确认入口，已快速拒绝：$displayTitle"
            )
            return false
        }

        val requestId = java.util.UUID.randomUUID().toString()
        val entry = Entry(PendingConfirm(displayTitle, message, rememberKey), CompletableDeferred(), rememberKey, requestId)

        val toPublish: PendingConfirm?
        synchronized(lock) {
            val wasEmpty = queue.isEmpty()
            queue.addLast(entry)
            toPublish = if (wasEmpty) entry.confirm else null
        }

        if (toPublish != null) {
            withContext(Dispatchers.Main) { _pending = toPublish }
        }

        // 跨端：把这次确认同步给对端（手机弹窗 + 电脑通知，任一端点了对端一起关）。
        try { onRequestToPeer?.invoke(requestId, displayTitle, message, rememberKey) }
        catch (e: Exception) { AgentLogger.log("SYS", "[确认] 同步请求给对端失败：${e.message}") }

        AgentLogger.log("SYS", "[确认] 等待用户响应：$displayTitle")
        val awaited = withTimeoutOrNull(300.seconds) { entry.deferred.await() }
        val timedOut = awaited == null
        val answer = awaited ?: Answer(false)

        val removed: Boolean
        val newHead: PendingConfirm?
        synchronized(lock) {
            removed = queue.remove(entry)
            newHead = queue.firstOrNull()?.confirm
        }
        if (removed) {
            withContext(Dispatchers.Main) { _pending = newHead }
        }

        if (answer.approved && answer.remember && entry.rememberKey.isNotEmpty()) {
            synchronized(lock) { remembered.add(entry.rememberKey) }
        }

        // 超时等同于拒绝，并且要通知对端把镜像确认/通知一起关掉，
        // 否则对端会白等满自己的 300s（尤其手机发起、电脑确认的场景）。
        if (timedOut) {
            try { onAnswerToPeer?.invoke(requestId, false, false) }
            catch (e: Exception) { AgentLogger.log("SYS", "[确认] 超时回传对端失败：${e.message}") }
        }

        if (!answer.approved) {
            AgentLogger.log("ERR", "[确认] ${if (timedOut) "超时" else "拒绝"}：$displayTitle")
        } else {
            AgentLogger.log("SYS", "[确认] 用户允许：$displayTitle")
        }
        return answer.approved
    }

    /** UI 层调用，回传用户选择。只完成队首，并推进到下一个。 */
    fun resolve(approved: Boolean, remember: Boolean = false) {
        val head: Entry?
        val newHead: PendingConfirm?
        synchronized(lock) {
            head = queue.removeFirstOrNull()
            newHead = queue.firstOrNull()?.confirm
        }
        if (head != null) {
            // UI 层调用，已经在主线程
            _pending = newHead
            head.deferred.complete(Answer(approved, remember))
            // 跨端：任一端回答都回传给对端，对端按 requestId 关掉对应确认。
            if (head.requestId.isNotBlank()) {
                try { onAnswerToPeer?.invoke(head.requestId, approved, remember) }
                catch (e: Exception) { AgentLogger.log("SYS", "[确认] 回答同步给对端失败：${e.message}") }
            }
        }
    }

    // ============ 跨端联动入口（由桥接层调用）============

    /** 收到对端的确认请求：入本地队列显示，用户可在本端回答。 */
    fun onPeerRequest(requestId: String, title: String, message: String, rememberKey: String) {
        val entry = Entry(
            PendingConfirm(title, message, rememberKey),
            CompletableDeferred(), rememberKey, requestId, fromPeer = true
        )
        val toPublish: PendingConfirm?
        synchronized(lock) {
            val wasEmpty = queue.isEmpty()
            queue.addLast(entry)
            toPublish = if (wasEmpty) entry.confirm else null
        }
        if (toPublish != null) {
            kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main) { _pending = toPublish }
        }
        // 镜像项也必须超时清理：本地 request() 的 300s 计时只管本地发起的 entry，
        // 对端若掉线不发 ANSWER，镜像项会永久堵住队列，后续确认全卡住。
        kotlinx.coroutines.GlobalScope.launch {
            kotlinx.coroutines.delay(300_000)
            val stale: PendingConfirm?
            val head: PendingConfirm?
            synchronized(lock) {
                if (queue.remove(entry)) {
                    stale = entry.confirm
                    head = queue.firstOrNull()?.confirm
                } else { stale = null; head = null }
            }
            if (stale != null) {
                entry.deferred.complete(Answer(false))
                withContext(Dispatchers.Main) { _pending = head }
                AgentLogger.log("SYS", "[确认] 对端确认请求超时清理：$requestId")
            }
        }
        AgentLogger.log("SYS", "[确认] 收到对端确认请求：$title")
    }

    /** 收到对端的回答：按 requestId 精确 resolve 本地对应项（不是队首），两端一起关。 */
    fun onPeerAnswer(requestId: String, approved: Boolean, remember: Boolean) {
        val entry: Entry?
        val republish: PendingConfirm?
        val wasShowing: Boolean
        synchronized(lock) {
            entry = queue.firstOrNull { it.requestId == requestId }
            wasShowing = entry != null && _pending?.let {
                it.title == entry.confirm.title && it.message == entry.confirm.message
            } == true
            if (entry != null) {
                queue.remove(entry)
                republish = queue.firstOrNull()?.confirm
            } else republish = null
        }
        if (wasShowing) {
            kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main) { _pending = republish }
        }
        if (entry != null && entry.deferred.isActive) {
            entry.deferred.complete(Answer(approved, remember))
            AgentLogger.log("SYS", "[确认] 对端已回答（${if (approved) "允许" else "拒绝"}）：$requestId")
        }
    }
}
