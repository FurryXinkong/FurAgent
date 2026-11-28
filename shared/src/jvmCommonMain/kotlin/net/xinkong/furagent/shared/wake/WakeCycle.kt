package net.xinkong.furagent.shared.wake

/**
 * 作息状态机：睡 → 醒 → 睡。所有时间与随机源都可注入，方便测试。
 *
 * 这一层只做"什么时候该醒/该睡/能不能开口"的判定，不碰网络、不碰 UI，
 * 所以能完整地跑单元测试；真正说话的部分在桌面端的 WakeEngine / 手机端的 AndroidWake。
 *
 * 时间单位统一是**毫秒**，配置里的秒在这里乘 1000 —— 这样测试能直接把时钟拨快，
 * 不用等真的过 30 秒。
 *
 * **睡眠时长是随机数**：每次入睡重新在配置区间里摇一次（[WakeSchedule.SleepSpec.prefer]
 * 决定偏短/偏长）。摇完就把 nextChangeAt 定下来，中间不做事、不占连接 ——
 * 睡着的这段时间没有任何网络请求，醒来是全新的一轮对话。
 *
 * 状态语义：
 *  - SLEEPING：不打扰。到 nextChangeAt 醒来。
 *  - AWAKE：醒着。这段时间里可以搭话、可以响应用户；到 nextChangeAt 再睡。
 *  - PAUSED：用户明确停掉，或 AI 自己说"暂时不想回来"。
 *    这是一个粘滞状态：用户继续说话不会把它偷偷解开，只有显式 resume 才恢复作息。
 */
