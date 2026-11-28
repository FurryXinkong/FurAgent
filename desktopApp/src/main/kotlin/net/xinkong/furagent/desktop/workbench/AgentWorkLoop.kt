package net.xinkong.furagent.desktop.workbench

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import net.xinkong.furagent.desktop.core.AgentRuntimeState
import net.xinkong.furagent.desktop.core.DesktopAgent
import net.xinkong.furagent.desktop.core.TaskScheduler
import net.xinkong.furagent.desktop.core.currentSessionId
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.data.DesktopSettings
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.DesktopNotifier
import net.xinkong.furagent.desktop.wake.WakeEngine
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.playbook.PathRecorder
import net.xinkong.furagent.shared.rules.TaskCheckpoint
import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.wake.WakeNext
import net.xinkong.furagent.shared.wake.WakeStore
import net.xinkong.furagent.shared.workbench.AgentWorkBoard

/**
 * 工作台工作循环：superagent 的「自己找活 → 干活 → 收工 → 等待新活」。
 *
 * 每次从 [AgentWorkBoard] 取一条事件，用完整 agent 轮次处理（工具深度与前台会话相同）；
 * 队列空了就阻塞等待，不轮询模型、不空转烧钱。事件在排队期间不会丢，忙时不抢占用户对话。
 */
object AgentWorkLoop {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var loopJob: Job? = null

    @Volatile
    private var running = false
    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        AgentWorkBoard.recoverInterrupted(DesktopPaths.dataDir())
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive && running) {
                // 用户正在对话时不抢占；事件仍留在队列里。
                if (AgentRuntimeState.snapshot().runningCount != 0) {
                    withTimeoutOrNull(1_000) { signal.receive() }
                    continue
                }
                val event = AgentWorkBoard.takeNext(DesktopPaths.dataDir())
                if (event == null) {
                    withTimeoutOrNull(1_000) { signal.receive() }
                    continue
                }
                work(event)
            }
        }
        DesktopLogger.info("WorkLoop", "事件工作台工作循环已启动")
    }

    fun stop() {
        running = false
        loopJob?.cancel()
        loopJob = null
    }

    /** 有新事件时立即唤醒循环，不必等 1 秒轮询窗口。 */
    fun signal() {
        signal.trySend(Unit)
    }

    private suspend fun work(event: AgentWorkBoard.WorkEvent) {
        val baseDir = DesktopPaths.dataDir()
        DesktopLogger.info("WorkLoop", "开始处理事件 ${event.id}（${event.source}/${event.kind}）")
        try {
            // 作息与定时统一为工作台工单：wake 动作走原来的醒来轮次，
            // 其它动作走完整 agent 轮次。同一条队列、同一个工作循环。
            if (event.action == AgentWorkBoard.ACTION_WAKE) {
                WakeEngine.runWakePassFromWorkbench(event.detail.ifBlank { event.title })
                AgentWorkBoard.complete(baseDir, event.id, "wake pass finished")
                DesktopLogger.info("WorkLoop", "事件 ${event.id} 的作息唤醒已完成")
                return
            }
            val settings = withContext(Dispatchers.IO) { DesktopSettings.load() }
            val schedule = withContext(Dispatchers.IO) { WakeStore.load(baseDir) }
            // 没绑唤醒主会话时用「用户此刻正在看的会话」，让事件工作台开箱可用。
            val sessionId = event.sessionId.ifBlank { schedule.primarySessionId }
                .ifBlank { currentSessionId() }
            if (sessionId.isBlank()) {
                AgentWorkBoard.fail(baseDir, event.id, "no session available for event work")
                return
            }
            val session = withContext(Dispatchers.IO) { DesktopSessionStore.load(sessionId) }
            val history = session?.messages.orEmpty()

            val prompt = buildString {
                appendLine("[Work event ${event.id}] ${event.title}")
                if (event.detail.isNotBlank()) appendLine("[Detail] ${event.detail}")
                if (event.prompt.isNotBlank()) appendLine("[Task from rule] ${event.prompt}")
                TaskCheckpoint.load(baseDir)?.let { cp ->
                    if (TaskCheckpoint.isFresh(cp)) appendLine(TaskCheckpoint.renderForPrompt(cp))
                }
                appendLine("Work quietly. Finish the task, then write SKIP on the last line if nothing is worth reporting.")
            }

            // 工作台干的活同样进执行路径经验：稳定后由 Playbook 固化成可复用工作流。
            val recorder = PathRecorder(event.prompt.ifBlank { event.title })
            val result = DesktopAgent.runTurn(
                settings = settings,
                history = history + ChatMessage(role = "user", content = prompt),
                onUpdate = { }, onThinking = { }, onError = { err ->
                    DesktopLogger.warn("WorkLoop", "事件 ${event.id} agent 报错：$err")
                },
                onReasoning = { }, onStream = { }, onStreamCommit = { },
                sessionPrompt = session?.systemPrompt.orEmpty(),
                sampling = session?.sampling,
                sessionId = sessionId,
                maxLoopsOverride = null, // 与前台会话相同的执行深度
                profileOverride = if (schedule.modelProfileId.isNotBlank())
                    settings.profiles.firstOrNull { it.id == schedule.modelProfileId } else null,
                recorder = recorder
            )
            recorder.persist(baseDir)

            val raw = result.lastOrNull {
                it.role == "assistant" && it.type == "text" && it.content.isNotBlank()
            }?.content?.trim().orEmpty()
            val parsed = WakeNext.parse(raw)

            TaskCheckpoint.updateFromOutput(baseDir, sessionId, raw, note = "from ${event.source} event: ${event.title}")
            AgentWorkBoard.complete(baseDir, event.id, parsed.text)

            if (parsed.text.isBlank() || parsed.skip) {
                DesktopLogger.info("WorkLoop", "事件 ${event.id} 已静默完成")
                return
            }
            TaskScheduler.pushAssistantMessage(sessionId, parsed.text)
            if (settings.notifyFinalReply) {
                DesktopNotifier.notify("AI 已完成工作", parsed.text.take(200))
            }
            DesktopLogger.info("WorkLoop", "事件 ${event.id} 已完成并回报")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DesktopLogger.warn("WorkLoop", "事件 ${event.id} 失败：${e.describe}")
            AgentWorkBoard.fail(baseDir, event.id, e.describe, retry = true)
        }
    }
}
