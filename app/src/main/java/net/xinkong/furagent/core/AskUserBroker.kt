package net.xinkong.furagent.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import net.xinkong.furagent.shared.util.AskUserBrokerCore
import net.xinkong.furagent.shared.util.AskUserContract.Request

/**
 * 结构化问答协调器（手机端）。
 *
 * 队列/超时/对端联动在 [AskUserBrokerCore]，本类只负责 Compose State 状态槽与草稿。
 */
object AskUserBroker : AskUserBrokerCore() {

    private var _pending by mutableStateOf<Request?>(null)
    val pending: Request? get() = _pending

    /** UI 输入区当前草稿。 */
    var draft by mutableStateOf("")

    override fun publishPending(request: Request?) {
        GlobalScope.launch(Dispatchers.Main) { _pending = request }
    }

    override fun currentPending(): Request? = _pending

    override fun onQueueCleared() {
        GlobalScope.launch(Dispatchers.Main) { draft = "" }
    }

    override fun logInfo(message: String) {
        AgentLogger.log("SYS", message)
    }
}
