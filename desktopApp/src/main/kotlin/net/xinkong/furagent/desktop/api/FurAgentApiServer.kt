package net.xinkong.furagent.desktop.api

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import net.xinkong.furagent.desktop.bridge.HttpFileServer
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.mcp.FurAgentMcpTools
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.workbench.WorkbenchApi
import net.xinkong.furagent.shared.events.AgentCompletionEvent
import net.xinkong.furagent.shared.events.AgentEventBus
import net.xinkong.furagent.shared.events.EventEndpoint
import net.xinkong.furagent.shared.events.EventSubscriptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * FurAgent 外部 API（REST，非 MCP）。
 *
 * 与 MCP Server（8765，JSON-RPC）并列：本服务提供普通 HTTP 端点，
 * Python/Node 等开发环境可直接调用，无需实现 MCP 握手与 JSON-RPC 信封。
 *
 * 安全：默认仅绑定 127.0.0.1，复用 HttpFileServer 的 Bearer token；
 *      配置开关持久化在 <configDir>/api_server.json。
 *
 * 端点：
 *  GET  /ping                     健康
 *  GET  /api/status               运行状态与能力清单
 *  POST /api/tasks                {message, session_id?, allow_tools?, allow_memory?}
 *       -> 调用 furagent_chat，返回 {session_id, reply, event_id?}
 *  POST /api/tools/{name}         { ...tool args... } -> 调用任意 furagent_* 工具
 *  GET  /api/events?limit=30      最近完成事件
 *  POST /api/events/subscribe     {url, secret?, events?}
 *  DELETE /api/events/unsubscribe?url=...
 *
 * 所有事件经 AgentEventBus 统一发布，MCP 侧 furagent_events 读取同一总线。
 */
object FurAgentApiServer {
    private const val TAG = "ApiServer"
    private const val DEFAULT_PORT = 8766
    private val JSON = "application/json; charset=utf-8"

