package net.xinkong.furagent.shared.schedule

import net.xinkong.furagent.shared.util.ConditionEvaluator
import net.xinkong.furagent.shared.util.ConditionResult
import net.xinkong.furagent.shared.util.CronParser
import net.xinkong.furagent.shared.util.FileRecovery
import net.xinkong.furagent.shared.util.JsonFile
import net.xinkong.furagent.shared.util.ScheduleFormatting
import net.xinkong.furagent.shared.data.ScheduleLimits
import net.xinkong.furagent.shared.util.TaskCondition
import org.json.JSONArray
import java.io.File
import java.util.Calendar
import java.util.UUID

/**
 * 定时任务的纯逻辑：读写、归一、下次触发、条件组合。
 *
 * 平台层只保留自己必须做的事：桌面轮询、Android AlarmManager、环境探测。
 * 这样「同一份任务在两端行为一致」有了单一事实来源。
 */
object ScheduleStoreCore {
    const val MIN_INTERVAL_SECONDS = ScheduleLimits.MIN_INTERVAL_SECONDS
    const val MAX_INTERVAL_SECONDS = ScheduleLimits.MAX_INTERVAL_SECONDS

    val VALID_ACTIONS = listOf(
        "notify", "run_command", "run_workflow", "open_app", "run_tool", "run_agent"
    )

    fun normalizeAction(raw: String): String = when (raw) {
        "send_notification" -> "notify"
        "run_cron" -> "run_command"
        else -> raw
    }

    fun fileOf(baseDir: File): File = File(baseDir, "schedules.json")

    @Synchronized
    fun load(baseDir: File): List<ScheduledTask> {
        val f = fileOf(baseDir)
        if (!f.isFile) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                try {
                    arr.optJSONObject(i)?.let { ScheduledTask.fromJson(it) }
                } catch (_: Exception) {
                    null
                }
            }.sortedBy { it.triggerTime }
        } catch (e: Exception) {
            FileRecovery.backupCorrupted(f)
            emptyList()
        }
    }

    @Synchronized
    fun saveAll(baseDir: File, tasks: List<ScheduledTask>) {
        JsonFile.atomicWrite(fileOf(baseDir), JSONArray().apply {
            tasks.forEach { put(it.toJson()) }
        }.toString())
    }

    @Synchronized
    fun add(baseDir: File, task: ScheduledTask) {
        val tasks = load(baseDir).toMutableList()
        tasks.removeAll { it.id == task.id }
        tasks.add(task)
        saveAll(baseDir, tasks)
    }

    @Synchronized
    fun remove(baseDir: File, id: String) {
        val tasks = load(baseDir).toMutableList()
        tasks.removeAll { it.id == id }
        saveAll(baseDir, tasks)
    }

    /** 只改一条的 triggerTime，避免每次触发都全量反序列化再序列化。 */
    @Synchronized
    fun updateTriggerTime(baseDir: File, id: String, triggerTime: Long): Boolean {
        val tasks = load(baseDir).toMutableList()
        val idx = tasks.indexOfFirst { it.id == id }
        if (idx < 0) return false
        tasks[idx] = tasks[idx].copy(triggerTime = triggerTime)
        saveAll(baseDir, tasks)
        return true
    }

    /** 纯写盘：闹钟副作用由 Android 平台层自己做。 */
    @Synchronized
    fun setEnabled(baseDir: File, id: String, enabled: Boolean): ScheduledTask? {
        val tasks = load(baseDir).toMutableList()
        val idx = tasks.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = tasks[idx].copy(enabled = enabled)
        tasks[idx] = updated
        saveAll(baseDir, tasks)
        return updated
    }

    @Synchronized
    fun batchUpdate(baseDir: File, updates: List<ScheduledTask>, deletes: List<String>) {
        if (updates.isEmpty() && deletes.isEmpty()) return
        val tasks = load(baseDir).toMutableList()
        tasks.removeAll { it.id in deletes.toSet() }
        for (t in updates) {
            tasks.removeAll { it.id == t.id }
            tasks.add(t)
        }
        saveAll(baseDir, tasks)
    }

    fun newId(): String = UUID.randomUUID().toString()

    fun calculateNextTrigger(task: ScheduledTask, now: Long = System.currentTimeMillis()): Long? {
        if (task.repeatMode == "once") return null
        if (task.repeatMode == "interval") {
            if (task.intervalSeconds < MIN_INTERVAL_SECONDS) return null
            val step = task.intervalSeconds * 1000L
            var next = task.triggerTime + step
            while (next <= now) next += step
            return next
        }
        if (task.repeatMode == "cron" && task.cronExpression.isNotBlank()) {
            return CronParser.nextCronTime(task.cronExpression, now)
        }
        val cal = Calendar.getInstance().apply { timeInMillis = task.triggerTime }
        return when (task.repeatMode) {
            "daily" -> {
                cal.add(Calendar.DAY_OF_YEAR, 1)
                while (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
                cal.timeInMillis
            }
            "weekly" -> {
                if (task.repeatDays.isEmpty()) return null
                repeat(8) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                    val dow = cal.get(Calendar.DAY_OF_WEEK) - 1
                    if (task.repeatDays.contains(dow) && cal.timeInMillis > now) {
                        return cal.timeInMillis
                    }
                }
                null
            }
            else -> null
        }
    }

    fun formatInterval(seconds: Int): String = ScheduleFormatting.formatInterval(seconds)

    /** 条件组合只在 shared 做一次；具体环境值由平台 probe 提供。 */
    fun evaluateConditions(
        task: ScheduledTask,
        probe: (TaskCondition) -> ConditionResult
    ): ConditionResult {
        if (task.conditions.isEmpty()) return ConditionResult(true)
        val results = task.conditions.map { probe(it) }
        return if (task.conditionMode == "or") {
            if (results.any { it.met }) ConditionResult(true)
            else ConditionResult(false, "所有 OR 条件都不满足：" + results.joinToString(" | ") { it.reason })
        } else {
            val fail = results.firstOrNull { !it.met }
            if (fail != null) ConditionResult(false, fail.reason) else ConditionResult(true)
        }
    }

    /** 平台 probe 里可复用的纯比较项。 */
    fun evaluatePure(cond: TaskCondition): ConditionResult? = when (cond.type) {
        "time_between" -> ConditionEvaluator.evalTimeBetween(cond)
        "weekday_in" -> ConditionEvaluator.evalWeekdayIn(cond)
        else -> null
    }
}
