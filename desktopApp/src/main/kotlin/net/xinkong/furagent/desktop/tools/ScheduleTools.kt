package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.desktop.data.ScheduleStore
import net.xinkong.furagent.desktop.data.ScheduledTask
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.TaskCondition
import org.json.JSONObject
import java.util.*

object ScheduleTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "schedule",
            displayName = "定时任务",
            description = "Scheduled task management (second-level polling / cron / condition triggers). op=create creates a task (action supports notify/run_tool/run_workflow/open_app/run_command/run_agent, with optional trigger_time / repeat_mode / interval_seconds / cron_expression / conditions, etc.); op=list lists all tasks; op=cancel cancels by task_id or keyword. run_tool can call any desktop tool, including PC-related phone-side calls. run_agent makes the AI speak proactively on schedule (prompt required; optional session_id writes the reply back to a session)." +
                    "条件触发类型：time_between / weekday_in / process_running / network_available / command_matches。",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["create","list","cancel"]},"action":{"type":"string"},"description":{"type":"string"},"trigger_time":{"type":"string"},"repeat_mode":{"type":"string","description":"once/weekly/interval/cron. weekly uses repeat_days"},"interval_seconds":{"type":"integer"},"cron_expression":{"type":"string"},"repeat_days":{"type":"string","description":"Weekly repeat days, comma-separated 0-6 (0=Sunday,1=Monday...6=Saturday), e.g. '1,3,5'. Only effective when repeat_mode=weekly"},"notification_title":{"type":"string"},"notification_content":{"type":"string"},"tool_name":{"type":"string"},"tool_args":{"type":"string"},"workflow_name":{"type":"string"},"app_path":{"type":"string"},"command":{"type":"string"},"prompt":{"type":"string"},"session_id":{"type":"string"},"conditions":{"type":"array","items":{"type":"object","properties":{"type":{"type":"string"},"operator":{"type":"string"},"value":{"type":"string"},"value2":{"type":"string"}}}},"condition_mode":{"type":"string"},"skip_if_not_met":{"type":"boolean"},"task_id":{"type":"string"},"keyword":{"type":"string"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    /**
     * @param currentSessionId 当前协程上下文的会话 id（由 DesktopTools.execute 传入），
     *   schedule 创建 run_agent 任务时若未显式指定 session_id，则绑定此会话。
     */
    fun execute(name: String, args: JSONObject, currentSessionId: String = ""): ToolResult? {
        if (name != "schedule") return null
        val op = args.str("op").lowercase()
        return when (op) {
            "create" -> doCreate(args, currentSessionId)
            "list" -> doList()
            "cancel" -> doCancel(args)
            else -> ToolResult.fail("op 只能是 create / list / cancel")
        }
    }

    private fun doCreate(args: JSONObject, currentSessionId: String = ""): ToolResult {
        val action = args.str("action")
        val description = args.str("description")
        if (action !in listOf("notify", "run_tool", "run_workflow", "open_app", "run_command", "run_agent")) {
            return ToolResult.fail("不支持的 action=$action")
        }
        if (description.isBlank()) return ToolResult.fail("description 不能为空")

        val intervalSeconds = args.optInt("interval_seconds", 0)
            .coerceIn(0, ScheduleStore.MAX_INTERVAL_SECONDS)
        val repeatMode = args.strOr("repeat_mode", "once")
        if (repeatMode !in listOf("once", "interval", "daily", "cron")) {
            return ToolResult.fail("不支持的 repeat_mode=$repeatMode")
        }

        val sdf = DateFormats.dateTimeFormatter()
        val triggerStr = args.str("trigger_time")
        val triggerTime: Long = when {
            triggerStr.isNotBlank() -> {
                try {
                    sdf.parse(triggerStr)?.time
                        ?: return ToolResult.fail("时间格式错误：$triggerStr")
                } catch (_: Exception) {
                    return ToolResult.fail("时间格式错误：$triggerStr")
                }
            }
            repeatMode == "interval" -> System.currentTimeMillis() + intervalSeconds * 1000L
            repeatMode == "cron" -> System.currentTimeMillis() + 60_000L
            else -> return ToolResult.fail("非 interval/cron 模式必须提供 trigger_time")
        }

        if (triggerTime < System.currentTimeMillis() && repeatMode != "cron") {
            return ToolResult.fail("触发时间已过去")
        }
        if (repeatMode == "interval" && intervalSeconds < ScheduleStore.MIN_INTERVAL_SECONDS) {
            return ToolResult.fail("interval_seconds 最小 ${ScheduleStore.MIN_INTERVAL_SECONDS}")
        }
        if (repeatMode == "cron" && args.str("cron_expression").isBlank()) {
            return ToolResult.fail("repeat_mode=cron 需要 cron_expression")
        }

        val conds = mutableListOf<TaskCondition>()
        args.optJSONArray("conditions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                conds.add(
                    TaskCondition(
                        type = c.optString("type", ""),
                        operator = c.optString("operator", "eq"),
                        value = c.optString("value", ""),
                        value2 = c.optString("value2", "")
                    )
                )
            }
        }

        // weekly 重复日：与手机端一致，从 repeat_days（逗号分隔的 0-6）解析；
        // 数据模型 ScheduledTask.repeatDays 与 ScheduleStore 的持久化/触发计算均已支持，
        // 此前工具层固定写空导致桌面端无法创建每周重复任务。
        val repeatDays = args.str("repeat_days")
            .split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 0..6 }
        val task = ScheduledTask(
            id = ScheduleStore.newId(),
            triggerTime = triggerTime,
            repeatMode = repeatMode,
            repeatDays = if (repeatMode == "weekly") repeatDays else emptyList(),
            intervalSeconds = if (repeatMode == "interval") intervalSeconds else 0,
            cronExpression = args.str("cron_expression"),
            action = action,
            toolName = args.str("tool_name"),
            toolArgs = args.str("tool_args"),
            workflowName = args.str("workflow_name"),
            appPath = args.str("app_path"),
            command = args.str("command"),
            notificationTitle = args.str("notification_title"),
            notificationContent = args.str("notification_content"),
            prompt = args.str("prompt"),
            // run_agent 未显式指定会话时，自动绑定当前正在执行的会话
            //（否则回复只能走系统通知，不会出现在聊天里）
            // 从参数 currentSessionId 读（由 DesktopTools.execute 传入协程上下文里的值），
            // 不再读已删除的全局 CurrentTaskSession。
            sessionId = args.str("session_id").ifBlank {
                if (action == "run_agent") currentSessionId else ""
            },
            conditions = conds,
            conditionMode = args.optString("condition_mode", "and"),
            skipIfNotMet = args.optBoolean("skip_if_not_met", true),
            description = description
        )

        when (action) {
            "run_tool" -> if (task.toolName.isBlank()) {
                return ToolResult.fail("run_tool 需要 tool_name")
            }
            "run_workflow" -> if (task.workflowName.isBlank()) {
                return ToolResult.fail("run_workflow 需要 workflow_name")
            }
            "open_app" -> if (task.appPath.isBlank()) {
                return ToolResult.fail("open_app 需要 app_path")
            }
            "run_command" -> if (task.command.isBlank()) {
                return ToolResult.fail("run_command 需要 command")
            }
            "run_agent" -> if (task.prompt.isBlank()) {
                return ToolResult.fail("run_agent 需要 prompt")
            }
        }

        ScheduleStore.add(task)

        val nextText = when (repeatMode) {
            "cron" -> "cron: ${task.cronExpression}"
            "interval" -> ScheduleStore.formatInterval(task.intervalSeconds)
            "daily" -> "每天 ${sdf.format(Date(triggerTime))}"
            else -> sdf.format(Date(triggerTime))
        }
        val condText = if (conds.isEmpty()) ""
        else "\n条件（${if (task.conditionMode == "or") "任意" else "全部"}满足）：" +
                conds.joinToString("\n") { c -> "  - ${c.type} ${c.operator} ${c.value}" }

        return ToolResult.ok(
            "已创建定时任务：\n" +
                    "ID：${task.id}\n" +
                    "描述：$description\n" +
                    "动作：$action\n" +
                    "重复：$nextText" + condText
        )
    }

    private fun doList(): ToolResult {
        val list = ScheduleStore.list()
        if (list.isEmpty()) return ToolResult.ok("当前没有定时任务。")
        val sb = StringBuilder("共 ${list.size} 个定时任务：\n\n")
        list.forEachIndexed { i, t ->
            sb.append("${i + 1}. ${t.description}\n")
            sb.append("   ID：${t.id}\n")
            sb.append("   动作：${t.action}")
            if (t.action == "run_tool") sb.append("（${t.toolName}）")
            if (t.action == "run_workflow") sb.append("（${t.workflowName}）")
            if (t.action == "run_command") sb.append("（${t.command.take(40)}）")
            sb.append("\n")
            sb.append("   下次：${DateFormats.formatDateTime(t.triggerTime)}\n")
            val repeat = when (t.repeatMode) {
                "interval" -> "每 ${t.intervalSeconds} 秒"
                "daily" -> "每天"
                "cron" -> "cron: ${t.cronExpression}"
                else -> "单次"
            }
            sb.append("   重复：$repeat\n")
            if (t.conditions.isNotEmpty()) {
                sb.append("   条件：${t.conditions.size} 个（${t.conditionMode}）\n")
            }
            sb.append("\n")
        }
        return ToolResult.ok(sb.toString())
    }

    private fun doCancel(args: JSONObject): ToolResult {
        val taskId = args.str("task_id")
        val keyword = args.str("keyword")
        val list = ScheduleStore.list()
        val target = when {
            taskId.isNotBlank() -> list.firstOrNull { it.id == taskId }
            keyword.isNotBlank() -> list.firstOrNull {
                it.description.contains(keyword, ignoreCase = true)
            }
            else -> null
        } ?: return ToolResult.fail("未找到匹配的任务")
        ScheduleStore.delete(target.id)
        return ToolResult.ok("已取消：${target.description}")
    }
}