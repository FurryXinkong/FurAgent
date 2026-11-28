package net.xinkong.furagent.desktop.workbench

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.DesktopPlatform
import net.xinkong.furagent.desktop.system.ProcUtil
import net.xinkong.furagent.shared.rules.FileEventRules
import net.xinkong.furagent.shared.rules.RuleStore
import net.xinkong.furagent.shared.workbench.AgentWorkBoard

/**
 * 进程事件采集：把「某个进程出现 / 消失」变成工作台事件。
 *
 * 与文件事件一样由 AI 写规则（source=process, event=process_appeared/process_exited）。
 * 快照差分而不是每次全量上报；第一次扫描只建立基线，避免把系统里所有进程当成「刚出现」。
 */
object ProcessWatcher {

    private const val DEFAULT_INTERVAL_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null

    @Volatile
    private var running = false
    val isRunning: Boolean get() = running

    @Volatile
    private var previous: Set<String> = emptySet()

    fun start(intervalMs: Long = DEFAULT_INTERVAL_MS) {
        if (running) return
        running = true
        previous = emptySet()
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive && running) {
                try {
                    scanOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DesktopLogger.warn("ProcessWatcher", "扫描异常：${e.message}")
                }
                delay(intervalMs.coerceAtLeast(1000))
            }
        }
        DesktopLogger.info("ProcessWatcher", "进程事件监视已启动（${intervalMs}ms）")
    }

    fun stop() {
        running = false
        loopJob?.cancel()
        loopJob = null
    }

    /** 扫描一次；暴露给工具与测试。 */
    @Synchronized
    fun scanOnce() {
        val rules = RuleStore.loadRules(DesktopPaths.dataDir())
            .filter { it.enabled && it.source == "process" }
        if (rules.isEmpty()) {
            // 没有规则时仍维护基线，避免用户刚加规则就把历史进程当成新事件。
            previous = currentProcesses()
            return
        }
        val now = currentProcesses()
        val baseline = previous
        previous = now
        if (baseline.isEmpty()) return // 第一次只建基线

        for (name in now - baseline) dispatch(name, appeared = true, rules)
        for (name in baseline - now) dispatch(name, appeared = false, rules)
    }

    private fun dispatch(name: String, appeared: Boolean, rules: List<FileEventRules.Rule>) {
        val hits = FileEventRules.evaluateProcess(name, appeared, rules)
        for (hit in hits) {
            val rule = hit.rule
            val event = AgentWorkBoard.enqueue(
                baseDir = DesktopPaths.dataDir(),
                source = AgentWorkBoard.SOURCE_PROCESS,
                kind = if (appeared) "process_appeared" else "process_exited",
                title = "Process ${if (appeared) "started" else "exited"}: $name",
                detail = hit.detail,
                prompt = rule.prompt,
                fingerprint = AgentWorkBoard.fingerprint(
                    AgentWorkBoard.SOURCE_PROCESS, rule.id, name
                )
            ) ?: continue
            AgentWorkLoop.signal()
            DesktopLogger.info("ProcessWatcher", "进程规则命中：${rule.id} → ${event.id}")
            RuleStore.saveRules(
                DesktopPaths.dataDir(),
                RuleStore.loadRules(DesktopPaths.dataDir()).map {
                    if (it.id == rule.id) it.markFired(System.currentTimeMillis()) else it
                }
            )
        }
    }

    private fun currentProcesses(): Set<String> {
        val cmd = if (DesktopPlatform.isWindows)
            listOf("tasklist", "/FO", "CSV", "/NH")
        else listOf("ps", "-A", "-o", "comm=")
        val out = ProcUtil.runCapture(cmd, timeoutSec = 6)?.stdout ?: return emptySet()
        return out.lineSequence()
            .map { line ->
                val name = if (DesktopPlatform.isWindows)
                    line.trim().removePrefix("\"").substringBefore("\",")
                else line.trim()
                name.lowercase()
            }
            .filter { it.isNotBlank() && it.length <= 200 }
            .toSet()
    }
}
