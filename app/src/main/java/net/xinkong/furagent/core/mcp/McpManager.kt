package net.xinkong.furagent.core.mcp

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.data.McpConfigStore
import net.xinkong.furagent.shared.util.McpServerConfig
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.McpToolNames
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * MCP 服务器管理器（Android）。
 *
 * 职责：
 *  - 启动 / 停止所有启用的 MCP 服务器
 *  - 暴露所有 MCP 工具
 *  - 转发工具调用
 */
object McpManager {

    /** 可重建：Activity 销毁只 disconnect，不 cancel 单例 scope，否则后台 Agent 永久失去 MCP。 */
    @Volatile private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = ConcurrentHashMap<String, McpClient>()

    @Volatile private var appContext: Context? = null

    private val _clients = MutableStateFlow<List<McpClient>>(emptyList())
    val clientList: StateFlow<List<McpClient>> = _clients.asStateFlow()

    /**
     * 缓存关键 按 clientId 排序后的客户端列表。
     *
     * ConcurrentHashMap 的遍历顺序不保证稳定（按 hash 桶，扩容时会变），
     * 直接遍历会导致 MCP 工具顺序每轮可能不同，进而使 tools 数组变化、
     * DeepSeek/OpenAI 兼容接口的前缀缓存失效。
     *
     * 与桌面端 McpManager.sortedClients() 行为保持一致。
     */
    private fun sortedClients(): List<McpClient> =
        clients.values.sortedBy { it.id }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun startAll() {
        val ctx = appContext ?: return
        val configs = McpConfigStore.list(ctx)
        AgentLogger.log("MCP", "启动 ${configs.count { it.enabled }} 个服务器")
        configs.forEach { cfg ->
            if (!cfg.enabled) return@forEach
            // Android 无法 spawn 子进程，stdio 传输不支持。
            // 之前没过滤：从桌面端导入一个 stdio 配置到 Android，每次 connect() 都抛
            // "Android 端只支持 http / sse"，然后 scheduleReconnect 无限重试（2s→4s→…→30s 一直循环）。
            if (cfg.transport == "stdio") {
                AgentLogger.log("MCP", "跳过 stdio 配置（Android 不支持）：${cfg.name}")
                return@forEach
            }
            startServer(cfg)
        }
    }

    fun stopAll() {
        clients.values.forEach { it.disconnect() }
        clients.clear()
        _clients.value = emptyList()
    }

    /**
     * 释放全部资源（含协程作用域）。仅在进程真正退出时调用。
     * Activity / 页面销毁请调 [stopAll]，不要 cancel 单例 scope——
     * 否则后台 Agent 轮次里所有 MCP 工具永久不可用，直到进程重启。
     */
    fun shutdown() {
        clients.values.forEach { it.shutdown() }
        clients.clear()
        _clients.value = emptyList()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    fun startServer(config: McpServerConfig) {
        val existing = clients[config.id]
        existing?.disconnect()
        val client = McpClient(config)
        clients[config.id] = client
        _clients.value = sortedClients()
        scope.launch { client.connect() }
    }

    fun stopServer(id: String) {
        val c = clients.remove(id) ?: return
        c.disconnect()
        _clients.value = sortedClients()
    }

    fun reload() {
        stopAll()
        startAll()
    }

    /**
     * 返回所有 MCP 工具。
     * 返回 (clientId, clientName, toolInfo)。
     *
     * 缓存关键 用 sortedClients() 而非 clients.values，保证顺序稳定。
     * 否则每轮 tools 数组里 MCP 工具顺序可能变化，前缀缓存全部失效。
     */
    fun allTools(): List<Triple<String, String, McpClient.McpToolInfo>> {
        val out = mutableListOf<Triple<String, String, McpClient.McpToolInfo>>()
        sortedClients().forEach { c ->
            if (c.state.value is McpClient.State.Ready) {
                c.tools.value.forEach { t ->
                    out.add(Triple(c.id, c.name, t))
                }
            }
        }
        return out
    }

    /**
     * 调用 MCP 工具。
     * 工具名格式："mcp__<clientIdShort>__<toolName>"。
     * 按解析出来的 shortId 实际长度做精确前缀匹配：新名字用 12 位，
     * 历史配置里保存的 8 位名字仍然可用。
     */
    suspend fun callTool(prefixedName: String, args: JSONObject): ToolResult {
        val (shortId, toolName) = McpToolNames.parsePrefixedToolName(prefixedName)
            ?: return ToolResult.fail("Not a valid MCP tool name: $prefixedName")
        val client = clients.values.firstOrNull { it.id.take(shortId.length) == shortId }
            ?: return ToolResult.fail("MCP server not found: $shortId")
        return client.callTool(toolName, args)
    }

    fun isMcpTool(name: String): Boolean = McpToolNames.isMcpTool(name)

    fun prefixedToolName(clientId: String, toolName: String): String =
        McpToolNames.prefixedToolName(clientId, toolName)
}
