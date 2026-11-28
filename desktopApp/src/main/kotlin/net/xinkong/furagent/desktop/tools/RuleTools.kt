package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.wake.FileEventWatcher
import net.xinkong.furagent.shared.rules.FileEventRules
import net.xinkong.furagent.shared.rules.RuleStore
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.workbench.AgentWorkBoard
import org.json.JSONObject

/**
 * 文件事件规则工具：让 AI 自己写审查规则。
 *
 * AI 看到环境里的文件变化（构建日志、测试结果、导出文件），
 * 就用这个工具声明「盯住哪个文件、什么变化、醒来做什么」。
 * 规则命中后由 FileEventWatcher 触发工作轮次，无需用户干预。
 */
object RuleTools {

    data class ToolDef(val name: String, val displayName: String, val description: String, val paramsSchema: String)

    val TOOLS = listOf(
        ToolDef(
            name = "rules",
            displayName = "文件规则",
            description = "Declare rules so you act on environment changes without being asked. " +
                    "Three sources: source=file (default, needs path), source=process (needs process keyword), " +
                    "source=event (external events pushed by scripts through the local gateway, needs event_type). " +
                    "op=add creates/updates a rule (id, source, path/process/event_type, event, match, prompt); " +
                    "op=list shows all; op=remove deletes by id; op=scan checks watched files once; " +
                    "op=status shows watcher state; op=work_status shows the event work queue; op=work_events lists recent events. " +
                    "path uses ~/ to mean the app data directory (e.g. ~/build.log), or an absolute path; ~/dir/* watches a directory. " +
                    "event=line_added fires when newly appended lines match — 'exit 0' triggers exactly once when it appears. " +
                    "event=process_appeared / process_exited fire on process state changes; " +
                    "event=event_matched fires when a script posts a matching event type. " +
                    "cooldown_seconds suppresses repeated triggers. " +
                    "prompt is the instruction delivered to you when the rule fires — write what to do next. " +
                    "Rules are local, deterministic, and cost nothing until they fire. Only add rules that lead to real work.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["add","list","remove","scan","status","work_status","work_events"]},"id":{"type":"string","description":"Stable rule id; reuse it to update an existing rule"},"source":{"type":"string","enum":["file","process","event"],"description":"Default file"},"path":{"type":"string","description":"source=file: ~/relative-to-data-dir or absolute path; ~/dir/* for directory"},"process":{"type":"string","description":"source=process: process name keyword"},"event_type":{"type":"string","description":"source=event: external event type to match"},"event":{"type":"string","enum":["line_added","file_changed","file_created","file_deleted","process_appeared","process_exited","event_matched"]},"contains":{"type":"string","description":"For line_added/event_matched: substring to match"},"regex":{"type":"string","description":"For line_added/event_matched: regex to match"},"case_sensitive":{"type":"boolean","description":"Default true"},"cooldown_seconds":{"type":"integer","description":"Suppress repeated triggers within this window"},"prompt":{"type":"string","description":"What to do when this rule fires"},"once":{"type":"boolean","description":"Fire only once then disable; default false"},"enabled":{"type":"boolean","description":"Default true"}},"required":["op"]}"""
        )
    )

    fun execute(args: JSONObject): ToolResult? {
        if (args.optString("op", "") != "rules" && !isRuleTool(args)) return null
        return when (args.optString("op", "").lowercase()) {
            "add" -> doAdd(args)
            "list" -> doList()
            "remove" -> doRemove(args.optString("id", ""))
            "scan" -> {
                FileEventWatcher.scanOnce()
                ToolResult.ok("Watched files scanned once; matched rules have been triggered.")
            }
            "status" -> ToolResult.ok(
                "File watcher: ${if (FileEventWatcher.isRunning) "running" else "stopped"}.\n" +
                        "Process watcher: ${if (net.xinkong.furagent.desktop.workbench.ProcessWatcher.isRunning) "running" else "stopped"}.\n" +
                        "Work loop: ${if (net.xinkong.furagent.desktop.workbench.AgentWorkLoop.isRunning) "running" else "stopped"}.\n" +
                        "Rules file: ${RuleStore.rulesFileOf(DesktopPaths.dataDir()).absolutePath}"
            )
            "work_status" -> {
                val s = AgentWorkBoard.stats(DesktopPaths.dataDir())
                ToolResult.ok("Work queue state=${s.state}; pending=${s.pending}, running=${s.running}, done=${s.done}, failed=${s.failed}.")
            }
            "work_events" -> {
                val list = AgentWorkBoard.recent(DesktopPaths.dataDir(), 20)
                if (list.isEmpty()) ToolResult.ok("Work queue is empty — waiting for new events.")
                else ToolResult.ok(list.joinToString("\n") { e ->
                    "- ${e.id} [${e.source}/${e.kind}] ${e.status} ${e.title}"
                })
            }
            else -> ToolResult.fail("Supported ops: add / list / remove / scan / status / work_status / work_events")
        }
    }

    private fun isRuleTool(args: JSONObject): Boolean = args.has("id") && args.has("event")

    private fun doAdd(args: JSONObject): ToolResult {
        val source = args.optString("source", "file").trim().lowercase().ifBlank { "file" }
        val path = args.optString("path", "").trim()
        val process = args.optString("process", "").trim()
        val eventType = args.optString("event_type", "").trim()
        if (source == "file" && path.isBlank()) return ToolResult.fail("source=file requires path")
        if (source == "process" && process.isBlank()) return ToolResult.fail("source=process requires process")
        if (source == "event" && eventType.isBlank() && args.optString("contains", "").isBlank()
            && args.optString("regex", "").isBlank()) {
            return ToolResult.fail("source=event requires event_type or a matcher")
        }
        val event = FileEventRules.Event.parse(args.optString("event", ""))
            ?: return ToolResult.fail("Invalid event; use line_added / file_changed / file_created / file_deleted / process_appeared / process_exited / event_matched")
        val key = if (source == "process") process else path.ifBlank { eventType }
        val id = args.optString("id", "").ifBlank { "r_" + key.hashCode().toString(16) }
        val rule = FileEventRules.Rule(
            id = id,
            path = path,
            event = event,
            matcher = FileEventRules.Matcher(
                contains = args.optString("contains", ""),
                regex = args.optString("regex", ""),
                caseSensitive = args.optBoolean("case_sensitive", true)
            ),
            prompt = args.optString("prompt", ""),
            enabled = args.optBoolean("enabled", true),
            once = args.optBoolean("once", false),
            source = source,
            processName = process,
            eventType = eventType,
            cooldownSec = args.optLong("cooldown_seconds", 0L).coerceAtLeast(0L)
        )
        val all = RuleStore.upsertRule(DesktopPaths.dataDir(), rule)
        return ToolResult.ok(
            "Rule '$id' saved: source=$source, event=${event.name.lowercase()}, target=$key. " +
                    "When it fires, the prompt is delivered to you as a work event. Total rules: ${all.size}."
        )
    }

    private fun doList(): ToolResult {
        val rules = RuleStore.loadRules(DesktopPaths.dataDir())
        if (rules.isEmpty()) return ToolResult.ok("No file-watch rules yet. Use op=add to declare one.")
        return ToolResult.ok(rules.joinToString("\n") { r ->
            "- ${r.id}: ${r.path.ifBlank { r.processName.ifBlank { r.eventType } }} [${r.source}/${r.event.name.lowercase()}]" +
                    (if (r.matcher.contains.isNotBlank()) " contains='${r.matcher.contains}'" else "") +
                    (if (r.matcher.regex.isNotBlank()) " regex='${r.matcher.regex}'" else "") +
                    (if (r.enabled) "" else " (disabled)") +
                    (if (r.prompt.isNotBlank()) "\n    prompt: ${r.prompt.take(160)}" else "")
        })
    }

    private fun doRemove(id: String): ToolResult {
        if (id.isBlank()) return ToolResult.fail("id is required")
        val before = RuleStore.loadRules(DesktopPaths.dataDir()).size
        RuleStore.removeRule(DesktopPaths.dataDir(), id)
        val after = RuleStore.loadRules(DesktopPaths.dataDir()).size
        return if (after < before) ToolResult.ok("Rule '$id' removed.")
        else ToolResult.fail("No rule with id '$id'.")
    }
}
