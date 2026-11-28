package net.xinkong.furagent.wake

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import net.xinkong.furagent.WakeReceiver
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.wake.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 手机端的作息引擎（与桌面 [WakeEngine] 同一份配置格式、同一套判定）。
 *
 * 与桌面的差异只有一个，但必须说清楚：**手机没有"醒着的窗口"**。
 * 桌面醒着那 2–20 分钟是留给"多聊两句"的，手机上没有人盯着通知，
 * 所以这里的行为是：闹钟到了 → 判断能不能开口 → 说一句 → 立刻排下一次睡眠。
 *
 * 连接模型和桌面一致：睡着时没有任何网络请求，只有一条 AlarmManager 记录；
 * 醒来是独立的一次 Agent 轮次，跑完就结束，不存在挂着的长连接。
 *
 * 状态只持久化"上次开口时间/开口记录/最近说过的话"这几项，
 * 因为进程随时可能被系统杀掉，内存里的状态机不能当事实来源。
 */
object AndroidWake {

    private const val PREFS = "FurAgentWake"
    private const val KEY_NEXT = "next_wake_at"
    private const val KEY_SPEAK_LOG = "speak_log"
    private const val KEY_SPOKEN = "spoken"
    private const val REQUEST_CODE = 0x57414B45 // "WAKE"

    /** 记住最近多少条自己说过的话（内部常量：暴露给用户只会增加困惑）。 */
    private const val SPOKEN_KEEP = 20

    fun baseDir(context: Context): File = context.filesDir

    fun configFile(context: Context): File = WakeStore.fileOf(baseDir(context))

    fun schedule(context: Context): WakeSchedule = WakeStore.load(baseDir(context))

    fun save(context: Context, schedule: WakeSchedule): WakeSchedule {
        val before = this.schedule(context)
        val saved = WakeStore.save(baseDir(context), schedule)
        if (needsReschedule(before, saved)) reschedule(context, force = true)
        return saved
    }

    fun patch(context: Context, json: String): WakeSchedule {
        val before = this.schedule(context)
        val saved = WakeStore.patch(baseDir(context), json)
        if (needsReschedule(before, saved)) reschedule(context, force = true)
        return saved
    }

    fun bind(context: Context, sessionId: String): WakeSchedule {
        val saved = WakeStore.bind(baseDir(context), sessionId)
        // 绑定本身不动节奏；但没绑定时不会排闹钟，绑完要补一次
        if (saved.isAmbient() && nextWakeAt(context) <= System.currentTimeMillis()) {
            reschedule(context, force = true)
        }
        return saved
    }

    /**
     * 只有节奏相关的字段真的变了才重排闹钟。
     *
     * 否则用户在界面里改个称呼、口头禅，每敲一个字符都会重摇一次睡眠时长，
     * 醒来时间被一路往后推 —— 表面上是"设置写进去了"，实际是"再也不会醒"。
     */
    private fun needsReschedule(before: WakeSchedule, after: WakeSchedule): Boolean =
        before.sleep != after.sleep || before.enabled != after.enabled || before.mode != after.mode

    fun unbind(context: Context): WakeSchedule {
        val saved = WakeStore.unbind(baseDir(context))
        cancel(context)
        return saved
    }

    // ===== 调度 =====

    fun nextWakeAt(context: Context): Long =
        prefs(context).getLong(KEY_NEXT, 0L)

    /**
     * 排下一次醒来。睡着时长复用 [WakeCycle] 的随机逻辑，保证和桌面摇的是同一套分布。
     */
    fun reschedule(context: Context, force: Boolean = false) {
        val s = schedule(context)
        if (!s.isAmbient()) {
            cancel(context)
            return
        }
        val now = System.currentTimeMillis()
        // 已经有排好的闹钟就别动：每次启动都重排会把醒来时间一路往后推，永远等不到。
        if (!force && nextWakeAt(context) > now + 60_000L) return
        val cycle = WakeCycle(s)
        cycle.start(now) // start 会按 sleep 区间摇一次 nextChangeAt
        val next = cycle.nextChangeAt.takeIf { it > now } ?: (now + 60 * 60_000L)
        prefs(context).edit().putLong(KEY_NEXT, next).apply()
        setAlarm(context, next)
        AgentLogger.log("SYS", "[作息] 下次醒来：${WakeSchedule.clockOf(next)}（睡 ${WakeSchedule.humanSeconds(cycle.lastSleepSeconds)}）")
    }

    /**
     * 应用它自己定的下次醒来时间。
     * 没写指令时用同一套兜底区间；never 则撤掉闹钟，等用户叫它或改配置。
     */
    fun applyNext(
        context: Context,
        seconds: Int?,
        never: Boolean,
        now: Long = System.currentTimeMillis()
    ): String {
        if (never) {
            cancel(context)
            return "它说先不回来了，等对方叫它"
        }
        val chosen = seconds?.coerceIn(WakeSchedule.MIN_DURATION, WakeNext.MAX_SECONDS)
            ?: run {
                val cycle = WakeCycle(schedule(context))
                cycle.start(now)
                cycle.lastSleepSeconds
            }
        val next = now + chosen * 1000L
        prefs(context).edit().putLong(KEY_NEXT, next).apply()
        setAlarm(context, next)
        val who = if (seconds == null) "兜底区间" else "自己定的"
        val plan = "下次醒来（$who）：${WakeSchedule.humanSeconds(chosen)}"
        AgentLogger.log("SYS", "[作息] $plan")
        return plan
    }

