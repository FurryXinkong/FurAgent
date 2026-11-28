package net.xinkong.furagent.shared.workbench

import net.xinkong.furagent.shared.rules.FileEventRules
import net.xinkong.furagent.shared.rules.RuleStore
import org.json.JSONObject
import java.io.File

/**
 * 工作台提交桥：桌面 MCP、Android 闹钟、Python 条件脚本共用这一份语义实现。
 *
 * 协议无关：只做「规则命中 → prompt 决定 → 去重排队」，不碰 LLM 与 UI。
 * Python 脚本只要在 stdout 写一行 FURAGENT_EVENT:{...} 或 FURAGENT_ASK:{...}，
 * 宿主运行时就把这行转成工单——这是 FurAgent 给 AI 写脚本的最小 API。
 */
object WorkbenchBridge {

    const val SCRIPT_EVENT_PREFIX = "FURAGENT_EVENT:"
    const val SCRIPT_ASK_PREFIX = "FURAGENT_ASK:"

    data class Submit(
        val source: String = AgentWorkBoard.SOURCE_SCRIPT,
        val kind: String = "script_event",
        val title: String = "",
        val detail: String = "",
        val prompt: String = "",
        val fingerprint: String = "",
        val dueAt: Long = 0L,
        val priority: Int = 0,
        val action: String = AgentWorkBoard.ACTION_AGENT,
        val repeatSec: Long = 0L,
        val sessionId: String = ""
    ) {
        companion object {
            fun fromJson(o: JSONObject, ask: Boolean): Submit = Submit(
                source = o.optString("source", AgentWorkBoard.SOURCE_SCRIPT),
                kind = o.optString("kind", if (ask) "ask" else "script_event"),
                title = o.optString("title", ""),
                detail = o.optString("detail", ""),
                prompt = o.optString("prompt", ""),
                fingerprint = o.optString("fingerprint", ""),
                dueAt = o.optLong("due_at", 0L),
                priority = o.optInt("priority", 0),
                action = o.optString("action", AgentWorkBoard.ACTION_AGENT),
                repeatSec = o.optLong("repeat_sec", 0L),
                sessionId = o.optString("session_id", "")
            )
        }
    }

    data class Result(
        val ok: Boolean,
        val queued: Boolean,
        val id: String,
        val matchedRules: Int,
        val error: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("queued", queued)
            put("id", id)
            put("matched_rules", matchedRules)
            if (error.isNotBlank()) put("error", error)
        }
    }

    /** 唯一的提交实现：外部脚本、MCP、闹钟、文件/进程事件都走这里。 */
    @Synchronized
    fun submit(
        baseDir: File,
        input: Submit,
        now: Long = System.currentTimeMillis()
    ): Result {
        val source = input.source.ifBlank { AgentWorkBoard.SOURCE_SCRIPT }
        val kind = input.kind.ifBlank { "script_event" }
        val title = input.title.ifBlank { kind }
        var prompt = input.prompt

        val allRules = RuleStore.loadRules(baseDir)
        val hits = FileEventRules.evaluateExternal(
            kind, input.detail, allRules.filter { it.source == "event" }, now
        )
        if (hits.isNotEmpty() && prompt.isBlank()) {
            prompt = hits.joinToString("\n") { it.rule.prompt }
        }
        if (hits.isNotEmpty()) {
            RuleStore.saveRules(baseDir, allRules.map {
                if (hits.any { h -> h.rule.id == it.id }) it.markFired(now) else it
            })
        }

        val event = AgentWorkBoard.enqueue(
            baseDir = baseDir,
            source = source,
            kind = kind,
            title = title,
            detail = input.detail,
            prompt = prompt,
            fingerprint = input.fingerprint.ifBlank {
                AgentWorkBoard.fingerprint(
                    source, kind, "$title|${input.detail}|${hits.joinToString { it.rule.id }}"
                )
            },
            now = now,
            dueAt = input.dueAt,
            priority = input.priority,
            action = input.action,
            repeatSec = input.repeatSec,
            sessionId = input.sessionId
        )
        return Result(
            ok = event != null,
            queued = event != null,
            id = event?.id ?: "",
            matchedRules = hits.size
        )
    }

    /** 解析脚本 stdout 的一行协议输出；非协议行返回 null。 */
    fun parseScriptLine(line: String): Submit? {
        val trimmed = line.trim()
        val ask = trimmed.startsWith(SCRIPT_ASK_PREFIX)
        if (!ask && !trimmed.startsWith(SCRIPT_EVENT_PREFIX)) return null
        val raw = trimmed.substringAfter(":").trim()
        if (raw.isBlank()) return null
        val o = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return null
        }
        return Submit.fromJson(o, ask)
    }

    /** 把一次脚本运行的全部输出扫一遍，命中协议行就排队。 */
    fun ingestScriptOutput(
        baseDir: File,
        output: String,
        now: Long = System.currentTimeMillis()
    ): List<Result> = output.lineSequence()
        .mapNotNull { parseScriptLine(it) }
        .map { submit(baseDir, it, now) }
        .toList()
}
