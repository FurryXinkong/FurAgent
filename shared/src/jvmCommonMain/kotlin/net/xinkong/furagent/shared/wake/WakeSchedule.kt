package net.xinkong.furagent.shared.wake

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「作息表」：AI 自己睡觉、醒来、以及怎么说话的规则。
 *
 * 设计取向：**这份 JSON 是唯一事实来源**。用户可以在设置里点，也可以直接让 AI 用
 * `wake` 工具改（AI 完全有能力按用户的口味写一份作息：几十秒说一句做测试、
 * 陪着你一起睡一起醒、只在深夜说一句话……）。所以：
 *  - 解析宽松：缺字段用默认值，未知字段忽略，不因为多写一个键就整份配置作废。
 *  - 写入宽松：patch 只覆盖给出的键，其余保留。
 *  - 数值兜底：越界的数在 [normalized] 里夹到安全区间，而不是抛错让作息停摆。
 *
 * **所有时长以秒为单位**。分钟粒度太粗：测试"每 30 秒说一句"根本做不到，
 * 而"睡 90 分钟"用 5400 秒表达也不损失什么。旧配置里的 `*_minutes` 仍然能读，
 * 会自动换算成秒，所以升级不会把用户原有的作息清掉。
 *
 * 睡眠时长是**随机数**：每次醒来后重新在 [SleepSpec.minSeconds]..[SleepSpec.maxSeconds]
 * 之间摇一次（[SleepSpec.prefer] 控制偏向），不是固定值。
 *
 * 时间点（活动/安静时段）一律用本地时区的 "HH:MM"。
 *
 * **它是什么人由会话提示词决定**：曾经这里有一套 persona / relation / voice / topics，
 * 和单会话提示词功能完全重叠，等于给同一个人格写了两份设定。已合并到会话提示词。
 */
