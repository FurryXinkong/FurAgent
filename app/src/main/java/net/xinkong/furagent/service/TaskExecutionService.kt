package net.xinkong.furagent.service

import net.xinkong.furagent.data.appPrefs

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.Session
import net.xinkong.furagent.shared.data.ChatMessage

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.core.AgentRunner
import net.xinkong.furagent.core.runAgentTurn
import net.xinkong.furagent.data.*
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.rules.TaskCheckpoint
import net.xinkong.furagent.shared.wake.WakeNext
import net.xinkong.furagent.shared.wake.WakeStore
import net.xinkong.furagent.shared.workbench.AgentWorkBoard
import net.xinkong.furagent.shared.workbench.WorkbenchBridge
import net.xinkong.furagent.superagent.AndroidSuperagent
import net.xinkong.furagent.system.NotificationHelper
import net.xinkong.furagent.system.ShizukuHelper
import net.xinkong.furagent.wake.AndroidWake
import net.xinkong.furagent.system.SpeechHelper
import net.xinkong.furagent.tools.ToolRegistry
import org.json.JSONObject
import kotlin.time.Duration.Companion.milliseconds

/**
 * 定时任务执行服务。
 *
 * 为什么需要
 *  TaskReceiver 是 BroadcastReceiver，goAsync() 只有 10 秒窗口。
 *  run_workflow / run_command 这类任务可能跑几分钟到几小时，必然超时被 KILL。
 *  用一个前台服务承载：
 *    - 无时长限制
 *    - 可持 WakeLock 防止 CPU 休眠
 *    - 用户可见进度（前台通知）
 *
 * 生命周期
 *  每次触发 startForegroundService → onCreate → onStartCommand(处理) →
 *  执行完 stopSelf。不在 AndroidManifest 里写 STOP 策略，由 Service 自管理。
 *
 * 并发保护
 *  taskJob?.isActive 判断：同一时间只跑一个任务。
 *  定时任务本身通常不会重叠（重叠的会被忽略 + 日志记录）。
 */
