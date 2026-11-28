package net.xinkong.furagent.shared.util

import net.xinkong.furagent.shared.*
import org.json.JSONObject
import java.io.File

/**
 * 用量 / 回溯状态的磁盘实现（双端共用）。
 *
 * 与 ContentHandleStore.init 同一模式：进程启动时传入数据根目录，
 * 内部建 context_state 子目录并立刻恢复两个全局 store。
 * 所有 IO 都用 runCatching 包裹——状态文件损坏不能拖垮启动。
 */
object ContextStateJvm {

    private var dir: File? = null

    fun init(baseDir: File) {
        dir = File(baseDir, "context_state").apply { mkdirs() }
        val p = object : ContextStatePersistence {
            override fun loadUsage(): UsagePersisted = readUsage()
            override fun saveUsage(snapshot: UsagePersisted) = writeUsage(snapshot)
            override fun loadTrace(): TracePersisted = readTrace()
            override fun saveTrace(snapshot: TracePersisted) = writeTrace(snapshot)
        }
        ContextUsageStore.initPersistence(p)
        ContextTraceStore.initPersistence(p)
    }

    // 用量

    private fun usageFile(): File? = dir?.let { File(it, "usage.json") }

    private fun readUsage(): UsagePersisted {
        val raw = runCatching { usageFile()?.takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
            ?: return UsagePersisted()
        return runCatching {
            val o = JSONObject(raw)
            val sessions = mutableMapOf<String, ContextUsage>()
            val arr = o.optJSONObject("sessions")
            if (arr != null) {
                val keys = arr.keys()
                while (keys.hasNext()) {
                    val sid = keys.next()
                    val u = arr.optJSONObject(sid) ?: continue
                    sessions[sid] = ContextUsage(
                        systemTokens = u.optInt("systemTokens"),
                        toolsTokens = u.optInt("toolsTokens"),
                        messagesTokens = u.optInt("messagesTokens"),
                        connectorTokens = u.optInt("connectorTokens"),
                        skillTokens = u.optInt("skillTokens"),
                        budgetK = u.optInt("budgetK", 100),
                        sessionId = u.optString("sessionId", sid)
                    )
                }
            }
            val hasBudget = o.optBoolean("budgetKSet", false)
            UsagePersisted(
                bySession = sessions,
                activeSessionId = o.optString("active", ""),
                userBudgetK = if (hasBudget) o.optInt("budgetK") else null
            )
        }.getOrElse { UsagePersisted() }
    }

    private fun writeUsage(s: UsagePersisted) {
        val f = usageFile() ?: return
        runCatching {
            val sessions = JSONObject()
            s.bySession.forEach { (sid, u) ->
                sessions.put(sid, JSONObject().apply {
                    put("systemTokens", u.systemTokens)
                    put("toolsTokens", u.toolsTokens)
                    put("messagesTokens", u.messagesTokens)
                    put("connectorTokens", u.connectorTokens)
                    put("skillTokens", u.skillTokens)
                    put("budgetK", u.budgetK)
                    put("sessionId", u.sessionId)
                })
            }
            val o = JSONObject().apply {
                put("active", s.activeSessionId)
                put("budgetKSet", s.userBudgetK != null)
                put("budgetK", s.userBudgetK ?: 100)
                put("sessions", sessions)
            }
            f.writeText(o.toString(), Charsets.UTF_8)
        }
    }

    // 回溯

    private fun traceFile(): File? = dir?.let { File(it, "trace.json") }

    private fun readTrace(): TracePersisted {
        val raw = runCatching { traceFile()?.takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
            ?: return TracePersisted()
        return runCatching {
            val o = JSONObject(raw)
            val c = o.optJSONObject("compaction")
            val record = if (c == null) null else CompactionRecord(
                summary = c.optString("summary"),
                savedChars = c.optInt("savedChars"),
                source = c.optString("source"),
                trigger = c.optString("trigger"),
                atMillis = c.optLong("atMillis")
            )
            val bySession = mutableMapOf<String, SessionTokenTotals>()
            val sessionsObj = o.optJSONObject("bySession")
            sessionsObj?.keys()?.let { keys ->
                while (keys.hasNext()) {
                    val sid = keys.next()
                    val t = sessionsObj.optJSONObject(sid) ?: continue
                    bySession[sid] = SessionTokenTotals(
                        t.optLong("prompt"), t.optLong("completion"), t.optInt("apiCalls")
                    )
                }
            }
            TracePersisted(
                sessionId = o.optString("sessionId"),
                cumulativePrompt = o.optLong("cumulativePrompt"),
                cumulativeCompletion = o.optLong("cumulativeCompletion"),
                apiCalls = o.optInt("apiCalls"),
                compaction = record,
                bySession = bySession.toMap()
            )
        }.getOrElse { TracePersisted() }
    }

    private fun writeTrace(s: TracePersisted) {
        val f = traceFile() ?: return
        runCatching {
            val o = JSONObject().apply {
                put("sessionId", s.sessionId)
                put("cumulativePrompt", s.cumulativePrompt)
                put("cumulativeCompletion", s.cumulativeCompletion)
                put("apiCalls", s.apiCalls)
                val sessions = JSONObject()
                s.bySession.forEach { (sid, t) ->
                    sessions.put(sid, JSONObject().apply {
                        put("prompt", t.prompt)
                        put("completion", t.completion)
                        put("apiCalls", t.apiCalls)
                    })
                }
                put("bySession", sessions)
                s.compaction?.let { c ->
                    put("compaction", JSONObject().apply {
                        put("summary", c.summary)
                        put("savedChars", c.savedChars)
                        put("source", c.source)
                        put("trigger", c.trigger)
                        put("atMillis", c.atMillis)
                    })
                }
            }
            f.writeText(o.toString(), Charsets.UTF_8)
        }
    }
}
