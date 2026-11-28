package net.xinkong.furagent.desktop.wake

import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.core.AgentRuntimeState
import net.xinkong.furagent.desktop.core.DesktopAgent
import net.xinkong.furagent.desktop.core.TaskScheduler
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.data.DesktopSettings
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.DesktopNotifier
import net.xinkong.furagent.desktop.system.DesktopSpeechHelper
import net.xinkong.furagent.desktop.system.native.Win32Native
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.wake.WakeCycle
import net.xinkong.furagent.shared.wake.WakeNext
import net.xinkong.furagent.shared.wake.WakePrompt
import net.xinkong.furagent.shared.wake.WakeRepeat
import net.xinkong.furagent.shared.wake.WakeSchedule
import net.xinkong.furagent.shared.wake.WakeStore
import net.xinkong.furagent.shared.wake.WakeTopic
import net.xinkong.furagent.shared.workbench.AgentWorkBoard
import net.xinkong.furagent.shared.workbench.WorkbenchBridge
import net.xinkong.furagent.desktop.workbench.AgentWorkLoop
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 作息引擎：让 AI 有自己的"睡—醒"节奏。
 *
 * 两种模式共用同一份状态机（[WakeCycle]）：
 *  - active（模式 A）：只有用户叫它才醒，引擎只负责在用户发消息时把它从睡眠里叫起来。
 *  - ambient（模式 B）：按作息自己睡、自己醒，醒来时看一眼环境，决定要不要开口。
 *
 * **连接模型（成本关键）**：睡着的时候不持有任何请求，只有一个 5 秒本地计时器。
 * 每次醒来是**独立的一轮 runTurn**：发出去、跑完、连接自然关闭（SSE 结束），
 * 不存在"挂着一个长连接等唤醒"。下一次醒来由计时器重新发起。
 *
 * **上下文模型（缓存关键）**：所有主动唤醒只读写**同一个主对话**（
 * [WakeSchedule.primarySessionId]），并且每次都用该会话**完整历史**作为上下文
 * （不做滑动窗口裁剪）。这样前缀稳定，prompt 缓存能命中；醒来产生的新消息追加在
 * 末尾，上下文自然增长，和真人聊天一样。
 *
 * 判定的准则是"值不值得打扰"，不是"能不能说"：安静时段、活动时段、冷却、每小时/每天
 * 预算、正在打字、全屏、敏感窗口黑名单、没什么可说（模型返回 SKIP）都会让它继续睡。
 */
object WakeEngine {

    private const val TICK_MS = 2_000L
    /** 未绑定主对话时只待命：没有"它自己"可判断的对象，空转睡醒没有意义。 */
    private const val STANDBY_EVENT = "待命：先绑定主对话，作息才开始"
    /** 未配置打字窗口时的兜底值（兼容旧 schedule.json）。 */
    private const val DEFAULT_TYPING_WINDOW_SECONDS = 8L
    private const val SPOKEN_KEEP = 20

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null

    /** 正在跑的醒来轮次：pause 时一并取消，避免停了之后又冒出一条消息。 */
    private var wakeJob: Job? = null

    @Volatile
    private var cycle: WakeCycle = WakeCycle(WakeSchedule.DEFAULT)

    /** 正在跑一次"醒来行为"。DesktopAgent 用它区分"用户说话"和"它自己醒"。 */
    @Volatile
    var inWakePass: Boolean = false
        private set

    @Volatile
    var lastEvent: String = ""
        private set

    fun configFile(): File = WakeStore.fileOf(DesktopPaths.dataDir())

    fun spokenFile(): File = WakeStore.spokenFileOf(DesktopPaths.dataDir())

    fun schedule(): WakeSchedule = cycle.schedule

    fun stateText(): String = cycle.stateText()

    fun init() {
        val loaded = load()
        cycle = WakeCycle(loaded)
        cycle.start()
        log("作息引擎启动")
        restartLoop()
    }

    fun shutdown() {
        loopJob?.cancel()
        loopJob = null
        wakeJob?.cancel()
        wakeJob = null
    }

    /** 配置文件不存在时写一份默认的，让用户知道有这个文件、能直接改。 */
    fun load(): WakeSchedule = runCatching { WakeStore.load(DesktopPaths.dataDir()) }
        .getOrElse {
            log("配置文件解析失败，沿用默认作息：${it.message}")
            WakeSchedule.DEFAULT
        }