class WakeCycle(
    schedule: WakeSchedule = WakeSchedule.DEFAULT,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val random: () -> Double = { Math.random() }
) {

    enum class State { SLEEPING, AWAKE, PAUSED }

    sealed class Event {
        data class Woke(val reason: String) : Event()
        data class Slept(val reason: String) : Event()
    }

    var schedule: WakeSchedule = schedule.normalized()
        private set

    var state: State = State.PAUSED
        private set

    /** 下一次状态切换的时间点。PAUSED 时为 0。 */
    var nextChangeAt: Long = 0L
        private set

    var lastWakeAt: Long = 0L
        private set

    var lastSleepAt: Long = 0L
        private set

    var lastSpokeAt: Long = 0L
        private set

    /** 最近一次醒来的原因，写进提示词让模型知道自己是"被叫醒"还是"睡够了"。 */
    var wakeReason: String = ""
        private set

    /** 上一次睡眠摇到的秒数，给状态面板和日志看"这次睡了多久"。 */
    var lastSleepSeconds: Int = 0
        private set

    private var started = false

    /**
     * 显式停过。用户接着发消息只是普通聊天，不能顺手把作息重新开起来 ——
     * 之前"pause 没真的停住"就是这个原因：onUserMessage 把 PAUSED 改成了 AWAKE。
     */
    private var held = false
    private var pauseReason = ""

    val isHeld: Boolean get() = held

    /** 因为"用户离开"而睡下——这类睡眠在用户回来时应该跟着醒。 */
    private var sleptForIdle = false

    /** 主动开口的时间戳，用于每小时/每天预算。 */
    private val speakLog = ArrayDeque<Long>()

    fun applySchedule(next: WakeSchedule, now: Long = clock()) {
        val wasAmbient = schedule.isAmbient()
        if (held) {
            schedule = next.normalized()
            state = State.PAUSED
            nextChangeAt = 0L
            return
        }
        schedule = next.normalized()
        if (!schedule.isAmbient()) {
            state = State.PAUSED
            nextChangeAt = 0L
            return
        }
        if (!wasAmbient || state == State.PAUSED) start(now)
        else if (nextChangeAt <= 0L) {
            if (state == State.SLEEPING) planSleep(now) else planAwake(now)
        }
    }

    fun start(now: Long = clock()) {
        if (held) {
            state = State.PAUSED
            nextChangeAt = 0L
            return
        }
        if (started && state != State.PAUSED) return
        started = true
        if (!schedule.isAmbient()) {
            state = State.PAUSED
            nextChangeAt = 0L
            return
        }
        planSleep(now)
        state = State.SLEEPING
    }

    fun pause(reason: String = "你让它停") {
        held = true
        pauseReason = reason
        state = State.PAUSED
        nextChangeAt = 0L
    }

    fun resume(now: Long = clock()) {
        held = false
        pauseReason = ""
        start(now)
    }

    /**
     * 应用它自己定的下次醒来时间。
     * [seconds] 为 null（没写指令）时用配置里的兜底区间；[never] 则停到显式恢复。
     */
    fun applyNext(seconds: Int?, never: Boolean, now: Long = clock()): String {
        if (never) {
            pause("它说自己暂时不想主动回来")
            return "它说先不回来了，等对方叫它"
        }
        if (held || !schedule.isAmbient()) return "作息停着，没排下次醒来"
        val chosen = seconds?.coerceIn(WakeSchedule.MIN_DURATION, 7 * 24 * 3600)
            ?: sleepSeconds()
        state = State.SLEEPING
        lastSleepAt = now
        lastSleepSeconds = chosen
        wakeReason = ""
        sleptForIdle = false
        nextChangeAt = now + chosen * 1000L
        val who = if (seconds == null) "兜底区间" else "自己定的"
        return "下次醒来（$who）：${WakeSchedule.humanSeconds(chosen)}"
    }

    /** 推进状态机；只有跨过边界时才返回事件。 */
    fun tick(now: Long = clock()): Event? {
        if (!schedule.isAmbient() || state == State.PAUSED) return null
        return when (state) {
            State.SLEEPING -> if (now >= nextChangeAt) {
                state = State.AWAKE
                lastWakeAt = now
                sleptForIdle = false
                val reason = wakeReason.ifBlank { "睡够了" }
                planAwake(now)
                Event.Woke(reason)
            } else {
                null
            }

            State.AWAKE -> if (now >= nextChangeAt) {
                state = State.SLEEPING
                lastSleepAt = now
                wakeReason = ""
                planSleep(now)
                Event.Slept("醒着的时间用完了，这次睡 ${WakeSchedule.humanSeconds(lastSleepSeconds)}")
            } else {
                null
            }

            State.PAUSED -> null
        }
    }

    /** 立刻醒来（用户手动 / AI 主动调用）。已在醒着状态返回 false。 */
    fun wakeNow(reason: String, now: Long = clock()): Boolean {
        if (held || !schedule.isAmbient() || state == State.AWAKE) return false
        state = State.AWAKE
        lastWakeAt = now
        wakeReason = reason
        sleptForIdle = false
        planAwake(now)
        return true
    }

    /** 立刻入睡。 */
    fun sleepNow(reason: String = "", now: Long = clock()) {
        if (!schedule.isAmbient()) return
        state = State.SLEEPING
        lastSleepAt = now
        wakeReason = reason
        planSleep(now)
    }

    /**
     * 用户说话了。`wake_on_message` 打开时把它叫醒。
     * 返回是否真的发生了"唤醒"（已经是醒着的就不用重复唤醒）。
     */
    fun onUserMessage(now: Long = clock()): Boolean {
        if (held) return false
        if (!schedule.sleep.wakeOnMessage) return false
        if (state == State.AWAKE) return false
        state = State.AWAKE
        lastWakeAt = now
        wakeReason = "你叫我了"
        sleptForIdle = false
        planAwake(now)
        return true
    }

    /**
     * 用户空闲时长变化（秒）。
     *  - `follow_user_idle`：醒着且你离开够久 → 跟着睡。
     *  - 因为"你离开"而睡下的，你回来时跟着醒；
     *    `wake_after_return_seconds` 可以让你回来之后过一会儿它才醒。
     */
    fun onIdle(idleSeconds: Long, now: Long = clock()): Boolean {
        if (!schedule.sleep.followUserIdle || !schedule.isAmbient()) return false
        val idleThreshold = schedule.sleep.idleSeconds.toLong()
        return if (idleSeconds >= idleThreshold) {
            if (state == State.AWAKE) {
                state = State.SLEEPING
                lastSleepAt = now
                wakeReason = "你离开了"
                sleptForIdle = true
                planSleep(now)
                true
            } else {
                false
            }
        } else if (sleptForIdle && state == State.SLEEPING && idleSeconds < 5) {
            sleptForIdle = false
            val delayMs = schedule.sleep.wakeAfterReturnSeconds * 1000L
            if (delayMs <= 0) {
                state = State.AWAKE
                lastWakeAt = now
                wakeReason = "你回来了"
                planAwake(now)
                true
            } else {
                // 回来之后延迟一会儿再醒：把入睡时点改到延迟之后，交给 tick 自然唤醒
                nextChangeAt = now + delayMs
                wakeReason = "你回来了"
                false
            }
        } else {
            false
        }
    }

    /** 现在能不能主动开口（活动时段 + 安静时段 + 冷却 + 预算）。 */
    fun canSpeak(now: Long = clock()): Boolean {
        if (!schedule.isAmbient()) return false
        if (!schedule.inActiveHours(now)) return false
        if (schedule.inQuietHours(now)) return false
        val cooldown = schedule.awake.cooldownSeconds * 1000L
        if (cooldown > 0 && lastSpokeAt > 0 && now - lastSpokeAt < cooldown) return false
        pruneSpeakLog(now)
        val lastHour = speakLog.count { now - it < 3600_000L }
        val lastDay = speakLog.count { now - it < 86_400_000L }
        return lastHour < schedule.budget.perHour && lastDay < schedule.budget.perDay
    }

    fun markSpoke(now: Long = clock()) {
        speakLog.addLast(now)
        lastSpokeAt = now
        pruneSpeakLog(now)
    }

    fun speaksLastHour(now: Long = clock()): Int {
        pruneSpeakLog(now)
        return speakLog.count { now - it < 3600_000L }
    }

    fun speaksLastDay(now: Long = clock()): Int {
        pruneSpeakLog(now)
        return speakLog.count { now - it < 86_400_000L }
    }

    /** 距离下次状态切换还有多久（秒）；PAUSED 返回 -1。 */
    fun secondsToNext(now: Long = clock()): Long =
        if (state == State.PAUSED || nextChangeAt <= 0L) -1L
        else ((nextChangeAt - now) / 1000).coerceAtLeast(0)

    fun stateText(now: Long = clock()): String = when (state) {
        State.SLEEPING -> "睡着的（${WakeSchedule.humanSeconds(secondsToNext(now).toInt())}后醒）"
        State.AWAKE -> "醒着（${WakeSchedule.humanSeconds(secondsToNext(now).toInt())}后再睡）"
        State.PAUSED -> if (pauseReason.isBlank()) "停用" else "停用（$pauseReason）"
    }

    private fun planSleep(now: Long) {
        val seconds = sleepSeconds()
        lastSleepSeconds = seconds
        nextChangeAt = now + seconds * 1000L
    }

    private fun planAwake(now: Long) {
        val seconds = randBetween(schedule.awake.minSeconds, schedule.awake.maxSeconds)
        nextChangeAt = now + seconds * 1000L
    }

    /** 睡多久：始终在配置区间内随机（random=false 是废弃字段，见 WakeScheduleTest）。 */
    private fun sleepSeconds(): Int {
        val s = schedule.sleep
        return randBetween(s.minSeconds, s.maxSeconds, s.prefer)
    }

    private fun randBetween(min: Int, max: Int, prefer: String = "uniform"): Int {
        if (max <= min) return min
        var r = random().coerceIn(0.0, 0.999999)
        // 把均匀分布掰成偏短/偏长：r² 压低，1-(1-r)² 抬高
        r = when (prefer) {
            "short" -> r * r
            "long" -> 1.0 - (1.0 - r) * (1.0 - r)
            else -> r
        }
        return min + (r * (max - min + 1)).toInt().coerceAtMost(max - min)
    }

    private fun pruneSpeakLog(now: Long) {
        while (speakLog.isNotEmpty() && now - speakLog.first() > 86_400_000L) speakLog.removeFirst()
    }
}