    @Volatile private var server: HttpServer? = null
    @Volatile private var port: Int = 0
    private val executor = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "FurAgentApiServer-worker").apply { isDaemon = true }
    }

    fun isRunning(): Boolean = server != null
    fun getPort(): Int = port
    fun endpoint(): String = "http://127.0.0.1:$port"

    private fun configFile(): File = File(DesktopPaths.configDir(), "api_server.json")

    fun loadEnabled(): Boolean = try {
        val f = configFile()
        if (!f.isFile) false else JSONObject(f.readText(Charsets.UTF_8)).optBoolean("enabled", false)
    } catch (_: Throwable) { false }

    fun setEnabled(on: Boolean): Boolean {
        try {
            val dir = DesktopPaths.configDir(); if (!dir.isDirectory) dir.mkdirs()
            configFile().writeText(JSONObject().put("enabled", on).toString(), Charsets.UTF_8)
        } catch (e: Throwable) {
            DesktopLogger.warn(TAG, "save config failed: ${e.message}")
        }
        return if (on) { if (server == null) start() else port; isRunning() } else { stop(); false }
    }

    fun startIfEnabled() { if (loadEnabled() && server == null) start() }

    fun start(preferredPort: Int = DEFAULT_PORT): Int {
        if (server != null) return port
        for (p in listOf(preferredPort, 0)) {
            try {
                val s = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), p), 0)
                s.executor = executor
                s.createContext("/ping") { ex -> respond(ex, 200, "ok".toByteArray(), "text/plain") }
                s.createContext("/api/") { ex -> handle(ex) }
                s.start()
                server = s
                port = s.address.port
                DesktopLogger.info(TAG, "REST API listening on 127.0.0.1:$port")
                return port
            } catch (e: Exception) {
                DesktopLogger.warn(TAG, "bind port $p failed: ${e.message}")
            }
        }
        return -1
    }

    fun stop() {
        try { server?.stop(0) } catch (_: Throwable) { }
        server = null
        port = 0
    }

    private fun handle(ex: HttpExchange) {
        try {
            if (!checkAuth(ex)) {
                respond(ex, 401, json(error("unauthorized: Bearer token or ?token= required")), JSON)
                return
            }
            val path = ex.requestURI.path
            val method = ex.requestMethod.uppercase()
            when {
                path == "/api/status" && method == "GET" ->
                    respond(ex, 200, json(status()), JSON)

                path == "/api/tasks" && method == "POST" -> {
                    val body = readBody(ex)
                    val args = parse(body)
                    if (!args.has("message") || args.optString("message").isBlank()) {
                        respond(ex, 400, json(error("message required")), JSON); return
                    }
                    val result = runBlocking { FurAgentMcpTools.call("furagent_chat", args, port) }
                    val out = JSONObject().apply {
                        put("ok", !result.optBoolean("isError", false))
                        put("result", result)
                    }
                    respond(ex, 200, json(out), JSON)
                }

                path.startsWith("/api/tools/") && method == "POST" -> {
                    val name = path.removePrefix("/api/tools/").trim('/')
                    if (!name.startsWith("furagent_")) {
                        respond(ex, 400, json(error("tool name must start with furagent_")), JSON); return
                    }
                    val args = parse(readBody(ex))
                    val result = runBlocking { FurAgentMcpTools.call(name, args, port) }
                    respond(ex, 200, json(result), JSON)
                }

                path == "/api/events" && method == "GET" -> {
                    val q = queryParams(ex)
                    val limit = q["limit"]?.toIntOrNull() ?: 30
                    val typeFilter = q["type"]
                    val sessionFilter = q["session_id"]
                    val arr = JSONArray(AgentEventBus.recent(100)
                        .filter { typeFilter == null || it.type == typeFilter }
                        .filter { sessionFilter == null || it.sessionId == sessionFilter }
                        .take(limit)
                        .map { it.toJson() })
                    respond(ex, 200, json(JSONObject().put("events", arr)), JSON)
                }

                path == "/api/events" && method == "POST" -> {
                    // 入站事件：外部系统把事件交给 FurAgent 的工作台，AI 决定如何响应。
                    val args = parse(readBody(ex))
                    val result = runCatching { WorkbenchApi.submit(args) }
                        .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
                    respond(ex, 200, json(result), JSON)
                }

                path == "/api/work/ask" && method == "POST" -> {
                    val args = parse(readBody(ex))
                    val result = runCatching { WorkbenchApi.ask(args) }
                        .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
                    respond(ex, 200, json(result), JSON)
                }

                path == "/api/sessions" && method == "GET" -> {
                    val meta = DesktopSessionStore.list().map { m ->
                        JSONObject().apply {
                            put("id", m.id)
                            put("title", m.title)
                            put("updated_at", m.updatedAt)
                            put("message_count", m.messageCount)
                        }
                    }
                    respond(ex, 200, json(JSONObject().put("sessions", JSONArray(meta))), JSON)
                }

                path.startsWith("/api/sessions/") && method == "GET" -> {
                    val id = path.removePrefix("/api/sessions/").trim('/')
                    val session = DesktopSessionStore.load(id)
                    if (session == null) {
                        respond(ex, 404, json(error("session not found")), JSON)
                    } else {
                        respond(ex, 200, json(JSONObject().apply {
                            put("id", session.id)
                            put("title", session.title)
                            put("created_at", session.createdAt)
                            put("updated_at", session.updatedAt)
                            put("message_count", session.messages.size)
                            put("messages", JSONArray(session.messages.map { m ->
                                JSONObject().apply {
                                    put("role", m.role)
                                    put("type", m.type)
                                    put("content", m.content)
                                }
                            }))
                        }), JSON)
                    }
                }

                path == "/api/tools" && method == "GET" -> {
                    val arr = JSONArray(FurAgentMcpTools.TOOLS.map { t ->
                        JSONObject().apply {
                            put("name", t.name)
                            put("description", t.description)
                            put("input_schema", t.inputSchema)
                        }
                    })
                    respond(ex, 200, json(JSONObject().put("tools", arr)), JSON)
                }

                path == "/api/events/subscribe" && method == "POST" -> {
                    val args = parse(readBody(ex))
                    val ep = EventEndpoint.fromJson(args)
                    if (ep == null) {
                        respond(ex, 400, json(error("valid http/https url required")), JSON); return
                    }
                    val configFile = File(DesktopPaths.configDir(), "events.json")
                    val saved = EventSubscriptions.upsert(configFile, ep)
                    respond(ex, if (saved) 200 else 500,
                        json(JSONObject().put("ok", saved).put("endpoint", ep.toJson())), JSON)
                }

                path == "/api/events/unsubscribe" && method == "DELETE" -> {
                    val url = ex.requestURI.query?.split('&')?.firstOrNull { it.startsWith("url=") }
                        ?.removePrefix("url=") ?: ""
                    val configFile = File(DesktopPaths.configDir(), "events.json")
                    val ok = EventSubscriptions.remove(configFile, url)
                    respond(ex, 200, json(JSONObject().put("ok", ok)), JSON)
                }

                else -> respond(ex, 404, json(error("unknown endpoint")), JSON)
            }
        } catch (t: Throwable) {
            DesktopLogger.warn(TAG, "handle failed: ${t.message}")
            try { respond(ex, 500, json(error(t.message ?: "internal error")), JSON) } catch (_: Throwable) { }
        }
    }

    private fun status(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("service", "FurAgent REST API")
        put("version", "1.0.0")
        put("mcp_port", port)
        put("capabilities", JSONArray(listOf(
            "tasks", "tools", "tools.list", "events", "events.publish",
            "events.subscribe", "events.unsubscribe", "work.ask",
            "sessions", "sessions.get"
        )))
        put("event_types", JSONArray(listOf(
            AgentCompletionEvent.TYPE_COMPLETED,
            AgentCompletionEvent.TYPE_FAILED,
            AgentCompletionEvent.TYPE_CANCELLED
        )))
    }

    private fun checkAuth(ex: HttpExchange): Boolean {
        val token = HttpFileServer.getToken()
        if (token.isBlank()) return false
        val bearer = (ex.requestHeaders.getFirst("Authorization") ?: "")
            .removePrefix("Bearer ").removePrefix("bearer ").trim()
        val queryToken = ex.requestURI.query?.split('&')?.mapNotNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == "token") kv[1] else null
        }?.firstOrNull() ?: ""
        return bearer == token || queryToken == token
    }

    private fun readBody(ex: HttpExchange): String =
        ex.requestBody.readBytes().toString(Charsets.UTF_8).ifBlank { "{}" }

    private fun parse(text: String): JSONObject = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }

    private fun queryParams(ex: HttpExchange): Map<String, String> =
        ex.requestURI.query?.split('&')?.mapNotNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size == 2) kv[0] to java.net.URLDecoder.decode(kv[1], "UTF-8") else null
        }?.toMap() ?: emptyMap()

    private fun json(o: JSONObject): ByteArray = o.toString().toByteArray(Charsets.UTF_8)

    private fun error(msg: String): JSONObject = JSONObject().put("ok", false).put("error", msg)

    private fun respond(ex: HttpExchange, code: Int, body: ByteArray, contentType: String) {
        ex.responseHeaders.set("Content-Type", contentType)
        ex.responseHeaders.set("Access-Control-Allow-Origin", "*")
        ex.responseHeaders.set("Access-Control-Allow-Headers", "Authorization, Content-Type")
        ex.responseHeaders.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        ex.sendResponseHeaders(code, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }
}