    fun save(schedule: WakeSchedule): WakeSchedule {
        val result = runCatching { WakeStore.save(DesktopPaths.dataDir(), schedule) }
        val normalized = result.getOrElse {
            lastEvent = "作息配置写入失败，改动只在本次运行有效：${it.message}"
            log(lastEvent)
            schedule.normalized()
        }
        apply(normalized)
        return normalized
    }

    /** 只覆盖给出的键，其余保留（AI 改配置走这条，避免手写信噪点把整份配置冲掉）。 */
    fun patch(patchJson: String): WakeSchedule = save(schedule().patched(patchJson))

    /** 把某个会话设成唯一主对话：以磁盘配置为底稿，避免内存旧快照把绑定冲掉。 */
    fun bindSession(sessionId: String): WakeSchedule =
        save(load().copy(primarySessionId = sessionId.trim()))

    fun apply(schedule: WakeSchedule) {
        cycle.applySchedule(schedule)
        // 改配置是用户自己的操作，不需要在状态卡片/日志里回报一次。
    }

    fun pause() {
        wakeJob?.cancel()
        wakeJob = null
        cycle.pause()
        lastEvent = "已停用（只有你能叫醒它）"
        log(lastEvent)
    }

    fun resume() {
        cycle.resume()
        lastEvent = "已恢复作息"
        log(lastEvent)
    }

    /** 手动让它醒一次，并立刻跑一次醒来行为。 */
    fun wakeNow(reason: String = "你手动叫醒了它") {
        if (!schedule().isAmbient()) {
            lastEvent = "当前是主动唤醒模式，作息没在跑"
            log(lastEvent)
            return
        }
        if (cycle.isHeld) {
            lastEvent = "作息停着，先 resume 再唤醒"
            return
        }
        val woke = cycle.wakeNow(reason)
        if (!woke) {
            lastEvent = "它已经醒着了"
            return
        }
        lastEvent = "已唤醒（$reason）"
        log(lastEvent)
        launchWakePass(reason)
    }

    /**
     * 文件规则命中的入口：只负责把事件送进工作台。
     *
     * 事件本身就是工作理由，不走被动唤醒的 canSpeak 守卫；具体执行、执行深度、
     * 结果落盘与通知都由 AgentWorkLoop 统一处理，避免多处各跑一套工作轮次。
     */
    fun onFileEvent(rulePrompt: String, detail: String, matchedLines: List<String>) {
        // 文件事件不再自己跑 agent：统一进工作台排队，由 AgentWorkLoop 串行消费。
        // 这样忙时不会丢事件，也不会出现多个工作轮次抢同一个会话。
        val prompt = buildString {
            appendLine("Event detail: $detail")
            if (matchedLines.isNotEmpty()) {
                appendLine("Matched lines:")
                matchedLines.forEach { appendLine("- " + it.take(300)) }
            }
            if (rulePrompt.isNotBlank()) appendLine(rulePrompt)
        }
        val event = net.xinkong.furagent.shared.workbench.AgentWorkBoard.enqueue(
            baseDir = DesktopPaths.dataDir(),
            source = net.xinkong.furagent.shared.workbench.AgentWorkBoard.SOURCE_FILE,
            kind = "file_event",
            title = detail.take(200),
            detail = detail,
            prompt = prompt
        )
        if (event == null) {
            log("文件事件被去重，未重复排队：$detail")
            return
        }
        net.xinkong.furagent.desktop.workbench.AgentWorkLoop.signal()
        log("文件事件已排队 ${event.id}：$detail")
    }

    fun sleepNow() {
        if (!schedule().isAmbient()) {
            lastEvent = "当前是主动唤醒模式，作息没在跑"
            log(lastEvent)
            return
        }
        cycle.sleepNow("你让它去睡")
        lastEvent = "已入睡（这次睡 ${WakeSchedule.humanSeconds(cycle.lastSleepSeconds)}）"
        log(lastEvent)
    }

    /**
     * 用户发来消息。模式 A 靠这个"醒来"；模式 B 顺带说明它现在醒着。
     * 由 DesktopAgent 每轮开头调用。
     */
    fun onUserMessage() {
        if (cycle.onUserMessage()) {
            lastEvent = "被你叫醒"
        }
    }