class TaskExecutionService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 9001
        private const val CHANNEL_ID = "furagent_task_exec"
        private const val CHANNEL_NAME = "定时任务执行"
        private const val WAKE_LOCK_TAG = "FurAgent:TaskExecution"

        /**
         * WakeLock 兜底超时：30 分钟。
         * 比 BroadcastReceiver 的 10 秒宽松得多，覆盖绝大多数 workflow / 长任务。
         * 万一 release 失败，超时后系统自动释放，避免泄漏。
         */
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        /** 定时任务 AI 结果回流广播：MainActivity 收到后刷新当前会话。 */
        const val ACTION_SCHEDULED_AGENT_RESULT =
            "net.xinkong.furagent.ACTION_SCHEDULED_AGENT_RESULT"

        // 朗读前的文本清洗（与 AgentRunner 保持一致）

        fun start(context: Context, originalIntent: Intent) {
            val intent = Intent(context, TaskExecutionService::class.java).apply {
                putExtras(originalIntent)
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "[定时任务] startForegroundService 失败：${e.describe}"
                )
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var taskJob: Job? = null
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, buildNotification("正在执行定时任务…"))
            foregroundStarted = true
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "[定时任务] startForeground 失败：${e.describe}"
            )
        }
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (taskJob?.isActive == true) {
            AgentLogger.log("SYS", "[定时任务] 已有任务在执行，忽略本次触发")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        taskJob = scope.launch {
            try {
                handleIntent(intent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "[定时任务] 未捕获异常：${e.describe}"
                )
            } finally {
                // 让通知至少显示 1 秒，避免秒级任务的通知疯狂闪烁
                withContext(NonCancellable) {
                    delay(1000L.milliseconds)
                }
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        if (foregroundStarted) {
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
        }
        super.onDestroy()
    }

    // 主逻辑（从 TaskReceiver 搬过来）

    private suspend fun handleIntent(intent: Intent) {
        val taskId = intent.getStringExtra("task_id")
        val fallbackAction = intent.getStringExtra("action") ?: "open_app"

        val storedTask: ScheduledTask? = if (taskId != null) {
            withContext(Dispatchers.IO) {
                ScheduleStore.list(this@TaskExecutionService).firstOrNull { it.id == taskId }
            }
        } else null

        // 动作名归一：旧任务/旧 intent 的 send_notification、run_cron 转为统一命名
        val action = ScheduleStore.normalizeAction(storedTask?.action ?: fallbackAction)
        val appName = storedTask?.appName ?: intent.getStringExtra("app_name").orEmpty()

        AgentLogger.log(
            "SYS",
            "[定时任务] 触发：task=${storedTask?.description ?: taskId} action=$action"
        )

        // 定时任务和 Agent 是两条独立前台服务，可能同时跑。
        // 不阻止并行（用户可能确实希望），但记一条日志，方便排查资源争抢。
        if (net.xinkong.furagent.core.AgentRunner.isRunning()) {
            AgentLogger.log(
                "SYS",
                "[定时任务] 警告：AgentRunner 正在执行任务，可能与定时任务争抢 CPU / IO。"
            )
        }

        // 禁用的任务直接跳过（正常情况下 setEnabled(false) 时已 cancel alarm，这里兜底）
        if (storedTask != null && !storedTask.enabled) {
            AgentLogger.log("SYS", "[定时任务] 任务已禁用，跳过：${storedTask.id.take(8)}")
            return
        }

        // 条件评估
        if (storedTask != null && storedTask.conditions.isNotEmpty()) {
            val result = withContext(Dispatchers.IO) {
                ScheduleStore.evaluateConditions(this@TaskExecutionService, storedTask)
            }
            if (!result.met) {
                if (storedTask.skipIfNotMet) {
                    AgentLogger.log("SYS", "[定时任务] 条件不满足，跳过本次：${result.reason}")
                    NotificationHelper.showGeneric(
                        this,
                        "任务已跳过",
                        "${storedTask.description.ifBlank { appName }}：${result.reason}"
                    )
                    rescheduleNext(storedTask)
                    return
                } else {
                    AgentLogger.log("SYS", "[定时任务] 条件不满足但已配置强制执行：${result.reason}")
                }
            }
        }

        // 更新前台通知，让用户看到在跑什么
        updateNotification("正在执行：${storedTask?.description?.ifBlank { action } ?: action}")

        when (action) {
            "run_command" -> executeCron(intent, storedTask, appName)
            "notify" -> executeNotification(intent, storedTask)
            "run_workflow" -> executeWorkflow(intent, storedTask)
            // run_agent 与 wake 一样进工作台：闹钟只排队，统一循环负责跑 agent。
            "run_agent" -> { enqueueScheduleAgent(intent, storedTask); drainWorkbench() }
            // 事件工作台优先：事件本身就是工作理由，先干完再判断是否开口。
            "wake" -> { enqueueWakeTrigger(); AndroidSuperagent.evaluateOnce(this); drainWorkbench() }
            "work_event" -> { AndroidSuperagent.evaluateOnce(this); drainWorkbench() }
            "run_tool" -> executeTool(intent, storedTask)
            else -> executeOpenApp(intent, storedTask, appName)
        }

        // 续排下次
        if (storedTask != null) {
            rescheduleNext(storedTask)
        }
    }

    /** 定时 run_agent 排成普通工作台工单，会话绑定写进工单本身。 */
    private fun enqueueScheduleAgent(intent: Intent, task: ScheduledTask?) {
        val prompt = task?.prompt?.ifBlank { null }
            ?: intent.getStringExtra("prompt").orEmpty().ifBlank { null }
        if (prompt == null) {
            NotificationHelper.showGeneric(this, "AI 任务未执行", "未提供 prompt")
            return
        }
        val stamp = System.currentTimeMillis() / 1000L
        WorkbenchBridge.submit(filesDir, WorkbenchBridge.Submit(
            source = AgentWorkBoard.SOURCE_TIMER,
            kind = "run_agent",
            title = task?.description?.ifBlank { "Scheduled agent task" } ?: "Scheduled agent task",
            detail = "Scheduled run_agent task",
            prompt = prompt,
            fingerprint = AgentWorkBoard.fingerprint(
                AgentWorkBoard.SOURCE_TIMER, "run_agent", "${task?.id ?: intent.hashCode()}|$stamp"
            ),
            priority = 5,
            action = AgentWorkBoard.ACTION_AGENT,
            sessionId = task?.sessionId.orEmpty()
        ))
    }

    /** 闹钟到点先排一张 wake 工单，剩下的交给统一工作循环。 */
    private fun enqueueWakeTrigger() {
        val stamp = System.currentTimeMillis() / 1000L
        WorkbenchBridge.submit(filesDir, WorkbenchBridge.Submit(
            source = AgentWorkBoard.SOURCE_TIMER,
            kind = "wake",
            title = "Scheduled wake pass",
            detail = "wake",
            prompt = "Run the passive wake pass for the bound session.",
            fingerprint = AgentWorkBoard.fingerprint(
                AgentWorkBoard.SOURCE_TIMER, "wake", "alarm|$stamp"
            ),
            priority = 10,
            action = AgentWorkBoard.ACTION_WAKE
        ))
    }

    /**
     * 事件工作台（移动端）：处理排队的环境事件。
     *
     * 桌面端由 AgentWorkLoop 常驻轮询；手机没有可靠的后台常驻权限，
     * 所以在 wake 服务被闹钟拉起时顺带 drain 一次队列——这就是移动端能做到的
     * 「醒来先看有没有活，有活先干活」。事件本身就是理由，不看作息时段、
     * 不判断值不值得打扰用户。执行深度与前台会话相同。
     */
    private suspend fun drainWorkbench() {
        val base = filesDir
        repeat(3) { // 一次服务启动最多处理 3 条，避免闹钟窗口被吃光
            if (AgentRunner.isRunning()) return
            val event = AgentWorkBoard.takeNext(base) ?: return
            AgentLogger.log("SYS", "[工作台] 处理事件 ${event.id}（${event.source}/${event.kind}）")

            if (event.action == AgentWorkBoard.ACTION_WAKE) {
                try {
                    executeWake()
                    AgentWorkBoard.complete(base, event.id, "wake pass finished")
                } catch (e: Exception) {
                    AgentWorkBoard.fail(base, event.id, e.describe, retry = true)
                }
                return@repeat
            }

            val settings = withContext(Dispatchers.IO) { SettingsStore.load(appPrefs()) }
            val profile = settings.currentProfile()
            if (profile == null || profile.apiKey.isBlank()) {
                AgentWorkBoard.fail(base, event.id, "no model configured")
                return
            }
            val schedule = withContext(Dispatchers.IO) { WakeStore.load(base) }
            val sessionId = event.sessionId.ifBlank { schedule.primarySessionId }
                .ifBlank { "workbench" }
            val session = withContext(Dispatchers.IO) { SessionStore.load(this@TaskExecutionService, sessionId) }
            val prompt = buildString {
                appendLine("[Work event ${event.id}] ${event.title}")
                if (event.detail.isNotBlank()) appendLine("[Detail] ${event.detail}")
                if (event.prompt.isNotBlank()) appendLine("[Task from rule] ${event.prompt}")
                TaskCheckpoint.load(base)?.let { cp ->
                    if (TaskCheckpoint.isFresh(cp)) appendLine(TaskCheckpoint.renderForPrompt(cp))
                }
                appendLine("Work quietly. Write SKIP on the last line if nothing is worth reporting.")
            }

            var finalHistory: List<ChatMessage> = emptyList()
            var errorText = ""
            try {
                runAgentTurn(
                    profile = profile,
                    history = session?.messages.orEmpty() + ChatMessage(role = "user", content = prompt),
                    maxTurns = settings.maxToolCallLoops.coerceAtLeast(1),
                    context = this@TaskExecutionService,
                    settings = settings,
                    cancelGen = 0L,
                    onHistoryChanged = { h -> finalHistory = h },
                    onThinking = { },
                    onError = { err -> errorText = err },
                    onReasoning = { },
                    onStreamChunk = { },
                    onStreamCommit = { },
                    onFinish = { },
                    sessionPrompt = session?.systemPrompt.orEmpty(),
                    sampling = session?.sampling
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AgentWorkBoard.fail(base, event.id, e.describe, retry = true)
                return
            }
            if (errorText.isNotBlank()) {
                AgentWorkBoard.fail(base, event.id, errorText, retry = true)
                return
            }

            val reply = finalHistory.lastOrNull {
                it.role == "assistant" && it.type == "text" && it.content.isNotBlank()
            }?.content?.trim().orEmpty()
            val parsed = WakeNext.parse(reply)
            TaskCheckpoint.updateFromOutput(base, sessionId, reply, note = "from mobile work event: ${event.title}")
            AgentWorkBoard.complete(base, event.id, parsed.text)
            withContext(Dispatchers.IO) { writeAgentResultToSession(sessionId, finalHistory) }
            AgentLogger.log("SYS", "[工作台] 事件 ${event.id} 已处理")
        }
    }

    /**
     * 作息唤醒：闹钟到点后跑一次。
     *
     * 与 run_agent 的差别只在开头和收尾：
     *  - 说什么由 [AndroidWake] 按同一份作息配置拼（环境 + 人格 + 最近说过的话）
     *  - 模型只回 SKIP 就什么都不做，也不记开口次数（钱花在判断上，不花在打扰上）
     *  - 说完立刻排下一次睡眠：手机没有"醒着窗口"，也不需要挂着连接等
     */
    private suspend fun executeWake() {
        val s = AndroidWake.schedule(this)
        if (!s.isAmbient()) {
            AndroidWake.cancel(this)
            return
        }
        val now = System.currentTimeMillis()

        if (!s.hasPrimary()) {
            AgentLogger.log("SYS", "[作息] 醒来但未绑定主对话，跳过")
            AndroidWake.reschedule(this)
            return
        }
        if (!AndroidWake.canSpeak(this, now)) {
            AgentLogger.log("SYS", "[作息] 醒来但没开口：${AndroidWake.skipReason(this, now)}")
            AndroidWake.reschedule(this)
            return
        }

        // AI 正在说话时冻结被动唤醒：开口会和正在生成的回复抢位置，
        // 且任务结束落盘会把唤醒消息覆盖掉。冻结后重置下次醒来，
        // 让 AI 说完话后下一轮再主动开口（applyNext 会重新设闹钟）。
        if (AgentRunner.isRunning()) {
            AndroidWake.applyNext(this, null, false, now)
            AgentLogger.log("SYS", "[作息] AI 正在说话，被动唤醒冻结并重置到下次醒来")
            return
        }

        val prefs = appPrefs()
        val settings = SettingsStore.load(prefs)
        val profile = settings.currentProfile()
        if (profile == null || profile.apiKey.isBlank()) {
            AgentLogger.log("ERR", "[作息] 未配置模型或 API Key，跳过本次唤醒")
            AndroidWake.reschedule(this)
            return
        }

        val sessionId = s.primarySessionId
        // 刚醒先缓一会儿再开口（配置里的 reply_delay_seconds）
        if (s.rhythm.replyDelaySeconds > 0) delay(s.rhythm.replyDelaySeconds * 1000L)
        val prompt = AndroidWake.buildPrompt(this, "睡够了", now)
        AgentLogger.log("SYS", "[作息] 醒来，准备开口（会话=$sessionId）")

        val baseHistory = withContext(Dispatchers.IO) {
            SessionStore.load(this@TaskExecutionService, sessionId)
        }?.messages.orEmpty()
        val history = baseHistory + ChatMessage(role = "user", content = prompt)
        var finalHistory: List<ChatMessage> = history
        var errorText = ""
        val session = withContext(Dispatchers.IO) {
            SessionStore.load(this@TaskExecutionService, sessionId)
        }
        val sessionPrompt = session?.systemPrompt ?: ""

        try {
            runAgentTurn(
                profile = profile,
                history = history,
                maxTurns = minOf(settings.maxToolCallLoops, 2).coerceAtLeast(1),
                context = this@TaskExecutionService,
                settings = settings,
                cancelGen = 0L,
                onHistoryChanged = { h -> finalHistory = h },
                onThinking = { },
                onError = { err -> errorText = err },
                onReasoning = { },
                onStreamChunk = { },
                onStreamCommit = { },
                onFinish = { },
                sessionPrompt = sessionPrompt,
                sampling = session?.sampling
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AgentLogger.log("ERR", "[作息] 异常：${e.describe}")
            AndroidWake.reschedule(this)
            return
        }

        if (errorText.isNotBlank()) {
            AgentLogger.log("ERR", "[作息] 失败：$errorText")
            AndroidWake.reschedule(this)
            return
        }

        val reply = finalHistory.lastOrNull {
            it.role == "assistant" && it.type == "text" && it.content.isNotBlank()
        }?.content?.trim().orEmpty()

        // NEXT_WAKE 是调度指令，不是发给对方的话。
        val parsed = net.xinkong.furagent.shared.wake.WakeNext.parse(reply)
        val textReply = parsed.text
        if (textReply.isBlank() || parsed.skip) {
            AgentLogger.log("SYS", "[作息] 醒来后决定不打扰，继续睡")
            if (parsed.hasDirective) AndroidWake.applyNext(this, parsed.seconds, parsed.never, now)
            else AndroidWake.reschedule(this)
            return
        }

        // 连发：像真人那样把话拆成几条，每条一个气泡。
        val lines = textReply.split('\n').map { it.trim() }.filter { it.isNotBlank() }
        val messages = if (s.rhythm.burst <= 1) {
            listOf(lines.joinToString(" ").take(s.report.maxChars))
        } else {
            lines.take(s.rhythm.burst).map { it.take(s.report.maxChars) }.filter { it.isNotBlank() }
        }.ifEmpty { listOf(textReply.take(s.report.maxChars)) }
        val text = messages.joinToString(" ")

        // 结构性去重：同一个场景里模型容易给出同一句话，这里比对实际文本。
        val recent = AndroidWake.recentSpoken(this, now).map { it.first }
        if (net.xinkong.furagent.shared.wake.WakeRepeat.isRepeat(text, recent) ||
            net.xinkong.furagent.shared.wake.WakeTopic.isTopicRepeat(text, recent)
        ) {
            AgentLogger.log("SYS", "[作息] 和上次说的是同一件事，这次跳过")
            AndroidWake.reschedule(this)
            return
        }

        // 写回主对话强制开启，保留上下文链。
        withContext(Dispatchers.IO) { writeAgentResultToSession(sessionId, finalHistory) }
        // 永远走一次：burst=1 时也要把最后一条里的 NEXT_WAKE 指令换成干净的消息，
        // 否则调度指令会残留在主对话历史里，既误导模型又让上下文变大。
        withContext(Dispatchers.IO) { appendBurstMessages(sessionId, messages) }
        sendBroadcast(
            Intent(ACTION_SCHEDULED_AGENT_RESULT).apply {
                setPackage(packageName)
                putExtra("session_id", sessionId)
            }
        )

        AndroidWake.markSpoke(this, now)
        AndroidWake.rememberSpoken(this, text, now)
        speakIfEnabled(s.report.tts, text)
        // 主动唤醒也走统一的「最终回复弹窗」开关，避免只有主动消息才弹窗。
        if (settings.notifyFinalReply) {
            NotificationHelper.showGeneric(this, "AI 已回复", text.take(200))
        }

        AgentLogger.log("SYS", "[作息] 已开口：${text.take(120)}")
        if (parsed.hasDirective) AndroidWake.applyNext(this, parsed.seconds, parsed.never, now)
        else AndroidWake.reschedule(this)
    }

    private suspend fun executeCron(intent: Intent, task: ScheduledTask?, appName: String) {
        val command = task?.command ?: intent.getStringExtra("command").orEmpty()
        if (command.isBlank()) return

        val out = withContext(Dispatchers.IO) {
            if (ShizukuHelper.isAvailable() && ShizukuHelper.hasPermission()) {
                ShizukuHelper.executeCommand(command, 60)
            } else null
        }

        if (out != null) {
            AgentLogger.log("SYS", "[定时任务] shell 结果：${out.take(500)}")
            NotificationHelper.showGeneric(this, "定时命令已执行", "$appName：${out.take(200)}")
        } else {
            NotificationHelper.showGeneric(this, "定时命令未执行", "Shizuku 不可用或无权限")
        }
    }

    private fun executeNotification(intent: Intent, task: ScheduledTask?) {
        val title = task?.notificationTitle?.ifBlank { null }
            ?: intent.getStringExtra("notification_title").orEmpty().ifBlank { "FurAgent 提醒" }
        val content = task?.notificationContent?.ifBlank { null }
            ?: intent.getStringExtra("notification_content").orEmpty().ifBlank { "定时任务已触发" }
        NotificationHelper.showGeneric(this, title, content)
        AgentLogger.log("SYS", "[定时任务] 已发送通知：$title")
    }

    private suspend fun executeWorkflow(intent: Intent, task: ScheduledTask?) {
        val name = task?.workflowName?.ifBlank { null }
            ?: intent.getStringExtra("workflow_name").orEmpty()
        if (name.isBlank()) {
            NotificationHelper.showGeneric(this, "工作流未执行", "未提供工作流名称")
            return
        }

        AgentLogger.log("SYS", "[定时任务] 开始执行工作流：$name")

        try {
            val prefs = appPrefs()
            val settings = SettingsStore.load(prefs)
            val args = JSONObject().apply {
                put("op", "run")
                put("name", name)
            }
            val result = withContext(Dispatchers.IO) {
                ToolRegistry.execute("workflow", args, this@TaskExecutionService, settings)
            }
            AgentLogger.log("SYS", "[定时任务] 工作流结果：${result.take(500)}")
            val summary = if (result.startsWith("失败")) result.take(200)
            else "执行完成，输出 ${result.length} 字符"
            NotificationHelper.showGeneric(this, "工作流已执行：$name", summary)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "[定时任务] 工作流执行异常：${e.describe}"
            )
            NotificationHelper.showGeneric(
                this,
                "工作流执行失败",
                "$name：${e.message ?: "未知错误"}"
            )
        }
    }

    /**
     * 能力对齐桌面 run_tool 动作执行：调用 ToolRegistry 里的任意工具。
     * 工具名来自 task.toolName，参数是 task.toolArgs（JSON 对象字符串）。
     */
    private suspend fun executeTool(intent: Intent, task: ScheduledTask?) {
        val toolName = task?.toolName?.takeIf { it.isNotBlank() }
            ?: intent.getStringExtra("tool_name")?.takeIf { it.isNotBlank() }
        if (toolName == null) {
            NotificationHelper.showGeneric(this, "工具任务未执行", "未提供工具名")
            return
        }
        val argsText = task?.toolArgs?.takeIf { it.isNotBlank() }
            ?: intent.getStringExtra("tool_args").orEmpty().ifBlank { "{}" }
        val args = try {
            JSONObject(argsText)
        } catch (e: Exception) {
            NotificationHelper.showGeneric(this, "工具任务失败", "参数不是合法 JSON")
            return
        }

        AgentLogger.log("SYS", "[定时任务] run_tool 开始：$toolName")
        try {
            val prefs = appPrefs()
            val settings = SettingsStore.load(prefs)
            val result = withContext(Dispatchers.IO) {
                ToolRegistry.execute(toolName, args, this@TaskExecutionService, settings)
            }
            AgentLogger.log("SYS", "[定时任务] 工具结果：${result.take(500)}")
            val summary = if (result.startsWith("失败")) result.take(200)
            else "执行完成，输出 ${result.length} 字符"
            NotificationHelper.showGeneric(this, "工具已执行：$toolName", summary)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "[定时任务] 工具执行异常：${e.describe}"
            )
            NotificationHelper.showGeneric(
                this,
                "工具执行失败",
                "$toolName：${e.message ?: "未知错误"}"
            )
        }
    }


    /**
     * 朗读 AI 回复。
     *
     * 与 AgentRunner.autoSpeakIfEnabled 保持一致的清洗规则：
     * 去掉 URL / 路径 / Markdown 符号，避免 TTS 念出 "https 冒号 斜杠斜杠"。
     */
    private fun speakIfEnabled(enabled: Boolean, text: String) {
        if (!enabled) return
        // 统一走 shared/util/SpeechCleaner，与桌面端完全同源
        val clean = net.xinkong.furagent.shared.util.SpeechCleaner.cleanForSpeech(text)
        if (clean.isBlank()) return

        // TTS 引擎可能还没初始化（进程被闹钟冷启动时 MainActivity 没跑过）
        if (!SpeechHelper.isReady()) {
            SpeechHelper.init(applicationContext)
            AgentLogger.log("SYS", "[定时任务] TTS 未就绪，已触发初始化，本次跳过朗读")
            return
        }
        val ok = SpeechHelper.speakSegmented(clean.take(500))
        AgentLogger.log(
            "SYS",
            if (ok) "[定时任务] 已朗读回复（${clean.length} 字）"
            else "[定时任务] 朗读失败"
        )
    }

    /**
     * 把本轮完整历史写回会话。
     *
     * 旧实现手写 sessions/$id.json，绕过了 SessionStore 的索引维护和
     * 500ms 节流，导致：会话列表的 messageCount / updatedAt 不更新、
     * 与聊天页并发写时互相覆盖。现在统一走 SessionStore.save。
     *
     * @return true 写入成功，false 会话不存在或写入失败
     */
    /**
     * 把连发的第 2..N 条追加成独立消息。
     *
     * writeAgentResultToSession 会把整轮历史写回去，其中包含模型那条完整回复；
     * 这里把它替换成第一条，再把剩下的按顺序补上，界面上看起来就是真人连发。
     */
    private fun appendBurstMessages(sessionId: String, messages: List<String>) {
        val session = SessionStore.load(this, sessionId) ?: return
        val list = session.messages.toMutableList()
        val lastIdx = list.indexOfLast { it.role == "assistant" && it.type == "text" && it.content.isNotBlank() }
        if (lastIdx >= 0) {
            list[lastIdx] = list[lastIdx].copy(content = messages.first())
        }
        for (i in 1 until messages.size) {
            list.add(ChatMessage(role = "assistant", content = messages[i], type = "text"))
        }
        SessionStore.save(
            this,
            session.copy(messages = list, updatedAt = System.currentTimeMillis())
        )
    }

    private fun writeAgentResultToSession(sessionId: String, history: List<ChatMessage>): Boolean {
        return try {
            val session: Session = SessionStore.load(this, sessionId) ?: run {
                AgentLogger.log("ERR", "[定时任务] 会话不存在，跳过写回：$sessionId")
                return false
            }
            SessionStore.save(
                this,
                session.copy(
                    messages = history,
                    updatedAt = System.currentTimeMillis()
                )
            )
            true
        } catch (e: Exception) {
            AgentLogger.log("ERR", "[定时任务] 写入会话结果失败：${e.describe}")
            false
        }
    }

    private fun executeOpenApp(intent: Intent, task: ScheduledTask?, appName: String) {
        val pkg = task?.packageName?.ifBlank { null }
            ?: intent.getStringExtra("package_name").orEmpty()
        if (pkg.isBlank()) return

        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent == null) {
            AgentLogger.log("ERR", "[定时任务] 找不到应用 $pkg")
            NotificationHelper.showTaskNotification(this, pkg, appName, "应用未安装")
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        var autoOpened = false
        if (Settings.canDrawOverlays(this)) {
            try {
                startActivity(launchIntent)
                autoOpened = true
            } catch (e: Exception) {
                AgentLogger.log("ERR", "[定时任务] 悬浮窗打开失败：${e.message}")
            }
        }
        if (!autoOpened && ShizukuHelper.isAvailable() && ShizukuHelper.hasPermission()) {
            if (ShizukuHelper.startActivityByPackage(pkg)) autoOpened = true
        }
        if (!autoOpened) {
            NotificationHelper.showTaskNotification(
                this,
                pkg,
                appName,
                "系统限制了后台启动，点击打开"
            )
        }
    }

    private suspend fun rescheduleNext(task: ScheduledTask) {
        val next = withContext(Dispatchers.IO) {
            ScheduleStore.calculateNextTrigger(task)
        }
        if (next != null) {
            val updated = task.copy(triggerTime = next)
            withContext(Dispatchers.IO) {
                // 性能 只改 triggerTime，不再 add() 全量重写整个 schedules.json
                ScheduleStore.updateTriggerTime(this@TaskExecutionService, task.id, next)
                ScheduleStore.scheduleAlarm(this@TaskExecutionService, updated)
            }
            AgentLogger.log(
                "SYS",
                "[定时任务] 已排下次：" + DateFormats.formatDateTime(next)
            )
        } else if (task.repeatMode == "cron") {
            // 体验优化 cron 非法：不删任务，日志 + 通知，让用户改
            AgentLogger.log(
                "ERR",
                "[定时任务] cron 表达式可能非法（${task.cronExpression}），已保留但暂停调度：${task.id.take(8)}"
            )
            NotificationHelper.showGeneric(
                this,
                "定时任务暂停",
                "「${task.description.ifBlank { task.id.take(8) }}」cron 表达式可能非法"
            )
        } else {
            withContext(Dispatchers.IO) {
                ScheduleStore.remove(this@TaskExecutionService, task.id)
            }
            AgentLogger.log("SYS", "[定时任务] 任务完成，已移除：${task.id}")
        }
    }

    // 前台通知

    private fun createChannel() {
        try {
            val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = net.xinkong.furagent.shared.i18n.Localization.t("ui.progress_notifications_for_scheduled_tasks")
                    setShowBadge(false)
                    enableVibration(false)
                    enableLights(false)
                }
                mgr.createNotificationChannel(ch)
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "[定时任务] 创建渠道失败：${e.describe}"
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, net.xinkong.furagent.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("FurAgent 定时任务")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) { }
    }

    // WakeLock

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            AgentLogger.log(
                "SYS",
                "[定时任务] WakeLock 已获取（超时 ${WAKE_LOCK_TIMEOUT_MS / 1000}s）"
            )
        } catch (e: Exception) {
            AgentLogger.log("ERR", "[定时任务] 获取 WakeLock 失败：${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                    AgentLogger.log("SYS", "[定时任务] WakeLock 已释放")
                }
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "[定时任务] 释放 WakeLock 失败：${e.describe}"
            )
        }
        wakeLock = null
    }
}