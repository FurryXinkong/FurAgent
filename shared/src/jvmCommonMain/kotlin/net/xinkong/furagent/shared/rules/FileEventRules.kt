package net.xinkong.furagent.shared.rules

import org.json.JSONArray
import org.json.JSONObject

/**
 * 文件事件规则（FurAgent 自有设计，AI 自己写审查规则）。
 *
 * 它不是定时任务，也不是 Chat：它描述「当某个文件发生了某种变化，就唤醒 agent 做某件事」。
 * 典型用法：AI 写一条规则监听构建日志，日志里新增一行包含 `exit 0`，立即被触发去跑下一步。
 *
 * 设计约束（与项目一致）：
 *  - 纯本地规则、零 LLM 调用：匹配是确定性的，AI 只负责写规则和处理命中后的事件；
 *  - 差分基于「上一次快照」，不是全文重扫，成本低；
 *  - 规则由 AI 写进 rules.json，宽松解析（缺字段有默认值、坏规则跳过不影响其他规则）。
 */
object FileEventRules {

    /** 事件类型。 */
    enum class Event {
        FILE_CHANGED,     // 内容变化（hash 不同）
        LINE_ADDED,       // 新增行里出现匹配
        FILE_CREATED,     // 文件从无到有
        FILE_DELETED,     // 文件从有到无
        PROCESS_APPEARED, // 进程出现
        PROCESS_EXITED,   // 进程消失
        EVENT_MATCHED;    // 外部事件（脚本/webhook）类型匹配

        companion object {
            fun parse(raw: String?): Event? = when (raw?.trim()?.lowercase()) {
                "file_changed", "changed", "modified" -> FILE_CHANGED
                "line_added", "line", "append" -> LINE_ADDED
                "file_created", "created" -> FILE_CREATED
                "file_deleted", "deleted" -> FILE_DELETED
                "process_appeared", "process_started" -> PROCESS_APPEARED
                "process_exited", "process_stopped" -> PROCESS_EXITED
                "event_matched", "event" -> EVENT_MATCHED
                else -> null
            }
        }
    }

    /** 匹配器：只在 LINE_ADDED 时用，判断新增行是否符合。 */
    data class Matcher(
        val contains: String = "",
        val regex: String = "",
        val caseSensitive: Boolean = true
    ) {
        fun matches(line: String): Boolean {
            if (contains.isNotBlank()) {
                val hit = if (caseSensitive) line.contains(contains)
                          else line.contains(contains, ignoreCase = true)
                if (hit) return true
            }
            if (regex.isNotBlank()) {
                return try {
                    Regex(regex, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                        .containsMatchIn(line)
                } catch (_: Exception) { false }
            }
            // 没给任何条件 = 匹配所有新增行
            return contains.isBlank() && regex.isBlank()
        }

        fun toJson(): JSONObject = JSONObject().apply {
            if (contains.isNotBlank()) put("contains", contains)
            if (regex.isNotBlank()) put("regex", regex)
            if (!caseSensitive) put("case_sensitive", false)
        }

        companion object {
            fun fromJson(o: JSONObject?): Matcher {
                if (o == null) return Matcher()
                return Matcher(
                    contains = o.optString("contains", ""),
                    regex = o.optString("regex", ""),
                    caseSensitive = o.optBoolean("case_sensitive", true)
                )
            }
        }
    }

    /** 一条规则。 */
    data class Rule(
        val id: String,
        val path: String = "",
        val event: Event,
        val matcher: Matcher = Matcher(),
        /** 命中后要给 agent 的提示，写清楚「醒来做什么」。 */
        val prompt: String = "",
        val enabled: Boolean = true,
        /** 命中后是否只触发一次（一次性规则），默认 false = 每次变化都触发。 */
        val once: Boolean = false,
        /** 事件来源：file（默认）/ process / event（脚本或 webhook 上报）。 */
        val source: String = "file",
        /** source=process 时匹配的进程名关键字。 */
        val processName: String = "",
        /** source=event 时匹配的事件类型，支持 matcher 的 contains/regex。 */
        val eventType: String = "",
        /** 两次触发之间的冷却秒数，防止抖动的日志/进程把 agent 反复叫醒。 */
        val cooldownSec: Long = 0L,
        /** 上次触发时间，由规则引擎写入；持久化用于重启后仍遵守冷却。 */
        val firedAt: Long = 0L
    ) {
        fun isCooling(now: Long): Boolean =
            cooldownSec > 0 && firedAt > 0 && now - firedAt < cooldownSec * 1000L

        /** 触发后更新冷却时间与一次性开关。 */
        fun markFired(now: Long): Rule = copy(
            firedAt = now,
            enabled = if (once) false else enabled
        )

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            if (path.isNotBlank()) put("path", path)
            put("event", event.name.lowercase())
            if (event == Event.LINE_ADDED || event == Event.EVENT_MATCHED) put("match", matcher.toJson())
            if (prompt.isNotBlank()) put("prompt", prompt)
            put("enabled", enabled)
            if (once) put("once", true)
            if (source != "file") put("source", source)
            if (processName.isNotBlank()) put("process", processName)
            if (eventType.isNotBlank()) put("event_type", eventType)
            if (cooldownSec > 0) put("cooldown_seconds", cooldownSec)
            if (firedAt > 0) put("fired_at", firedAt)
        }

        companion object {
            fun fromJson(o: JSONObject): Rule? {
                val path = o.optString("path", "").trim()
                val source = o.optString("source", "file").trim().lowercase()
                    .ifBlank { "file" }
                val process = o.optString("process", "").trim()
                val eventType = o.optString("event_type", "").trim()
                if (path.isBlank() && source == "file") return null
                if (source == "process" && process.isBlank()) return null
                if (source == "event" && eventType.isBlank() &&
                    o.optJSONObject("match") == null) return null
                val event = Event.parse(o.optString("event", "")) ?: return null
                val key = if (source == "process") process else path.ifBlank { eventType }
                return Rule(
                    id = o.optString("id", "").ifBlank { "r_" + key.hashCode().toString(16) },
                    path = path,
                    event = event,
                    matcher = Matcher.fromJson(o.optJSONObject("match")),
                    prompt = o.optString("prompt", ""),
                    enabled = o.optBoolean("enabled", true),
                    once = o.optBoolean("once", false),
                    source = source,
                    processName = process,
                    eventType = eventType,
                    cooldownSec = o.optLong("cooldown_seconds", 0L).coerceAtLeast(0L),
                    firedAt = o.optLong("fired_at", 0L)
                )
            }
        }
    }

