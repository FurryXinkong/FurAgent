package net.xinkong.furagent.shared.schedule

import net.xinkong.furagent.shared.data.ScheduleLimits
import net.xinkong.furagent.shared.util.TaskCondition
import org.json.JSONArray
import org.json.JSONObject

/**
 * 双端统一的定时任务模型（字段取桌面/Android 并集）。
 *
 * schedules.json 仍旧是 camelCase 键，旧数据可直接读入；
 * 平台差异（Android 的 packageName、桌面的 appPath）都保留在同一个对象里，
 * 任一平台写盘都不会把另一端字段冲掉。
 */
data class ScheduledTask(
    val id: String = "",
    val triggerTime: Long = 0L,
    val packageName: String = "",
    val appName: String = "",
    /** once / daily / weekly / interval / cron */
    val repeatMode: String = "once",
    val repeatDays: List<Int> = emptyList(),
    val intervalSeconds: Int = 0,
    val cronExpression: String = "",
    val action: String = "notify",
    val toolName: String = "",
    val toolArgs: String = "",
    val workflowName: String = "",
    val appPath: String = "",
    val command: String = "",
    val notificationTitle: String = "",
    val notificationContent: String = "",
    val conditions: List<TaskCondition> = emptyList(),
    val conditionMode: String = "and",
    val skipIfNotMet: Boolean = true,
    val enabled: Boolean = true,
    val description: String = "",
    val prompt: String = "",
    val sessionId: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("triggerTime", triggerTime)
        put("packageName", packageName)
        put("appName", appName)
        put("repeatMode", repeatMode)
        put("intervalSeconds", intervalSeconds.coerceIn(0, ScheduleLimits.MAX_INTERVAL_SECONDS))
        put("cronExpression", cronExpression)
        put("action", ScheduleStoreCore.normalizeAction(action))
        put("toolName", toolName)
        put("toolArgs", toolArgs)
        put("workflowName", workflowName)
        put("appPath", appPath)
        put("command", command)
        put("notificationTitle", notificationTitle)
        put("notificationContent", notificationContent)
        put("conditionMode", conditionMode)
        put("skipIfNotMet", skipIfNotMet)
        put("enabled", enabled)
        put("description", description)
        put("prompt", prompt)
        put("sessionId", sessionId)
        put("repeatDays", JSONArray().apply { repeatDays.forEach { put(it) } })
        put("conditions", JSONArray().apply {
            conditions.forEach { c ->
                put(JSONObject().apply {
                    put("type", c.type)
                    put("operator", c.operator)
                    put("value", c.value)
                    put("value2", c.value2)
                })
            }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): ScheduledTask? {
            val id = o.optString("id", "")
            if (id.isBlank()) return null
            val days = mutableListOf<Int>()
            o.optJSONArray("repeatDays")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optInt(i, -1).takeIf { it in 0..6 }?.let { days.add(it) }
                }
            }
            val conds = mutableListOf<TaskCondition>()
            o.optJSONArray("conditions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val c = arr.optJSONObject(i) ?: continue
                    conds.add(TaskCondition(
                        type = c.optString("type", ""),
                        operator = c.optString("operator", "eq"),
                        value = c.optString("value", ""),
                        value2 = c.optString("value2", "")
                    ))
                }
            }
            return ScheduledTask(
                id = id,
                triggerTime = o.optLong("triggerTime", 0L),
                packageName = o.optString("packageName", ""),
                appName = o.optString("appName", ""),
                repeatMode = o.optString("repeatMode", "once"),
                repeatDays = days,
                intervalSeconds = o.optInt("intervalSeconds", 0)
                    .coerceIn(0, ScheduleLimits.MAX_INTERVAL_SECONDS),
                cronExpression = o.optString("cronExpression", ""),
                action = ScheduleStoreCore.normalizeAction(o.optString("action", "notify")),
                toolName = o.optString("toolName", ""),
                toolArgs = o.optString("toolArgs", ""),
                workflowName = o.optString("workflowName", ""),
                appPath = o.optString("appPath", ""),
                command = o.optString("command", ""),
                notificationTitle = o.optString("notificationTitle", ""),
                notificationContent = o.optString("notificationContent", ""),
                conditions = conds,
                conditionMode = o.optString("conditionMode", "and"),
                skipIfNotMet = o.optBoolean("skipIfNotMet", true),
                enabled = o.optBoolean("enabled", true),
                description = o.optString("description", ""),
                prompt = o.optString("prompt", ""),
                sessionId = o.optString("sessionId", "")
            )
        }
    }
}
