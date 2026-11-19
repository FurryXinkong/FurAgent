package net.xinkong.furagent.shared.memory

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AI 一键整合的跨页面状态。
 *
 * 之前报告与 running 用 remember 存在 GovernanceTab 里，切到别的页面时该
 * composable 被销毁、rememberCoroutineScope 被取消，整合中断且报告丢失。
 * 这里用应用级作用域 + StateFlow：任务不随页面销毁，切回来仍能看到进度/报告。
 */
object IntegrationStore {
    data class State(
        val running: Boolean = false,
        val report: String = "",
        /** 每次成功完成 +1，UI 据此触发 refresh */
        val revision: Long = 0L
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    // 应用级 scope：不绑定任何 composable 生命周期
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun current(): State = _state.value

    /** 启动一次整合。block 返回报告文本；已在运行时忽略重复点击。 */
    fun start(block: suspend () -> String) {
        if (_state.value.running) return
        _state.value = State(running = true, report = "")
        scope.launch {
            try {
                val text = block()
                val prev = _state.value
                _state.value = prev.copy(running = false, report = text, revision = prev.revision + 1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val prev = _state.value
                _state.value = prev.copy(
                    running = false,
                    report = net.xinkong.furagent.shared.i18n.Localization.t("ui.integration_failed", e.message ?: "")
                )
            }
        }
    }

    /** 页面重新可见时调用：把正在运行的任务重新标记为完成前的状态不需要，仅提供读取。 */
    fun clear() {
        _state.value = State()
    }
}