data class WakeSchedule(
    /** 配置版本，用于将来的迁移。当前为 2（时长单位改为秒）。 */
    val version: Int = CURRENT_VERSION,

    /** 总开关。关掉后只保留模式 A（用户叫它才回）。 */
    val enabled: Boolean = false,

    /**
     * active  = 模式 A：只有用户唤醒。
     * ambient = 模式 B：用户唤醒 + 自己按作息醒来主动说话。
     */
    val mode: String = "active",

    /**
     * 唯一的「主对话」：所有主动唤醒都读写这一个会话。
     *
     * 之所以必须唯一：同一段上下文才命中 prompt 缓存，也才不会把"它自己说过的话"
     * 散落到多个会话里，让你翻记录时对不上。
     */
    val primarySessionId: String = "",

    // 人格、语气、话题偏好由「主对话的会话提示词」决定，这里不再复制一套。
    // 这样只有一处事实来源：改会话提示词就改了它醒来时的样子。
    val sleep: SleepSpec = SleepSpec(),
    val awake: AwakeSpec = AwakeSpec(),

    /** 一次开口的节奏：连发几条、中间隔多久、被叫到后延迟多久回。 */
    val rhythm: RhythmSpec = RhythmSpec(),

    /** 只在这些时段活动；空 = 全天。 */
    val windows: List<QuietWindow> = emptyList(),

    /** 这些时段绝对不主动开口。 */
    val quietHours: List<QuietWindow> = emptyList(),

    val budget: BudgetSpec = BudgetSpec(),
    val signals: SignalSpec = SignalSpec(),
    val guard: GuardSpec = GuardSpec(),

    /** 聊什么、不聊什么、要不要主动问。 */
    val report: ReportSpec = ReportSpec(),
    val memory: MemorySpec = MemorySpec(),

    /** 指定一个模型配置 id 跑醒来判断；空 = 用当前会话模型。 */
    val modelProfileId: String = ""
) {

    data class SleepSpec(
        /** 一次睡多久（秒）。默认 15 分钟起，方便直接调短做测试。 */
        val minSeconds: Int = 900,
        val maxSeconds: Int = 3600,
        /** true = 每次重新在区间内摇一个随机数；false = 固定用 min。 */
        val random: Boolean = true,
        /** 随机偏向：uniform（均匀）/ short（偏短）/ long（偏长）。 */
        val prefer: String = "uniform",
        /**
         * true = 醒来后由 AI 自己决定下次什么时候回来看（回复里写 NEXT_WAKE: 秒数）。
         * false = 只用下面的随机区间。AI 没写或写错时才退回随机区间。
         */
        val selfSchedule: Boolean = true,
        /** 用户离开电脑时一起睡（"一起睡一起醒"）。 */
        val followUserIdle: Boolean = true,
        /** 判定用户离开的空闲阈值（秒）。 */
        val idleSeconds: Int = 600,
        /** 用户发消息时立刻醒（模式 A 的兜底，建议始终开）。 */
        val wakeOnMessage: Boolean = true,
        /** 用户回来后，隔多少秒才醒（0 = 立刻）。 */
        val wakeAfterReturnSeconds: Int = 0
    )

    data class AwakeSpec(
        val minSeconds: Int = 120,
        val maxSeconds: Int = 1200,
        /** 两次主动开口之间至少隔多少秒。 */
        val cooldownSeconds: Int = 0
    )

    data class RhythmSpec(
        /** 一次开口连发几条消息（1 = 只发一条）。 */
        val burst: Int = 1,
        /** 连发之间隔多少秒，像真人打字。 */
        val burstGapSeconds: Int = 3,
        /** 你叫它之后，它隔多少秒才回（0 = 立刻）。 */
        val replyDelaySeconds: Int = 0
    )

    data class QuietWindow(val from: String = "23:30", val to: String = "08:00")

    data class BudgetSpec(
        /** 每小时最多主动开口次数。测试时可以直接拉到几百。 */
        val perHour: Int = 20,
        /** 每天最多主动开口次数。 */
        val perDay: Int = 300
    )

    data class SignalSpec(
        val window: Boolean = true,
        val idle: Boolean = true,
        val screenText: Boolean = false,
        /** 前台窗口命中这些关键词就完全静默（密码管理器、银行等）。 */
        val windowBlocklist: List<String> = listOf("1Password", "KeePass", "Bitwarden", "密码", "银行")
    )

    data class GuardSpec(
        /** 检测到你正在打字就攒着，别打断。 */
        val skipWhenTyping: Boolean = true,
        /**
         * 判定「正在打字/正在聊天」的空闲窗口（秒）：最近这么多秒内有键鼠活动就不主动开口。
         *
         * 原来固定 8 秒，读对方回复停顿一下就失效，主对话会在你跟别的 AI 聊天时插话。
         * 这是全局键鼠空闲信号（不是应用名硬编码），覆盖「在别的应用里聊天」的场景。
         * 0 = 退回 8 秒短窗口；上限 3600 秒（1 小时）。
         */
        val typingSleepSeconds: Int = 60,
        /** 前台窗口全屏（游戏/放映）时不说话。 */
        val skipWhenFullscreen: Boolean = true
    )

    data class ReportSpec(
        val toSession: Boolean = true,
        val tts: Boolean = false,
        /** 单条消息的字数上限。 */
        val maxChars: Int = 220
    )

    data class MemorySpec(
        /**
         * 这段时间内说过的话不再重复。
         *
         * 去重是行为底线，不是可关闭的开关：这个值会被夹到 1..720 小时。
         * 曾经把它设成 0 当作"关掉限制"，结果是它一分钟一条、同一句话刷了十五遍。
         */
        val avoidRepeatHours: Int = 24
    )

    fun isAmbient(): Boolean = enabled && mode.equals("ambient", ignoreCase = true)

    fun hasPrimary(): Boolean = primarySessionId.isNotBlank()

    /** 夹到安全区间：作息再离谱也不该让引擎崩掉或无限循环。 */
    fun normalized(): WakeSchedule {
        val s = sleep
        val a = awake
        val r = rhythm
        val sleepMin = s.minSeconds.coerceIn(MIN_DURATION, MAX_SLEEP)
        val sleepMax = s.maxSeconds.coerceIn(sleepMin, MAX_SLEEP * 2)
        val awakeMin = a.minSeconds.coerceIn(MIN_DURATION, MAX_AWAKE)
        val awakeMax = a.maxSeconds.coerceIn(awakeMin, MAX_AWAKE * 2)
        return copy(
            version = CURRENT_VERSION,
            // 开关是唯一真相源：历史配置里 enabled=true + mode=active（旧「仅手动触发」）会归一为 ambient，
            // 让界面开关与自主唤醒行为始终一致。
            mode = if (enabled) "ambient" else "active",
            sleep = s.copy(
                minSeconds = sleepMin,
                maxSeconds = sleepMax,
                prefer = when (s.prefer.lowercase()) {
                    "short", "long" -> s.prefer.lowercase()
                    else -> "uniform"
                },
                idleSeconds = s.idleSeconds.coerceIn(MIN_DURATION, MAX_SLEEP * 2),
                wakeAfterReturnSeconds = s.wakeAfterReturnSeconds.coerceIn(0, MAX_SLEEP * 2)
            ),
            awake = a.copy(
                minSeconds = awakeMin,
                maxSeconds = awakeMax,
                cooldownSeconds = a.cooldownSeconds.coerceIn(0, MAX_SLEEP * 2)
            ),
            rhythm = r.copy(
                burst = r.burst.coerceIn(1, 5),
                burstGapSeconds = r.burstGapSeconds.coerceIn(0, 60),
                replyDelaySeconds = r.replyDelaySeconds.coerceIn(0, 300)
            ),
            windows = windows.map { QuietWindow(normalizeClock(it.from, "08:00"), normalizeClock(it.to, "24:00")) },
            quietHours = quietHours.map { QuietWindow(normalizeClock(it.from, "23:30"), normalizeClock(it.to, "08:00")) },
            budget = BudgetSpec(
                perHour = budget.perHour.coerceIn(0, 600),
                perDay = budget.perDay.coerceIn(0, 2000)
            ),
            guard = guard.copy(typingSleepSeconds = guard.typingSleepSeconds.coerceIn(0, 3600)),
            report = report.copy(maxChars = report.maxChars.coerceIn(20, 2000)),
            memory = memory.copy(avoidRepeatHours = memory.avoidRepeatHours.coerceIn(1, 720))
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("version", CURRENT_VERSION)
        put("enabled", enabled)
        put("mode", mode)
        if (primarySessionId.isNotBlank()) put("primary_session_id", primarySessionId)
        put("sleep", JSONObject().apply {
            put("min_seconds", sleep.minSeconds)
            put("max_seconds", sleep.maxSeconds)
            put("random", sleep.random)
            put("self_schedule", sleep.selfSchedule)
            put("prefer", sleep.prefer)
            put("follow_user_idle", sleep.followUserIdle)
            put("idle_seconds", sleep.idleSeconds)
            put("wake_on_message", sleep.wakeOnMessage)
            put("wake_after_return_seconds", sleep.wakeAfterReturnSeconds)
        })
        put("awake", JSONObject().apply {
            put("min_seconds", awake.minSeconds)
            put("max_seconds", awake.maxSeconds)
            put("cooldown_seconds", awake.cooldownSeconds)
        })
        put("rhythm", JSONObject().apply {
            put("burst", rhythm.burst)
            put("burst_gap_seconds", rhythm.burstGapSeconds)
            put("reply_delay_seconds", rhythm.replyDelaySeconds)
        })
        put("windows", JSONArray().apply {
            windows.forEach { put(JSONObject().put("from", it.from).put("to", it.to)) }
        })
        put("quiet_hours", JSONArray().apply {
            quietHours.forEach { put(JSONObject().put("from", it.from).put("to", it.to)) }
        })
        put("budget", JSONObject().apply {
            put("per_hour", budget.perHour)
            put("per_day", budget.perDay)
        })
        put("signals", JSONObject().apply {
            put("window", signals.window)
            put("idle", signals.idle)
            put("screen_text", signals.screenText)
            put("window_blocklist", JSONArray(signals.windowBlocklist))
        })
        put("guard", JSONObject().apply {
            put("skip_when_typing", guard.skipWhenTyping)
            put("typing_sleep_seconds", guard.typingSleepSeconds)
            put("skip_when_fullscreen", guard.skipWhenFullscreen)
        })
        put("report", JSONObject().apply {
            put("to_session", report.toSession)
            put("tts", report.tts)
            put("max_chars", report.maxChars)
        })
        put("memory", JSONObject().apply {
            put("avoid_repeat_hours", memory.avoidRepeatHours)
        })
        if (modelProfileId.isNotBlank()) put("model_profile_id", modelProfileId)
    }

    fun toPrettyString(): String = toJson().toString(2)

    /** 只覆盖 patch 里出现的键；嵌套对象逐层合并，不整体替换。 */
    fun patched(patchJson: String): WakeSchedule {
        val patch = runCatching { JSONObject(patchJson) }.getOrElse { return this }
        val base = toJson()
        deepMerge(base, patch)
        return fromJson(base)
    }

    /**
     * 把 patch 里给出的叶子键回读一遍，报告哪些没生效。
     *
     * 存在的意义：配置有夹值和别名（`min_minutes` → `min_seconds`），
     * 光看返回 "Saved" 不能证明值真的落地。AI 之前就因为"以为写进去了"而反复 patch，
     * 这里把差异直接摆在结果里。
     */
    fun verifyPatch(patchJson: String): List<String> {
        val patch = runCatching { JSONObject(patchJson) }.getOrNull() ?: return emptyList()
        val actual = toJson()
        val problems = mutableListOf<String>()
        fun walk(prefix: String, incoming: JSONObject, current: JSONObject?) {
            for (key in incoming.keys()) {
                // 旧版别名（*_minutes）已经自动换算成秒，不再回读比对，否则会误报“没写进去”。
                if (key.endsWith("_minutes")) continue
                val want = incoming.opt(key)
                val path = if (prefix.isEmpty()) key else "$prefix.$key"
                if (want is JSONObject) {
                    walk(path, want, current?.optJSONObject(key))
                    continue
                }
                if (want is JSONArray) {
                    val got = current?.optJSONArray(key)
                    val wantList = (0 until want.length()).map { want.opt(it)?.toString() ?: "" }
                    val gotList = if (got == null) emptyList()
                    else (0 until got.length()).map { got.opt(it)?.toString() ?: "" }
                    if (wantList != gotList) problems += "$path = $wantList（实际 $gotList）"
                    continue
                }
                val got = current?.opt(key)
                if (want is Number) {
                    val wantNum = want.toDouble()
                    val gotNum = (got as? Number)?.toDouble()
                    if (gotNum == null || gotNum != wantNum) {
                        problems += "$path = ${fmtNum(wantNum)}（实际 ${gotNum?.let { fmtNum(it) } ?: "缺失"}）"
                    }
                    continue
                }
                if (got?.toString() != want.toString()) {
                    problems += "$path = \"$want\"（实际 \"${got ?: ""}\"）"
                }
            }
        }
        walk("", patch, actual)
        return problems
    }

    /** 此刻是否在安静时段（支持跨午夜）。 */
    fun inQuietHours(nowMs: Long): Boolean = matchWindows(quietHours, nowMs)

    /** 此刻是否在活动时段；没配置活动时段视为全天。 */
    fun inActiveHours(nowMs: Long): Boolean =
        windows.isEmpty() || matchWindows(windows, nowMs)

    /** 前台窗口是否命中黑名单。 */
    fun isBlockedWindow(process: String, title: String): Boolean {
        if (signals.windowBlocklist.isEmpty()) return false
        val hay = (process + " " + title).lowercase()
        return signals.windowBlocklist.any { it.isNotBlank() && hay.contains(it.lowercase()) }
    }

    /** 给 AI 和自己看的一行摘要。 */
    fun summary(nowMs: Long = System.currentTimeMillis()): String {
        val modeText = when {
            !enabled -> "关闭（只响应你叫它）"
            isAmbient() -> "主动 + 被动（自己会睡会醒会搭话）"
            else -> "主动唤醒（只有你叫它才动）"
        }
        val sleepSpec = sleep
        val sleepText = if (!sleepSpec.random) {
            "${humanSeconds(sleepSpec.minSeconds)}固定"
        } else {
            val bias = when (sleepSpec.prefer) {
                "short" -> "偏短"
                "long" -> "偏长"
                else -> "随机"
            }
            "${humanSeconds(sleepSpec.minSeconds)}–${humanSeconds(sleepSpec.maxSeconds)}（$bias）"
        }
        return buildString {
            append("模式：").append(modeText)
            append("；睡 ").append(sleepText)
            if (sleepSpec.followUserIdle) append("（你离开 ${humanSeconds(sleepSpec.idleSeconds)}就一起睡）")
            append("；醒着 ").append(humanSeconds(awake.minSeconds)).append("–").append(humanSeconds(awake.maxSeconds))
            append("；下次醒来").append(if (sleep.selfSchedule) "由它自己决定" else "按随机区间")
            append("；一次连发 ").append(rhythm.burst).append(" 条")
            append("；两次开口间隔 ≥").append(humanSeconds(awake.cooldownSeconds))
            append("；每小时最多 ").append(budget.perHour).append(" 次")
            if (windows.isNotEmpty()) {
                append("；活动时段 ").append(windows.joinToString("、") { "${it.from}–${it.to}" })
            }
            if (quietHours.isNotEmpty()) {
                append("；安静时段 ").append(quietHours.joinToString("、") { "${it.from}–${it.to}" })
            }
            append("；").append(if (hasPrimary()) "主对话已绑定" else "主对话未绑定")
            if (inQuietHours(nowMs)) append("；现在处于安静时段")
            else if (!inActiveHours(nowMs)) append("；现在不在活动时段")
        }
    }

    private fun matchWindows(list: List<QuietWindow>, nowMs: Long): Boolean {
        if (list.isEmpty()) return false
        val minute = minuteOfDay(nowMs)
        return list.any { w ->
            val from = parseClock(w.from) ?: return@any false
            val to = parseClock(w.to) ?: return@any false
            when {
                from == to -> false
                from < to -> minute in from until to
                else -> minute >= from || minute < to
            }
        }
    }

    companion object {
        const val CURRENT_VERSION = 2

        /** 最短可配置时长（秒）：再短就没有"睡一觉"的意思了。 */
        const val MIN_DURATION = 5

        private const val MAX_SLEEP = 24 * 60 * 60
        private const val MAX_AWAKE = 12 * 60 * 60

        val DEFAULT = WakeSchedule().normalized()

        fun fromJson(text: String): WakeSchedule =
            runCatching { fromJson(JSONObject(text)) }.getOrElse { DEFAULT }

        fun fromJson(o: JSONObject): WakeSchedule {
            val sleep = o.optJSONObject("sleep")
            val awake = o.optJSONObject("awake")
            val rhythm = o.optJSONObject("rhythm")
            val budget = o.optJSONObject("budget")
            val signals = o.optJSONObject("signals")
            val guard = o.optJSONObject("guard")
            val report = o.optJSONObject("report")
            val memory = o.optJSONObject("memory")
            val d = WakeSchedule()
            return WakeSchedule(
                enabled = o.optBoolean("enabled", d.enabled),
                mode = o.optString("mode", d.mode).ifBlank { d.mode },
                primarySessionId = o.optString("primary_session_id", d.primarySessionId),
                sleep = SleepSpec(
                    // v1 兼容：*_minutes 换算成秒
                    minSeconds = secondsOf(sleep, "min_seconds", "min_minutes", d.sleep.minSeconds),
                    maxSeconds = secondsOf(sleep, "max_seconds", "max_minutes", d.sleep.maxSeconds),
                    random = sleep?.optBoolean("random", d.sleep.random) ?: d.sleep.random,
                    selfSchedule = sleep?.optBoolean("self_schedule", d.sleep.selfSchedule)
                        ?: d.sleep.selfSchedule,
                    prefer = sleep?.optString("prefer", d.sleep.prefer) ?: d.sleep.prefer,
                    followUserIdle = sleep?.optBoolean("follow_user_idle", d.sleep.followUserIdle)
                        ?: d.sleep.followUserIdle,
                    idleSeconds = secondsOf(sleep, "idle_seconds", "idle_minutes", d.sleep.idleSeconds),
                    wakeOnMessage = sleep?.optBoolean("wake_on_message", d.sleep.wakeOnMessage)
                        ?: d.sleep.wakeOnMessage,
                    wakeAfterReturnSeconds = secondsOf(
                        sleep, "wake_after_return_seconds", "wake_after_return_minutes",
                        d.sleep.wakeAfterReturnSeconds
                    )
                ),
                awake = AwakeSpec(
                    minSeconds = secondsOf(awake, "min_seconds", "min_minutes", d.awake.minSeconds),
                    maxSeconds = secondsOf(awake, "max_seconds", "max_minutes", d.awake.maxSeconds),
                    cooldownSeconds = secondsOf(awake, "cooldown_seconds", "cooldown_minutes", d.awake.cooldownSeconds)
                ),
                rhythm = RhythmSpec(
                    // v1 兼容：一次最多几句曾经叫 awake.max_lines
                    burst = rhythm?.optInt("burst", d.rhythm.burst)
                        ?: awake?.optInt("max_lines", d.rhythm.burst)
                        ?: d.rhythm.burst,
                    burstGapSeconds = rhythm?.optInt("burst_gap_seconds", d.rhythm.burstGapSeconds)
                        ?: d.rhythm.burstGapSeconds,
                    replyDelaySeconds = rhythm?.optInt("reply_delay_seconds", d.rhythm.replyDelaySeconds)
                        ?: d.rhythm.replyDelaySeconds
                ),
                windows = parseWindows(o.optJSONArray("windows")),
                quietHours = parseWindows(o.optJSONArray("quiet_hours")),
                budget = BudgetSpec(
                    perHour = budget?.optInt("per_hour", d.budget.perHour) ?: d.budget.perHour,
                    perDay = budget?.optInt("per_day", d.budget.perDay) ?: d.budget.perDay
                ),
                signals = SignalSpec(
                    window = signals?.optBoolean("window", d.signals.window) ?: d.signals.window,
                    idle = signals?.optBoolean("idle", d.signals.idle) ?: d.signals.idle,
                    screenText = signals?.optBoolean("screen_text", d.signals.screenText)
                        ?: d.signals.screenText,
                    windowBlocklist = parseStrings(
                        signals?.optJSONArray("window_blocklist"),
                        d.signals.windowBlocklist
                    )
                ),
                guard = GuardSpec(
                    skipWhenTyping = guard?.optBoolean("skip_when_typing", d.guard.skipWhenTyping)
                        ?: d.guard.skipWhenTyping,
                    typingSleepSeconds = guard?.optInt("typing_sleep_seconds", d.guard.typingSleepSeconds)
                        ?: d.guard.typingSleepSeconds,
                    skipWhenFullscreen = guard?.optBoolean("skip_when_fullscreen", d.guard.skipWhenFullscreen)
                        ?: d.guard.skipWhenFullscreen
                ),
                report = ReportSpec(
                    toSession = report?.optBoolean("to_session", d.report.toSession) ?: d.report.toSession,
                    tts = report?.optBoolean("tts", d.report.tts) ?: d.report.tts,
                    maxChars = report?.optInt("max_chars", d.report.maxChars) ?: d.report.maxChars
                ),
                memory = MemorySpec(
                    avoidRepeatHours = memory?.optInt("avoid_repeat_hours", d.memory.avoidRepeatHours)
                        ?: d.memory.avoidRepeatHours
                ),
                modelProfileId = o.optString("model_profile_id", d.modelProfileId)
            ).normalized()
        }

        /** 优先读 `*_seconds`；没有就读旧版 `*_minutes` 再乘 60。 */
        private fun secondsOf(obj: JSONObject?, secondsKey: String, minutesKey: String, fallback: Int): Int {
            if (obj == null) return fallback
            if (obj.has(secondsKey)) return obj.optInt(secondsKey, fallback)
            if (obj.has(minutesKey)) return obj.optInt(minutesKey, fallback / 60) * 60
            return fallback
        }

        private fun parseWindows(arr: JSONArray?): List<QuietWindow> {
            if (arr == null || arr.length() == 0) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val from = o.optString("from", "").ifBlank { return@mapNotNull null }
                val to = o.optString("to", "").ifBlank { return@mapNotNull null }
                QuietWindow(from, to)
            }
        }

        private fun parseStrings(arr: JSONArray?, fallback: List<String>): List<String> {
            if (arr == null) return fallback
            return (0 until arr.length()).mapNotNull { i ->
                arr.optString(i, "").takeIf { it.isNotBlank() }
            }
        }

        /** 逐个对象深合并：数组整体替换，其余递归。 */
        fun deepMerge(base: JSONObject, patch: JSONObject) {
            for (key in patch.keys()) {
                val incoming = patch.opt(key)
                val existing = base.opt(key)
                if (incoming is JSONObject && existing is JSONObject) {
                    deepMerge(existing, incoming)
                } else {
                    base.put(key, incoming)
                }
            }
        }

        fun parseClock(hhmm: String): Int? {
            if (hhmm.trim() == "24:00") return 24 * 60
            val m = Regex("^(\\d{1,2}):(\\d{2})$").find(hhmm.trim()) ?: return null
            val h = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: return null
            if (h !in 0..23 || min !in 0..59) return null
            return h * 60 + min
        }

        fun normalizeClock(value: String, fallback: String): String {
            val parsed = parseClock(value) ?: return fallback
            if (parsed >= 24 * 60) return "24:00"
            return String.format(Locale.US, "%02d:%02d", parsed / 60, parsed % 60)
        }

        fun minuteOfDay(nowMs: Long): Int {
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = nowMs
            return cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        }

        fun clockOf(nowMs: Long): String =
            SimpleDateFormat("HH:mm", Locale.US).format(Date(nowMs))

        /** 秒数转人话：小于 60 秒直接说秒，否则说分钟/小时。 */
        fun humanSeconds(seconds: Int): String = when {
            seconds < 0 -> "未知"
            seconds < 60 -> "${seconds} 秒"
            seconds < 3600 -> {
                val m = seconds / 60
                val s = seconds % 60
                if (s == 0) "${m} 分钟" else "${m} 分 ${s} 秒"
            }
            else -> {
                val h = seconds / 3600
                val m = (seconds % 3600) / 60
                if (m == 0) "${h} 小时" else "${h} 小时 ${m} 分"
            }
        }

        private fun fmtNum(v: Double): String =
            if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
    }
}