    private fun setAlarm(context: Context, next: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context)
        try {
            if (am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            }
        } catch (e: Exception) {
            AgentLogger.log("ERR", "[作息] 排闹钟失败：${e.describe}")
        }
    }

    /** 进程启动时用：只在没有有效闹钟时补排。 */
    fun ensureScheduled(context: Context) {
        if (!schedule(context).isAmbient()) {
            cancel(context)
            return
        }
        if (nextWakeAt(context) <= System.currentTimeMillis()) reschedule(context, force = true)
    }

    fun cancel(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pendingIntent(context))
        }
        prefs(context).edit().remove(KEY_NEXT).apply()
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, WakeReceiver::class.java)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ===== 开口判定（与桌面同一套：活动时段 + 安静时段 + 冷却 + 预算）=====

    fun canSpeak(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val s = schedule(context)
        if (!s.isAmbient()) return false
        val cycle = WakeCycle(s)
        speakLog(context).forEach { cycle.markSpoke(it) }
        return cycle.canSpeak(now)
    }

    fun skipReason(context: Context, now: Long = System.currentTimeMillis()): String {
        val s = schedule(context)
        return when {
            !s.isAmbient() -> "被动唤醒未启用"
            !s.hasPrimary() -> "未绑定主对话"
            !s.inActiveHours(now) -> "不在活动时段"
            s.inQuietHours(now) -> "安静时段"
            else -> "冷却中或打扰预算用完"
        }
    }

    fun markSpoke(context: Context, now: Long = System.currentTimeMillis()) {
        val arr = JSONArray()
        speakLog(context).filter { now - it < 86_400_000L }.forEach { arr.put(it) }
        arr.put(now)
        prefs(context).edit().putString(KEY_SPEAK_LOG, arr.toString()).apply()
    }

    private fun speakLog(context: Context): List<Long> = runCatching {
        val raw = prefs(context).getString(KEY_SPEAK_LOG, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { arr.optLong(it, 0L).takeIf { v -> v > 0 } }
    }.getOrElse { emptyList() }

    fun speaksLastHour(context: Context, now: Long = System.currentTimeMillis()): Int =
        speakLog(context).count { now - it < 3_600_000L }

    fun speaksLastDay(context: Context, now: Long = System.currentTimeMillis()): Int =
        speakLog(context).count { now - it < 86_400_000L }

    // ===== 别重复自己 =====

    fun rememberSpoken(context: Context, text: String, now: Long = System.currentTimeMillis()) {
        if (SPOKEN_KEEP <= 0) return
        runCatching {
            val old = readSpoken(context)
            val arr = JSONArray()
            val from = maxOf(0, old.length() - (SPOKEN_KEEP - 1))
            for (i in from until old.length()) arr.put(old.get(i))
            arr.put(JSONObject().put("at", now).put("text", text.take(200)))
            prefs(context).edit().putString(KEY_SPOKEN, arr.toString()).apply()
        }
    }

    /** 去重窗口内说过的话（文本 + 时间）。窗口下限 1 小时由 [WakeSchedule] 夹住。 */
    fun recentSpoken(context: Context, now: Long = System.currentTimeMillis()): List<Pair<String, Long>> {
        val s = schedule(context)
        val cutoff = now - s.memory.avoidRepeatHours * 3_600_000L
        val arr = readSpoken(context)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val at = o.optLong("at", 0L)
            val text = o.optString("text", "")
            if (at >= cutoff && text.isNotBlank()) text to at else null
        }
    }

    private fun readSpoken(context: Context): JSONArray = runCatching {
        val raw = prefs(context).getString(KEY_SPOKEN, "") ?: ""
        if (raw.isBlank()) JSONArray() else JSONArray(raw)
    }.getOrElse { JSONArray() }

    // ===== 手机能看到的环境 =====

    fun envLines(context: Context, now: Long = System.currentTimeMillis()): List<String> = buildList {
        val s = schedule(context)
        add("时间：${WakeSchedule.clockOf(now)}（${weekdayText(now)}）")

        runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (level in 0..100) add("电量：$level%")
            val charging = context.registerReceiver(
                null,
                android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            if (charging == BatteryManager.BATTERY_STATUS_CHARGING ||
                charging == BatteryManager.BATTERY_STATUS_FULL
            ) {
                add("正在充电")
            }
        }

        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            add(if (pm.isInteractive) "屏幕亮着（你可能在手机上）" else "屏幕熄着（你可能没在用手机）")
        }

        if (speaksLastDay(context, now) > 0) {
            add("今天已经主动说过 ${speaksLastDay(context, now)} 次")
        }
        if (s.signals.screenText) {
            // 手机端不读屏幕内容：没有稳定、免权限、跨版本的文本树可用。
            // 这条明确写进环境描述，避免模型以为自己能看到屏幕。
            add("屏幕内容：手机端不采集")
        }
    }

    private fun weekdayText(now: Long): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        return when (cal.get(java.util.Calendar.DAY_OF_WEEK)) {
            java.util.Calendar.MONDAY -> "周一"
            java.util.Calendar.TUESDAY -> "周二"
            java.util.Calendar.WEDNESDAY -> "周三"
            java.util.Calendar.THURSDAY -> "周四"
            java.util.Calendar.FRIDAY -> "周五"
            java.util.Calendar.SATURDAY -> "周六"
            else -> "周日"
        }
    }

    /** 到点了：拼好这段提示词交给 Agent。 */
    fun buildPrompt(
        context: Context,
        reason: String,
        now: Long = System.currentTimeMillis()
    ): String = WakePrompt.build(
        schedule = schedule(context),
        envLines = envLines(context, now),
        recentSpoken = recentSpoken(context, now).map { WakePrompt.recentLine(it.first, it.second) },
        reason = reason,
        nowMs = now
    )
}
