package net.xinkong.furagent.shared.startup

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 启动项：FurAgent 进程启动时自动执行的一条任务（双端唯一真相源）。
 *
 * 三种 type：
 *  - builtin_script  部署在 FurAgent 的自定义脚本（SkillStore 里的脚本名）
 *  - command         系统命令（桌面 cmd/powershell，Android sh -c）
 *  - external_script 自定义外部脚本文件的绝对路径
 *
 * target：脚本名 / 命令文本 / 脚本绝对路径。
 * args：仅 builtin_script 用，透传给脚本的 JSON 参数字符串。
 */
data class StartupItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val type: String = TYPE_BUILTIN,
    val target: String = "",
    val args: String = "",
    val enabled: Boolean = true,
    val timeoutSec: Int = 60,
    /** 执行顺序，小的先跑。 */
    val order: Int = 0,
    /** 最近一次执行结果（display-only，不参与调度）。 */
    val lastOk: Boolean? = null,
    val lastRunAt: Long = 0L,
    val lastOutput: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("type", type)
        put("target", target)
        put("args", args)
        put("enabled", enabled)
        put("timeoutSec", timeoutSec)
        put("order", order)
        if (lastOk != null) put("lastOk", lastOk) else put("lastOk", JSONObject.NULL)
        put("lastRunAt", lastRunAt)
        put("lastOutput", lastOutput)
    }

    companion object {
        const val TYPE_BUILTIN = "builtin_script"
        const val TYPE_COMMAND = "command"
        const val TYPE_EXTERNAL = "external_script"
        val TYPES = listOf(TYPE_BUILTIN, TYPE_COMMAND, TYPE_EXTERNAL)

        fun normalize(raw: String): String = if (raw in TYPES) raw else TYPE_BUILTIN

        fun fromJson(o: JSONObject): StartupItem = StartupItem(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = o.optString("name"),
            type = normalize(o.optString("type")),
            target = o.optString("target"),
            args = o.optString("args"),
            enabled = o.optBoolean("enabled", true),
            timeoutSec = o.optInt("timeoutSec", 60).coerceIn(1, 3600),
            order = o.optInt("order", 0),
            lastOk = if (o.isNull("lastOk")) null else o.optBoolean("lastOk"),
            lastRunAt = o.optLong("lastRunAt", 0L),
            lastOutput = o.optString("lastOutput")
        )
    }
}
