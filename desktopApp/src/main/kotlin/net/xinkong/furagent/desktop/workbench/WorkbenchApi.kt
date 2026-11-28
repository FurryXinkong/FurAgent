package net.xinkong.furagent.desktop.workbench

import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.desktop.tools.RuleTools
import net.xinkong.furagent.desktop.wake.FileEventWatcher
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.workbench.AgentWorkBoard
import net.xinkong.furagent.shared.workbench.WorkbenchBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * 工作台对外能力的唯一实现（协议无关）。
 *
 * FurAgent 官方 MCP Server 的 furagent_work_ 系列工具调用这里，
 * 协议层只做 JSON-RPC 封装，避免「同一份能力写两套」。
 *
 * 这里只处理工作台语义；鉴权、协议封装、JSON-RPC 格式交给各自的接入层。
 */
object WorkbenchApi {

    private fun base() = DesktopPaths.dataDir()

    fun status(): JSONObject {
        val stats = AgentWorkBoard.stats(base())
        return JSONObject().apply {
            put("ok", true)
            put("state", stats.state)
            put("pending", stats.pending)
            put("running", stats.running)
            put("done", stats.done)
            put("failed", stats.failed)
            put("work_loop", if (AgentWorkLoop.isRunning) "running" else "stopped")
            put("file_watcher", if (FileEventWatcher.isRunning) "running" else "stopped")
            put("process_watcher", if (ProcessWatcher.isRunning) "running" else "stopped")
        }
    }

    fun events(limit: Int): JSONArray = JSONArray().apply {
        AgentWorkBoard.recent(base(), limit).forEach { put(it.toJson()) }
    }

    /** 上报事件。AI 写的事件规则命中时，规则里的 prompt 优先。 */
    fun submit(body: JSONObject): JSONObject {
        val source = body.optString("source", AgentWorkBoard.SOURCE_SCRIPT)
            .ifBlank { AgentWorkBoard.SOURCE_SCRIPT }
        val kind = body.optString("type", body.optString("kind", "script_event"))
        val title = body.optString("title", kind)
        val detail = body.optString("detail", "")
        val result = WorkbenchBridge.submit(base(), WorkbenchBridge.Submit(
            source = source,
            kind = kind,
            title = title,
            detail = detail,
            prompt = body.optString("prompt", ""),
            fingerprint = body.optString("fingerprint", ""),
            dueAt = body.optLong("due_at", 0L),
            priority = body.optInt("priority", 0),
            action = body.optString("action", AgentWorkBoard.ACTION_AGENT),
            repeatSec = body.optLong("repeat_sec", 0L)
        ))
        if (result.queued) AgentWorkLoop.signal()
        return result.toJson()
    }

    /** 把一件工作交给 agent，等到真正干完再返回（同步委派）。 */
    fun ask(body: JSONObject): JSONObject {
        val prompt = body.optString("prompt", "").trim()
        require(prompt.isNotBlank()) { "missing prompt" }
        val event = AgentWorkBoard.enqueue(
            baseDir = base(),
            source = AgentWorkBoard.SOURCE_SCRIPT,
            kind = "ask",
            title = body.optString("title", "script ask").ifBlank { "script ask" },
            detail = "External client requested work",
            prompt = prompt
        )
        if (event != null) AgentWorkLoop.signal()
        val timeoutMs = body.optLong("timeout_ms", 60_000L).coerceIn(1_000L, 300_000L)
        val deadline = System.currentTimeMillis() + timeoutMs
        var latest = event
        while (latest != null && System.currentTimeMillis() < deadline) {
            latest = AgentWorkBoard.findById(base(), latest.id)
            if (latest?.status == AgentWorkBoard.STATUS_DONE ||
                latest?.status == AgentWorkBoard.STATUS_FAILED) break
            Thread.sleep(200)
        }
        val status = latest?.status ?: "unknown"
        return JSONObject().apply {
            put("ok", status == AgentWorkBoard.STATUS_DONE)
            put("id", event?.id ?: "")
            put("status", status)
            put("result", latest?.result ?: "")
            put("error", latest?.lastError ?: "")
        }
    }

    /** 写审查规则，直接复用 AI 的 rules 工具实现。 */
    fun rules(body: JSONObject): ToolResult? = RuleTools.execute(body)

    /** 列出全部 FurAgent 工具（脚本/MCP 客户端先发现再调用）。 */
    fun listTools(): JSONArray = JSONArray().apply {
        DesktopTools.getToolList().forEach { t ->
            put(JSONObject().apply {
                put("name", t.name)
                put("display_name", t.displayName)
                put("description", t.description)
                put("params_schema", t.paramsSchema)
            })
        }
    }

    /** 调用任意内置工具（绕过 LLM，仍走 FurAgent 既有确认策略）。 */
    suspend fun callTool(body: JSONObject): ToolResult {
        val name = body.optString("name", "")
        require(name.isNotBlank()) { "missing name" }
        val args = when (val raw = body.opt("args")) {
            is JSONObject -> raw
            is String -> try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
            else -> JSONObject()
        }
        return DesktopTools.execute(name, args.toString(), body.optString("session_id", "").ifBlank { null })
    }

    /** 给 MCP 的文本结果统一格式。 */
    fun textResult(text: String, isError: Boolean = false): JSONObject = JSONObject().apply {
        put("content", JSONArray().put(JSONObject().apply {
            put("type", "text")
            put("text", text)
        }))
        if (isError) put("isError", true)
    }
}
