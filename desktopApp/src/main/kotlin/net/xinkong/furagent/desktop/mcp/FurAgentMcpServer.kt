package net.xinkong.furagent.desktop.mcp

import net.xinkong.furagent.shared.util.describe

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import net.xinkong.furagent.desktop.bridge.HttpFileServer
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.primaryLanIp
import net.xinkong.furagent.desktop.system.DesktopLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.*
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

/**
 * FurAgent 官方 MCP Server（Streamable HTTP，2025-03-26 规范）。
 *
 * 让外部 AI 客户端（Claude Desktop / Cursor / WorkBuddy 等）通过标准 MCP 协议
 * 直接调用 FurAgent 能力：发消息、读写设置/会话/记忆、执行任意内置工具等。
 *
 * 安全边界：
 *  - 绑定 0.0.0.0（本机 + 局域网），安全边界由 Bearer token 鉴权把守；默认关闭，需用户手动开启。
 *  - 复用 HttpFileServer 的 token（~/.furagent/config/http_token.txt），
 *    请求需带 Authorization: Bearer <token> 或 ?token=<token>。
 *
 * 并发：furagent_chat 走 runTurn，同一会话并发跑两轮会互相踩（历史互相覆盖），
 * 用 [chatLocks] 按 session_id 串行化；不同会话之间允许并行。
 * 其余工具调用是无状态读写，不需要全局锁——早期的全局 [Mutex] 会让一条 QQ 消息
 * 排在桌面端一个十几万 token 的会话后面干等 300 秒，再被 withTimeout 砍掉，
 * 表现成「完全没反应」。
 */
object FurAgentMcpServer {
    private const val TAG = "McpServer"
    private const val PROTOCOL_VERSION = "2025-03-26"
    private const val SERVER_NAME = "FurAgent"
    private const val SERVER_VERSION = "1.0.0"
    private const val DEFAULT_PORT = 8765

