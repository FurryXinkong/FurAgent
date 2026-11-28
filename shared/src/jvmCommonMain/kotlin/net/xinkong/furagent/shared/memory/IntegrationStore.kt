package net.xinkong.furagent.shared.memory

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * AI 整合的跨页面状态。
 *
 * 之前报告与 running 用 remember 存在 GovernanceTab 里，切到别的页面时该
 * composable 被销毁、rememberCoroutineScope 被取消，整合中断且报告丢失。
 * 这里用应用级作用域 + StateFlow：任务不随页面销毁，切回来仍能看到进度/报告。
 *
 * 阶段与进度可见、逐条决策结构化、一键回档。整合固定执行，无预览/取消。
 */
object IntegrationStore {
    enum class Phase { IDLE, AUDITING, APPLYING, DOCS, PROFILE, DONE, FAILED }

    data class State(
        val running: Boolean = false,
        val report: String = "",
        /** 每次成功完成 +1，UI 据此触发 refresh */
        val revision: Long = 0L,
        val phase: Phase = Phase.IDLE,
        val done: Int = 0,
        val total: Int = 0,
        /** 上一个完成的备份路径，供一键回档 */
        val backupPath: String = "",
        /** 逐条决策，供 UI diff 展示 */
        val decisions: List<MemoryConsolidator.Decision> = emptyList(),
    ) {
        val progress: Float get() = if (total > 0) done.toFloat() / total else 0f
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    // 应用级 scope：不绑定任何 composable 生命周期
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun current(): State = _state.value

    /**
     * 启动一次整合。block 接收 (更新阶段, 更新进度) 两个回调，返回完整结果。
     * 已在运行时忽略重复点击。
     */
    fun start(
        block: suspend (
            phase: (Phase) -> Unit,
            progress: (done: Int, total: Int) -> Unit,
        ) -> MemoryConsolidator.FullResult,
    ) {
        if (_state.value.running) return
        _state.value = State(running = true, report = "", phase = Phase.AUDITING)
        job = scope.launch {
            try {
                val result = block(
                    { p -> _state.value = _state.value.copy(phase = p) },
                    { d, t -> _state.value = _state.value.copy(done = d, total = t) },
                )
                val prev = _state.value
                _state.value = prev.copy(
                    running = false,
                    phase = Phase.DONE,
                    report = result.detail,
                    decisions = result.decisions,
                    backupPath = result.backupPath,
                    revision = prev.revision + 1,
                )
            } catch (e: CancellationException) {
                val prev = _state.value
                _state.value = prev.copy(running = false, phase = Phase.FAILED, report = "整合已中断")
            } catch (e: Throwable) {
                val prev = _state.value
                _state.value = prev.copy(
                    running = false, phase = Phase.FAILED,
                    report = net.xinkong.furagent.shared.i18n.Localization.t("ui.integration_failed", e.message ?: "")
                )
            } finally {
                job = null
            }
        }
    }

    /** 更新阶段（供 block 内部细粒度上报，如 DOCS / PROFILE）。 */
    fun phase(p: Phase) {
        if (_state.value.running) _state.value = _state.value.copy(phase = p)
    }

    /** 更新进度（供 block 内部细粒度上报）。 */
    fun progress(done: Int, total: Int) {
        if (_state.value.running) _state.value = _state.value.copy(done = done, total = total)
    }

    /**
     * 一键回档：把最近的 memory.json 备份覆盖回数据目录。
     * 只恢复记忆——docs / 画像各有独立备份（见 KnowledgeAdmin）。
     * @return 给用户展示的结果说明。
     */
    fun undoLastBackup(root: File): String {
        val path = _state.value.backupPath
        if (path.isBlank()) return "没有可用的备份"
        return try {
            val backup = File(path)
            if (!backup.isFile) return "备份文件不存在：$path"
            val target = MemoryRepository.file(root)
            backup.copyTo(target, overwrite = true)
            val prev = _state.value
            _state.value = prev.copy(revision = prev.revision + 1, phase = Phase.DONE, report = "已从备份恢复记忆")
            "已从备份恢复记忆"
        } catch (e: Throwable) {
            "恢复失败：${e.message ?: "未知错误"}"
        }
    }

    /** 页面重新可见时调用：提供读取，不自动改动状态。 */
    fun clear() {
        _state.value = State()
    }
}
