package net.xinkong.furagent.desktop.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.data.ScheduleStore
import net.xinkong.furagent.desktop.data.ScheduledTask
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.DesktopNotifier
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.desktop.workbench.AgentWorkLoop
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.workbench.AgentWorkBoard
import net.xinkong.furagent.shared.workbench.WorkbenchBridge
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

/**
 * 桌面端定时任务调度器。
 *
 * 与 Android 不同：没有系统 AlarmManager，自己每秒轮询。
 * 好处是可以做到秒级精度，且条件评估非常灵活。
 *
 * 关键设计：
 *  - 单例 object，App 生命周期内一直运行
 *  - 每秒 tick 一次，检查所有到期任务
 *  - 条件评估放 Dispatchers.IO，避免阻塞主 loop
 *  - 同一任务并发保护：runningIds 集合
 *  - 执行超时保护：每个任务最多 10 分钟
 *  - ScheduleStore 读写全部走 Dispatchers.IO，不阻塞 tick
 *
 */
object TaskScheduler {

    private const val TICK_INTERVAL_MS = 1000L
    private const val TASK_TIMEOUT_MS = 10 * 60 * 1000L

    /**
     * run_agent 写回会话后的 UI 刷新事件。
     * Main 里 collect：当前会话直接注入消息，同时刷新侧栏会话列表。
     */
    data class AgentResultEvent(val sessionId: String, val message: ChatMessage)

    private val _agentResults = MutableSharedFlow<AgentResultEvent>(extraBufferCapacity = 8)
    val agentResults: SharedFlow<AgentResultEvent> = _agentResults.asSharedFlow()


    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var loopJob: Job? = null

    private val runningIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var lastTickAt: Long = 0L
        private set

    @Volatile
    var totalExecutions: Long = 0L
        private set