    /** 文件快照：只存差分所需的最小信息，不存全文。 */
    data class Snapshot(
        val path: String,
        val hash: String,
        val lineCount: Int,
        val lastLine: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("path", path)
            put("hash", hash)
            put("line_count", lineCount)
            if (lastLine.isNotBlank()) put("last_line", lastLine)
        }

        companion object {
            fun fromJson(o: JSONObject): Snapshot = Snapshot(
                path = o.optString("path", ""),
                hash = o.optString("hash", ""),
                lineCount = o.optInt("line_count", 0),
                lastLine = o.optString("last_line", "")
            )
        }
    }

    /** 命中结果。 */
    data class Hit(
        val rule: Rule,
        val matchedLines: List<String> = emptyList(),
        val detail: String = ""
    )

    /**
     * 对单个文件评估所有规则。
     *
     * @param path 当前文件路径（规则里的 path 会与它做精确/后缀匹配）
     * @param previous 上一次快照；null 表示第一次看到这个文件
     * @param current 当前快照
     * @param addedLines 本次新增的行（仅 LINE_ADDED 用；由平台层差分得到）
     */
    fun evaluate(
        path: String,
        previous: Snapshot?,
        current: Snapshot,
        addedLines: List<String>,
        rules: List<Rule>,
        now: Long = System.currentTimeMillis()
    ): List<Hit> {
        val hits = mutableListOf<Hit>()
        for (rule in rules) {
            if (!rule.enabled || rule.isCooling(now)) continue
            if (!pathMatches(rule.path, path)) continue

            when (rule.event) {
                Event.FILE_CREATED -> if (previous == null) {
                    hits += Hit(rule, detail = "file created: $path")
                }
                Event.FILE_DELETED -> Unit // 删除时 current 不存在，由 evaluateDeletion 处理
                Event.FILE_CHANGED -> if (previous != null && previous.hash != current.hash) {
                    hits += Hit(rule, detail = "file changed: $path")
                }
                Event.LINE_ADDED -> {
                    val matched = addedLines.filter { rule.matcher.matches(it) }
                    if (matched.isNotEmpty()) {
                        hits += Hit(rule, matchedLines = matched.take(20),
                            detail = "${matched.size} new line(s) matched in $path")
                    }
                }
                // 进程与外部事件由各自的 evaluate 处理，这里显式跳过。
                Event.PROCESS_APPEARED, Event.PROCESS_EXITED, Event.EVENT_MATCHED -> Unit
            }
        }
        return hits
    }

    /** 文件被删除时的评估。 */
    fun evaluateDeletion(
        path: String,
        rules: List<Rule>,
        now: Long = System.currentTimeMillis()
    ): List<Hit> =
        rules.filter {
            it.enabled && !it.isCooling(now) &&
                it.event == Event.FILE_DELETED && pathMatches(it.path, path)
        }.map { Hit(it, detail = "file deleted: $path") }

    /** 进程出现/消失的评估（由平台层对进程快照做差分后调用）。 */
    fun evaluateProcess(
        processName: String,
        appeared: Boolean,
        rules: List<Rule>,
        now: Long = System.currentTimeMillis()
    ): List<Hit> {
        val wanted = if (appeared) Event.PROCESS_APPEARED else Event.PROCESS_EXITED
        return rules.filter { r ->
            r.enabled && r.event == wanted && !r.isCooling(now) &&
                (r.processName.isBlank() ||
                    processName.contains(r.processName, ignoreCase = true))
        }.map { Hit(rule = it, detail = "process ${if (appeared) "appeared" else "exited"}: $processName") }
    }

    /**
     * 外部事件评估：第三方脚本 / webhook 上报的事件类型。
     * event_type 与 detail 一起交给 matcher，AI 可以用 contains 或 regex 精确挑事件。
     */
    fun evaluateExternal(
        eventType: String,
        detail: String,
        rules: List<Rule>,
        now: Long = System.currentTimeMillis()
    ): List<Hit> {
        val text = "$eventType $detail"
        return rules.filter { r ->
            val typeOk = r.eventType.isBlank() || r.eventType.equals(eventType, ignoreCase = true)
            r.enabled && r.event == Event.EVENT_MATCHED && !r.isCooling(now) &&
                typeOk && r.matcher.matches(text)
        }.map { Hit(rule = it, detail = "event: $eventType - ${detail.take(300)}") }
    }

    /**
     * 路径匹配：精确相等，或以 "/" 结尾的目录前缀，或 "*" 后缀通配。
     * 不做正则——路径匹配用正则太容易误伤，且 AI 写错规则会静默失效。
     */
    fun pathMatches(pattern: String, path: String): Boolean {
        var p = pattern.replace('\\', '/').trim().trimEnd('/')
        val actual = path.replace('\\', '/').trim().trimEnd('/')
        if (p == actual) return true

        // 先剥 ~/（相对用户数据根），再处理 /* （目录通配）——顺序反了会漏掉 ~/logs/* 这种组合。
        val homeRelative = p.startsWith("~/")
        if (homeRelative) p = p.removePrefix("~/").trimStart('/')

        if (p.endsWith("/*")) {
            val dir = p.removeSuffix("/*").trimEnd('/')
            if (dir.isEmpty()) return true
            return if (homeRelative) actual.contains("/$dir/") || actual.startsWith("$dir/")
                   else actual.startsWith("$dir/")
        }
        if (homeRelative) return actual == p || actual.endsWith("/$p")
        return false
    }

    /** 规则列表解析：宽松，坏规则跳过。 */
    fun parseRules(json: String): List<Rule> = try {
        val arr = if (json.trim().startsWith("[")) JSONArray(json)
                  else JSONObject(json).optJSONArray("rules") ?: JSONArray()
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> Rule.fromJson(o) } }
    } catch (_: Exception) { emptyList() }

    /** 规则列表序列化。 */
    fun serializeRules(rules: List<Rule>): String =
        JSONArray().apply { rules.forEach { put(it.toJson()) } }.toString(2)

    /** 快照表解析/序列化。 */
    fun parseSnapshots(json: String): Map<String, Snapshot> = try {
        val o = JSONObject(json)
        val out = mutableMapOf<String, Snapshot>()
        o.keys().forEach { key ->
            o.optJSONObject(key)?.let { out[key] = Snapshot.fromJson(it) }
        }
        out
    } catch (_: Exception) { emptyMap() }

    fun serializeSnapshots(snapshots: Map<String, Snapshot>): String =
        JSONObject().apply { snapshots.forEach { (k, v) -> put(k, v.toJson()) } }.toString(2)
}