    @Volatile private var server: HttpServer? = null
    @Volatile private var port: Int = 0
    @Volatile private var enabled: Boolean = false
    private val executor = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "FurAgentMcpServer-worker").apply { isDaemon = true }
    }
    // 按会话串行：同一 session_id 不能并发跑两轮（历史会互相覆盖），不同会话可以并行。
    private val chatLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun lockFor(sessionId: String): Mutex =
        chatLocks.computeIfAbsent(sessionId) { Mutex() }

    fun isRunning(): Boolean = server != null
    fun getPort(): Int = port
    fun isEnabled(): Boolean = enabled

    private fun configFile(): File = File(DesktopPaths.configDir(), "mcp_server.json")

    /** 读取用户是否启用了 MCP Server（默认关闭，避免未经同意就开放 API）。 */
    fun loadEnabled(): Boolean = try {
        val f = configFile()
        if (!f.exists()) false else JSONObject(f.readText(Charsets.UTF_8)).optBoolean("enabled", false)
    } catch (e: Throwable) { false }

    /** 保存开关。返回实际运行状态。 */
    fun setEnabled(on: Boolean): Boolean {
        try {
            val dir = DesktopPaths.configDir(); if (!dir.exists()) dir.mkdirs()
            configFile().writeText(JSONObject().put("enabled", on).toString(), Charsets.UTF_8)
        } catch (e: Throwable) {
            DesktopLogger.warn(TAG, "保存开关失败：${e.message}")
        }
        return if (on) {
            if (server == null) start() else port
            isRunning()
        } else {
            stop(); false
        }
    }

    /** 应用启动时按已保存的开关决定是否启动。 */
    fun startIfEnabled() {
        if (loadEnabled() && server == null) start()
    }

    /** 启动。返回实际端口，失败返回 -1。幂等：已启动则直接返回当前端口。 */
    fun start(preferredPort: Int = DEFAULT_PORT): Int {
        if (server != null) return port
        var lastError: Exception? = null
        // 绑 0.0.0.0：本机 + 局域网主网卡都可连（开源通用，主网卡 IP 由 primaryLanIp() 自动判断）。
        // 安全边界交给 token 鉴权（局域网开放后 token 更重要，UI 提供完整显示+一键刷新）。
        for (p in listOf(preferredPort, 0)) {
            try {
                val s = HttpServer.create(InetSocketAddress(InetAddress.getByName("0.0.0.0"), p), 0)
                s.executor = executor
                s.createContext("/mcp") { ex -> handle(ex) }
                s.createContext("/ping") { ex -> respond(ex, 200, "ok".toByteArray(), "text/plain") }
                s.start()
                server = s
                port = s.address.port
                enabled = true
                DesktopLogger.info(TAG, "已启动 MCP Server 于 0.0.0.0:$port（token 短码=${HttpFileServer.getShortCode()}）")
                return port
            } catch (e: Exception) {
                lastError = e
                DesktopLogger.warn(TAG, "端口 $p 启动失败：${e.describe}")
            }
        }
        DesktopLogger.error(TAG, "MCP Server 启动失败：${lastError?.message}")
        return -1
    }

    fun stop() {
        try { server?.stop(0) } catch (e: Exception) {
            DesktopLogger.warn(TAG, "stop 异常：${e.message}")
        }
        server = null
        port = 0
        enabled = false
        DesktopLogger.info(TAG, "MCP Server 已停止")
    }

    /** 局域网地址（主网卡 IP），供同网段设备连接。 */
    fun endpoint(): String = "http://${primaryLanIp().ifBlank { "127.0.0.1" }}:$port/mcp"

    /** 本机回环地址，供本机客户端连接。 */
    fun endpointLocal(): String = "http://127.0.0.1:$port/mcp"

    /** 主网卡 IP（UI 显示用）。 */
    fun lanIp(): String = primaryLanIp()

    private fun handle(ex: HttpExchange) {
        try {
            if (!checkAuth(ex)) {
                respond(ex, 401, jsonBytes(errorObj(null, -32001, "未授权：需要 Bearer token 或 ?token=")), JSON)
                return
            }
            when (ex.requestMethod.uppercase()) {
                "POST" -> handlePost(ex)
                "GET", "DELETE" -> {
                    // Streamable HTTP：GET 可用于建立 SSE；本实现为无状态请求-响应，
                    // 返回 405 明确告知客户端用 POST。DELETE 用于关闭会话，回 204。
                    if (ex.requestMethod.uppercase() == "DELETE") {
                        respond(ex, 204, ByteArray(0), JSON)
                    } else {
                        ex.responseHeaders.set("Allow", "POST")
                        respond(ex, 405, jsonBytes(errorObj(null, -32000, "仅支持 POST（无状态 Streamable HTTP）")), JSON)
                    }
                }
                else -> respond(ex, 405, ByteArray(0), JSON)
            }
        } catch (e: Throwable) {
            DesktopLogger.warn(TAG, "handle 异常：${e.message}")
            try {
                respond(ex, 500, jsonBytes(errorObj(null, -32603, "内部错误：${e.message}")), JSON)
            } catch (_: Throwable) { }
        }
    }

    private fun checkAuth(ex: HttpExchange): Boolean {
        val token = HttpFileServer.getToken()
        if (token.isBlank()) return false
        val auth = ex.requestHeaders.getFirst("Authorization") ?: ""
        val bearer = auth.removePrefix("Bearer ").removePrefix("bearer ").trim()
        val queryToken = ex.requestURI.query?.split('&')?.mapNotNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == "token") kv[1] else null
        }?.firstOrNull() ?: ""
        return bearer == token || queryToken == token
    }

    private fun handlePost(ex: HttpExchange) {
        val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
        val req = try { JSONObject(body) } catch (e: Throwable) {
            respond(ex, 400, jsonBytes(errorObj(null, -32700, "JSON 解析失败：${e.message}")), JSON)
            return
        }
        val id = if (req.has("id") && !req.isNull("id")) req.get("id") else null
        val method = req.optString("method", "")
        val params = req.optJSONObject("params")

        // 通知类消息（无 id）：不需响应体，返回 202 Accepted
        if (id == null) {
            respond(ex, 202, ByteArray(0), JSON)
            return
        }

        when (method) {
            "initialize" -> {
                val result = JSONObject().apply {
                    put("protocolVersion", PROTOCOL_VERSION)
                    put("capabilities", JSONObject().apply {
                        put("tools", JSONObject().apply { put("listChanged", false) })
                    })
                    put("serverInfo", JSONObject().apply {
                        put("name", SERVER_NAME); put("version", SERVER_VERSION)
                    })
                    put("instructions", "FurAgent 官方 API。可发消息、读写设置/会话/记忆、执行任意内置工具。工具名均以 furagent_ 前缀开头。")
                }
                val sessionId = UUID.randomUUID().toString().replace("-", "")
                ex.responseHeaders.set("Mcp-Session-Id", sessionId)
                respond(ex, 200, jsonBytes(successObj(id, result)), JSON)
            }
            "ping" -> respond(ex, 200, jsonBytes(successObj(id, JSONObject())), JSON)
            "tools/list" -> {
                val tools = JSONArray()
                FurAgentMcpTools.TOOLS.forEach { t ->
                    tools.put(JSONObject().apply {
                        put("name", t.name)
                        put("description", t.description)
                        put("inputSchema", t.inputSchema)
                    })
                }
                respond(ex, 200, jsonBytes(successObj(id, JSONObject().apply { put("tools", tools) })), JSON)
            }
            "tools/call" -> {
                val name = params?.optString("name", "") ?: ""
                val args = params?.optJSONObject("arguments") ?: JSONObject()
                // 工具调用可能慢（发消息走模型），在 IO 协程里跑并限时，阻塞等待结果。
                // 只有 furagent_chat 需要按会话加锁；其余工具无状态，直接跑。
                val chatLock = if (name == "furagent_chat") {
                    lockFor(args.optString("session_id", "").ifBlank { "__primary__" })
                } else null
                val result = try {
                    runBlocking {
                        withTimeout(300.seconds) {
                            if (chatLock != null) chatLock.withLock { FurAgentMcpTools.call(name, args, port) }
                            else FurAgentMcpTools.call(name, args, port)
                        }
                    }
                } catch (e: Throwable) {
                    JSONObject().apply {
                        put("content", JSONArray().put(JSONObject().apply {
                            put("type", "text")
                            put("text", "失败：工具执行超时或异常：${e.message}")
                        }))
                        put("isError", true)
                    }
                }
                respond(ex, 200, jsonBytes(successObj(id, result)), JSON)
            }
            else -> respond(ex, 200, jsonBytes(errorObj(id, -32601, "未知方法 $method")), JSON)
        }
    }

    // --- JSON-RPC / HTTP 工具 ---

    private val JSON = "application/json; charset=utf-8"

    private fun successObj(id: Any, result: Any): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0"); put("id", id); put("result", result)
    }

    private fun errorObj(id: Any?, code: Int, message: String): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id) else put("id", JSONObject.NULL)
        put("error", JSONObject().apply { put("code", code); put("message", message) })
    }

    private fun jsonBytes(o: JSONObject): ByteArray = o.toString().toByteArray(Charsets.UTF_8)

    private fun respond(ex: HttpExchange, code: Int, bytes: ByteArray, contentType: String) {
        ex.responseHeaders.set("Content-Type", contentType)
        ex.responseHeaders.set("Cache-Control", "no-store")
        if (bytes.isEmpty()) {
            ex.sendResponseHeaders(code, -1)
        } else {
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }
}