    fun start() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("tick 异常：${e.describe}")
                }
                delay(TICK_INTERVAL_MS.milliseconds)
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
    }

    fun isRunning(): Boolean = loopJob?.isActive == true

    // 核心 tick

    private suspend fun tick() {
        lastTickAt = System.currentTimeMillis()
        val now = lastTickAt

        val tasks = withContext(Dispatchers.IO) { ScheduleStore.list() }
        if (tasks.isEmpty()) return

        val pendingUpdates = mutableListOf<ScheduledTask>()
        val pendingDeletes = mutableListOf<String>()

        for (task in tasks) {
            if (!task.enabled) continue
            if (task.triggerTime > now) continue
            if (task.id in runningIds) continue

            // 条件评估放 IO 线程（可能触发外部命令）
            val condResult = withContext(Dispatchers.IO) {
                ScheduleStore.evaluateConditions(task)
            }

            val label = task.description.ifBlank { task.id.take(8) }

            if (!condResult.met && task.skipIfNotMet) {
                log("跳过「$label」：${condResult.reason}")
                val next = ScheduleStore.calculateNextTrigger(task)
                if (next != null) {
                    pendingUpdates.add(task.copy(triggerTime = next))
                } else if (task.repeatMode == "cron") {
                    // 体验优化 cron 非法：不再静默删任务，改成日志 + 通知，让用户自己改
                    DesktopLogger.warn(
                        "Schedule",
                        "任务「$label」cron 表达式可能非法（${task.cronExpression}），已保留但暂停调度"
                    )
                } else {
                    pendingDeletes.add(task.id)
                }
                continue
            }

            // 派发执行
            runningIds.add(task.id)
            scope.launch {
                // 超时 kill 不能用 withTimeout：
                //   withTimeout 只 cancel 协程，而 DesktopTools.executeCommand 内部
                //   的 Process.waitFor(30s) 是 Java 阻塞调用，不响应协程 cancel，
                //   要等它自然结束才抛 CancellationException —— 那时工具早跑完了，kill 晚了。
                // 正解：独立 timer 协程，到点先 TaskRuntime.cancelBySession 触发
                //   destroyForcibly + taskkill（阻塞读立即返回），再 cancel 主协程。
                val taskJob = currentCoroutineContext()[Job]
                val timeoutJob = launch {
                    try {
                        delay(TASK_TIMEOUT_MS.milliseconds)
                        log("任务执行超时（${TASK_TIMEOUT_MS / 1000}s）：${task.id}")
                        TaskRuntime.cancelBySession("schedule_${task.id}")
                        taskJob?.cancel()
                    } catch (_: CancellationException) {
                    } catch (e: Exception) {
                        log("超时 kill 异常：${e.describe}")
                    }
                }
                try {
                    executeTask(task)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("任务执行异常：${e.describe}")
                } finally {
                    timeoutJob.cancel()
                    // 兜底清理：正常结束路径下 withTask 的 finally 已移除 task；
                    // cancel 路径下 timer 已 kill 过。这里再调一次防御残留子进程。
                    try { TaskRuntime.cancelBySession("schedule_${task.id}") } catch (_: Exception) { }
                    runningIds.remove(task.id)
                    totalExecutions++
                }
            }

            // 立即排下次（避免下一秒重复触发）
            val next = ScheduleStore.calculateNextTrigger(task)
            if (next != null) {
                pendingUpdates.add(task.copy(triggerTime = next))
            } else if (task.repeatMode == "cron") {
                // cron 非法：不删，只日志
                DesktopLogger.warn(
                    "Schedule",
                    "任务「$label」cron 表达式可能非法（${task.cronExpression}），保留但不排下次"
                )
            } else {
                pendingDeletes.add(task.id)
            }
        }

        if (pendingUpdates.isNotEmpty() || pendingDeletes.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                ScheduleStore.batchUpdate(pendingUpdates, pendingDeletes)
            }
        }
    }

    // 任务执行

    private suspend fun executeTask(task: ScheduledTask) {
        log("触发「${task.description.ifBlank { task.id.take(8) }}」action=${task.action}")

        when (task.action) {
            "notify" -> {
                DesktopNotifier.notify(
                    task.notificationTitle.ifBlank { "FurAgent 提醒" },
                    task.notificationContent.ifBlank { task.description }
                )
            }

            "run_tool" -> {
                if (task.toolName.isBlank()) {
                    log("run_tool 缺少 toolName")
                    return
                }
                val args = try {
                    if (task.toolArgs.isBlank()) JSONObject()
                    else JSONObject(task.toolArgs)
                } catch (e: Exception) {
                    log("toolArgs 解析失败：${e.message}")
                    return
                }
                // sessionId 用 schedule_ 前缀：超时 timer 到点后调 cancelBySession
                // 精确 kill 本任务启动的进程，不会误杀用户手动的会话工具。
                val result = DesktopTools.execute(task.toolName, args.toString(), sessionId = "schedule_${task.id}")
                log("工具 ${task.toolName} 结果：${result.output.take(200)}")
                if (!result.success) {
                    DesktopNotifier.notify(
                        "任务执行失败",
                        "${task.description.ifBlank { task.toolName }}：${result.output.take(150)}"
                    )
                }
            }

            "run_workflow" -> {
                if (task.workflowName.isBlank()) {
                    log("run_workflow 缺少 workflowName")
                    return
                }
                // 工具名是 "workflow"（WorkflowTools 注册名），
                // 旧代码写 "run_workflow" 会返回「未知工具」，功能完全不可用。
                val args = JSONObject().apply {
                    put("op", "run")
                    put("name", task.workflowName)
                }
                // sessionId 用 schedule_ 前缀，超时可精确取消本任务启动的工具
                val result = DesktopTools.execute("workflow", args.toString(), sessionId = "schedule_${task.id}")
                log("工作流 ${task.workflowName} 结果：${result.output.take(200)}")
                if (!result.success) {
                    DesktopNotifier.notify(
                        "工作流执行失败",
                        "${task.workflowName}：${result.output.take(150)}"
                    )
                }
            }

            "open_app" -> {
                if (task.appPath.isBlank()) {
                    log("open_app 缺少 appPath")
                    return
                }
                // 工具名是 "apps"（AppTools 注册名），
                // 旧代码写 "open_app" 会返回「未知工具」，功能完全不可用。
                val args = JSONObject().apply {
                    put("op", "open")
                    put("path", task.appPath)
                }
                // sessionId 用 schedule_ 前缀，超时可精确取消本任务启动的工具
                val result = DesktopTools.execute("apps", args.toString(), sessionId = "schedule_${task.id}")
                log("打开应用结果：${result.output.take(200)}")
                if (!result.success) {
                    DesktopNotifier.notify(
                        "打开应用失败",
                        "${task.appPath}：${result.output.take(150)}"
                    )
                }
            }

            "run_command" -> {
                if (task.command.isBlank()) {
                    log("run_command 缺少 command")
                    return
                }
                val args = JSONObject().apply {
                    put("command", task.command)
                    put("timeout", 60)
                }
                // sessionId 用 schedule_ 前缀，超时可精确取消本任务启动的工具
                val result = DesktopTools.execute("execute_command", args.toString(), sessionId = "schedule_${task.id}")
                log("命令结果：${result.output.take(200)}")
            }

            "run_agent" -> enqueueScheduleAgent(task)

            else -> log("未知 action：${task.action}")
        }
    }

    /**
     * 定时 run_agent 排进工作台：和 wake、脚本事件共用同一执行链。
     * 会话绑定随工单走，结果由工作循环写回同一个会话。
     */
    private fun enqueueScheduleAgent(task: ScheduledTask) {
        if (task.prompt.isBlank()) {
            log("run_agent 缺少 prompt")
            return
        }
        val result = WorkbenchBridge.submit(
            net.xinkong.furagent.desktop.data.DesktopPaths.dataDir(),
            WorkbenchBridge.Submit(
                source = AgentWorkBoard.SOURCE_TIMER,
                kind = "run_agent",
                title = task.description.ifBlank { "Scheduled agent task" },
                detail = "Scheduled run_agent task",
                prompt = task.prompt,
                fingerprint = AgentWorkBoard.fingerprint(
                    AgentWorkBoard.SOURCE_TIMER, "run_agent",
                    "${task.id}|${System.currentTimeMillis() / 1000L}"
                ),
                priority = 5,
                action = AgentWorkBoard.ACTION_AGENT,
                sessionId = task.sessionId
            )
        )
        if (result.queued) AgentWorkLoop.signal()
    }


    /**
     * 外部主动消息写回会话（作息唤醒等）。
     * 复用 run_agent 的同一条回流通道：落盘 + 通知 UI 立即显示。
     */
    suspend fun pushAssistantMessage(
        sessionId: String,
        content: String,
        type: String = "agent_interject"
    ): Boolean {
        if (sessionId.isBlank() || content.isBlank()) return false
        val session = withContext(Dispatchers.IO) { DesktopSessionStore.load(sessionId) } ?: return false
        val msg = ChatMessage(role = "assistant", content = content, type = type)
        withContext(Dispatchers.IO) {
            DesktopSessionStore.save(
                session.copy(messages = session.messages + msg, updatedAt = System.currentTimeMillis())
            )
        }
        _agentResults.tryEmit(AgentResultEvent(sessionId, msg))
        return true
    }

    private fun log(msg: String) {
        DesktopLogger.info("TaskScheduler", msg)
    }
}