    private fun restartLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("tick 异常：${e.describe}")
                }
                delay(TICK_MS)
            }
        }
    }

    private suspend fun tick() {
        // 关掉时不读空闲、不进状态机：待命状态下零成本
        val s = schedule()
        if (!s.isAmbient()) return
        // 没有主对话就没有醒来的对象：状态机整体待命，不再按代码区间空转睡醒。
        // 之前每几秒一条"未绑定主对话，跳过主动开口"就是这里没拦住造成的。
        if (!s.hasPrimary()) {
            if (lastEvent != STANDBY_EVENT) {
                lastEvent = STANDBY_EVENT
                log(lastEvent)
            }
            return
        }

        // 用户活动：离开够久就跟着睡，回来就跟着醒
        val idle = Win32Native.idleSeconds()
        if (idle >= 0 && schedule().sleep.followUserIdle) {
            val wasAsleep = cycle.state != WakeCycle.State.AWAKE
            if (cycle.onIdle(idle)) {
                lastEvent = "用户活动变化 → ${cycle.stateText()}"
                log(lastEvent)
            }
            if (wasAsleep && cycle.state == WakeCycle.State.AWAKE) launchWakePass("你回来了")
            // 休眠到点后必须继续 tick，否则状态机永不推进，出现「0 秒后醒」却一直不醒。
            if (cycle.state == WakeCycle.State.SLEEPING && wasAsleep && cycle.secondsToNext() > 0) return
        }

        when (val event = cycle.tick()) {
            is WakeCycle.Event.Woke -> {
                lastEvent = "醒来：${event.reason}（这次睡了 ${WakeSchedule.humanSeconds(cycle.lastSleepSeconds)}）"
                log(lastEvent)
                launchWakePass(event.reason)
            }

            is WakeCycle.Event.Slept -> {
                lastEvent = "入睡：${event.reason}"
                log(lastEvent)
            }

            null -> Unit
        }
    }

    /**
     * 醒来不再直接跑模型，而是排一张 ACTION_WAKE 工单。
     * 这样 wake、schedule、脚本事件共用同一队列、忙时不抢占、重启能恢复。
     */
    private fun launchWakePass(reason: String) {
        if (!schedule().isAmbient()) return
        val result = WorkbenchBridge.submit(DesktopPaths.dataDir(), WorkbenchBridge.Submit(
            source = AgentWorkBoard.SOURCE_TIMER,
            kind = "wake",
            title = "作息唤醒：$reason",
            detail = reason,
            prompt = "Run the passive wake pass for the bound session.",
            fingerprint = AgentWorkBoard.fingerprint(
                AgentWorkBoard.SOURCE_TIMER, "wake", "$reason|${System.currentTimeMillis() / 1000L}"
            ),
            priority = 10,
            action = AgentWorkBoard.ACTION_WAKE
        ))
        if (!result.queued) return
        AgentWorkLoop.signal()
        lastEvent = "醒来：$reason，已进工作台排队"
        log(lastEvent)
    }

    /** 工作台消费 ACTION_WAKE 工单时调用；保留原有作息判定与 NEXT_WAKE 写回。 */
    suspend fun runWakePassFromWorkbench(reason: String) {
        if (inWakePass) return
        runWakePass(reason)
    }

    /**
     * 醒来后做一件事：看一眼环境，交给模型判断要不要说话。
     *
     * 明确返回 SKIP 就什么都不做——这不是失败，是"没什么值得打扰的"。
     */
    private suspend fun runWakePass(reason: String) {
        val s = schedule()
        if (!s.isAmbient()) return
        val now = System.currentTimeMillis()

        // 没绑主对话就绝不主动开口：上下文散落在多个会话里既贵又让人对不上账。
        if (!s.hasPrimary()) {
            lastEvent = "未绑定主对话，跳过主动开口（wake op=bind_session 绑定当前会话）"
            log(lastEvent)
            return
        }

        if (!cycle.canSpeak(now)) {
            lastEvent = "醒来但没开口：${skipReason(s, now)}"
            log(lastEvent)
            return
        }

        // AI 正在对用户说话（任意会话在跑）时冻结被动唤醒：
        // 此时开口会和正在生成的回复抢位置，工作过程结束后落盘还会把它覆盖掉——
        // 用户看到的就是「唤醒说了两句然后消失」。
        // 冻结不消耗这次唤醒（不 markSpoke），并重置下次醒来时间，
        // 让 AI 说完话之后在下一轮主动再开口。
        if (AgentRuntimeState.snapshot().runningCount > 0) {
            cycle.applyNext(null, false, now)
            lastEvent = "AI 正在说话，被动唤醒冻结并重置到下次醒来"
            log(lastEvent)
            return
        }

        // 刚醒先缓一会儿再开口：这个「缓一下」就是配置里的 reply_delay_seconds。
        if (s.rhythm.replyDelaySeconds > 0) delay(s.rhythm.replyDelaySeconds * 1000L)

        val signals = WakeSignals.collect(s) { t -> log(t) }

        // 敏感窗口 / 全屏 / 正在打字：攒着，这一轮直接放过
        val guardReason = guardSkipReason(s, signals, now)
        if (guardReason != null) {
            lastEvent = "醒来但没开口：$guardReason"
            log(lastEvent)
            return
        }

        val prompt = buildPrompt(s, signals, reason, now)
        val settings = withContext(Dispatchers.IO) { DesktopSettings.load() }
        val sessionId = s.primarySessionId
        // 完整历史，不裁剪：前缀稳定才能命中 prompt 缓存。
        // 会话提示词也在这里读：它是它"是什么人"的唯一来源，作息配置不再复制一套人格。
        val session = withContext(Dispatchers.IO) { DesktopSessionStore.load(sessionId) }
        val history = session?.messages.orEmpty()
        val sessionPrompt = session?.systemPrompt.orEmpty()
        val profile = if (s.modelProfileId.isNotBlank()) {
            settings.profiles.firstOrNull { it.id == s.modelProfileId }
        } else null

        inWakePass = true
        val result = try {
            DesktopAgent.runTurn(
                settings = settings,
                history = history + ChatMessage(role = "user", content = prompt),
                onUpdate = { },
                onThinking = { },
                onError = { err -> log("醒来行为模型报错：$err") },
                onReasoning = { },
                onStream = { },
                onStreamCommit = { },
                sessionPrompt = sessionPrompt,
                sampling = session?.sampling,
                sessionId = sessionId,
                maxLoopsOverride = 2,
                profileOverride = profile
            )
        } finally {
            inWakePass = false
        }

        val rawReply = result.lastOrNull { it.role == "assistant" && it.type == "text" && it.content.isNotBlank() }
            ?.content?.trim().orEmpty()
        // NEXT_WAKE 只是调度指令，不是发给对方的话；先拆掉再判定与发送。
        val parsed = WakeNext.parse(rawReply)
        val reply = parsed.text
        if (reply.isBlank() || parsed.skip) {
            lastEvent = "醒来后决定不打扰（${WakeSignals.clock(now)}）"
            scheduleNextWake(parsed, s, now)
            log(lastEvent)
            return
        }

        // 连发：像真人那样把话拆成几条发出去，中间留一点打字间隔。
        val messages = splitMessages(reply, s.rhythm.burst, s.report.maxChars)
        if (messages.isEmpty()) {
            lastEvent = "醒来后没有可说的内容"
            log(lastEvent)
            return
        }
        val joined = messages.joinToString(" ")

        // 结构性去重：提示词约束不住"同一个场景得出同一个结论"，这里比对实际文本。
        // 重复就当作这次没什么新东西可说，不打扰、不计预算。
        val recent = recentSpoken(s, now).map { it.first }
        if (WakeRepeat.isRepeat(joined, recent) || WakeTopic.isTopicRepeat(joined, recent)) {
            lastEvent = "刚说过一样的话或同一个话题，这次不重复（${WakeSignals.clock(now)}）"
            log("作息唤醒去重：${joined.take(60)}")
            // 去重不打扰，但下次醒来仍交给 AI 的调度指令决定。
            scheduleNextWake(parsed, s, now)
            return
        }

        // 写回主对话强制开启：主动唤醒的话必须留一条链在会话里，否则上下文散、缓存不命中。
        for ((i, line) in messages.withIndex()) {
            TaskScheduler.pushAssistantMessage(sessionId, line)
            if (i < messages.lastIndex && s.rhythm.burstGapSeconds > 0) {
                delay(s.rhythm.burstGapSeconds * 1000L)
            }
        }
        if (s.report.tts) runCatching { DesktopSpeechHelper.speakSmart(joined) }
        // 主动发言也走统一的「最终回复弹窗」开关，避免只有主动消息才弹窗。
        if (settings.notifyFinalReply) {
            DesktopNotifier.notify("AI 已回复", joined.take(200))
        }

        rememberSpoken(joined, now)
        cycle.markSpoke(now)
        lastEvent = "已开口（${WakeSignals.clock(now)}）"
        scheduleNextWake(parsed, s, now)
        log("作息唤醒开口：${joined.take(120)}")
    }

    /**
     * 下次醒来由 AI 在这轮写的 NEXT_WAKE 决定；selfSchedule 关闭时才退回代码节奏。
     * 不打扰 / 去重 / 已开口三个出口都走这里，避免某条分支退化成等 awake 自然结束。
     */
    private fun scheduleNextWake(parsed: WakeNext.Parsed, s: WakeSchedule, now: Long) {
        if (!s.sleep.selfSchedule) return
        if (!parsed.hasDirective) log("这轮没写 NEXT_WAKE，按兜底区间安排下次醒来")
        val plan = cycle.applyNext(parsed.seconds, parsed.never, now)
        lastEvent = if (lastEvent.isBlank()) plan else "$lastEvent；$plan"
        log(plan)
    }

    private fun skipReason(s: WakeSchedule, now: Long): String = when {
        !s.inActiveHours(now) -> "不在活动时段"
        s.inQuietHours(now) -> "安静时段"
        else -> "冷却中或打扰预算用完"
    }

    private fun guardSkipReason(s: WakeSchedule, signals: WakeSignals.Snapshot, now: Long): String? {
        if (signals.blocked) return "前台是敏感窗口（${signals.process}）"
        if (s.guard.skipWhenFullscreen && signals.fullscreen) return "你正在全屏（游戏/放映）"
        // 最近有键鼠输入就算你在打字/聊天：窗口可在作息设置里调（默认 60 秒）。
        // 用全局空闲秒数而不是应用名匹配——正在别的 AI 会话里聊天也能覆盖。
        val typingWindow = s.guard.typingSleepSeconds.let {
            if (it > 0) it.toLong() else DEFAULT_TYPING_WINDOW_SECONDS
        }
        // 直接读全局空闲秒数，不依赖 Snapshot.idleSeconds（idle 信号关闭时它是 -1，守卫会失效）。
        val idleSec = Win32Native.idleSeconds()
        if (s.guard.skipWhenTyping && idleSec in 0 until typingWindow) {
            return "你正在打字/聊天（${typingWindow}s 内有输入）"
        }
        return null
    }

    private fun buildPrompt(
        s: WakeSchedule,
        signals: WakeSignals.Snapshot,
        reason: String,
        now: Long
    ): String = WakePrompt.build(
        schedule = s,
        envLines = WakeSignals.describeLines(signals),
        recentSpoken = recentSpoken(s, now).map { WakePrompt.recentLine(it.first, it.second) },
        reason = reason,
        nowMs = now
    )

    /**
     * 把模型的回复切成最多 [burst] 条短消息。
     *
     * 只有一条时把换行合并掉（避免一条被拆成碎句）；多条时按行拆，每行一条。
     */
    private fun splitMessages(text: String, burst: Int, maxChars: Int): List<String> {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()
        if (burst <= 1) return listOf(lines.joinToString(" ").take(maxChars))
        return lines.take(burst).map { it.take(maxChars) }.filter { it.isNotBlank() }
    }

    private fun rememberSpoken(text: String, now: Long) {
        runCatching {
            val arr = readSpoken()
            arr.put(JSONObject().put("at", now).put("text", text.take(200)))
            val keep = JSONArray()
            val from = maxOf(0, arr.length() - SPOKEN_KEEP)
            for (i in from until arr.length()) keep.put(arr.get(i))
            val f = spokenFile()
            f.parentFile?.mkdirs()
            f.writeText(keep.toString(2), Charsets.UTF_8)
        }.onFailure { log("记录已说过的话失败：${it.message}") }
    }

    private fun recentSpoken(s: WakeSchedule, now: Long): List<Pair<String, Long>> {
        val arr = readSpoken()
        val cutoff = now - s.memory.avoidRepeatHours * 3600_000L
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val at = o.optLong("at", 0L)
            val text = o.optString("text", "")
            if (at >= cutoff && text.isNotBlank()) text to at else null
        }
    }

    private fun readSpoken(): JSONArray = runCatching {
        val f = spokenFile()
        if (!f.isFile) JSONArray() else JSONArray(f.readText())
    }.getOrElse { JSONArray() }

    /** 设置面板要一次取全的只读快照（避免 UI 各处零散读文件）。 */
    data class UiState(
        val schedule: WakeSchedule,
        val stateText: String,
        val nextChangeAt: Long,
        val lastSleepSeconds: Int,
        val speaksLastHour: Int,
        val speaksLastDay: Int,
        val lastEvent: String,
        val configPath: String,
        val primaryTitle: String
    )

    // 面板每秒刷新一次状态，会话标题只在绑定变化时才读盘（会话 JSON 可能很大）。
    private var cachedPrimaryId: String = ""
    private var cachedPrimaryTitle: String = ""

    private fun primaryTitle(id: String): String {
        if (id.isBlank()) return ""
        if (id == cachedPrimaryId) return cachedPrimaryTitle
        cachedPrimaryId = id
        cachedPrimaryTitle = runCatching { DesktopSessionStore.load(id)?.title }.getOrNull().orEmpty()
        return cachedPrimaryTitle
    }

    fun uiState(): UiState {
        val s = schedule()
        val now = System.currentTimeMillis()
        val title = primaryTitle(s.primarySessionId)
        return UiState(
            schedule = s,
            stateText = cycle.stateText(now),
            nextChangeAt = cycle.nextChangeAt,
            lastSleepSeconds = cycle.lastSleepSeconds,
            speaksLastHour = cycle.speaksLastHour(now),
            speaksLastDay = cycle.speaksLastDay(now),
            lastEvent = lastEvent,
            configPath = configFile().absolutePath,
            primaryTitle = title
        )
    }

    /** 解除主对话绑定：没绑定时引擎不主动开口。 */
    fun unbindSession(): WakeSchedule {
        val next = save(load().copy(primarySessionId = ""))
        lastEvent = "已解除主对话绑定"
        log(lastEvent)
        return next
    }

    fun statusText(): String {
        val s = schedule()
        val now = System.currentTimeMillis()
        return buildString {
            append("作息配置：").append(configFile().absolutePath).append('\n')
            append("设置：").append(s.summary(now)).append('\n')
            append("当前状态：").append(cycle.stateText(now))
            if (cycle.lastSleepSeconds > 0) append("，上次睡了 ").append(WakeSchedule.humanSeconds(cycle.lastSleepSeconds))
            append('\n')
            val primary = if (s.hasPrimary()) {
                val title = runCatching { DesktopSessionStore.load(s.primarySessionId)?.title }.getOrNull()
                "${s.primarySessionId}${if (title.isNullOrBlank()) "" else "（$title）"}"
            } else {
                "未绑定 —— 用 wake(op=bind_session) 把当前会话设成主对话"
            }
            append("主对话：").append(primary).append('\n')
            append("本次已开口：").append(cycle.speaksLastHour(now)).append(" 次/小时，")
            append(cycle.speaksLastDay(now)).append(" 次/天")
            append("（上限 ").append(s.budget.perHour).append('/').append(s.budget.perDay).append("）\n")
            val idle = Win32Native.idleSeconds()
            if (idle >= 0) append("用户空闲：").append(WakeSignals.idleText(idle)).append('\n')
            val win = Win32Native.foregroundWindow()
            if (win != null) {
                append("前台窗口：").append(win.process).append(" — ").append(win.title.take(80))
                if (s.isBlockedWindow(win.process, win.title)) append("（敏感窗口，会静默）")
                append('\n')
            }
            if (lastEvent.isNotBlank()) append("最近事件：").append(lastEvent)
        }.trimEnd()
    }

    private fun log(msg: String) {
        DesktopLogger.info("Wake", msg)
    }
}
