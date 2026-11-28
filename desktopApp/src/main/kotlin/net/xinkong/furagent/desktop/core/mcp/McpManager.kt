package net.xinkong.furagent.desktop.core.mcp

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.desktop.data.McpConfigStore
import net.xinkong.furagent.shared.util.McpServerConfig
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.McpToolNames
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * MCP 服务器管理器。
 *
 * 职责：
 *  - 启动 / 停止所有启用的 MCP 服务器
 *  - 暴露所有 MCP 工具
 *  - 转发工具调用
 */
object McpManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = ConcurrentHashMap<String, McpClient>()

    /**
     * 缓存关键 按 clientId 排序后的客户端列表。
     *
     * ConcurrentHashMap 的遍历顺序不保证稳定（按 hash 桶，扩容时会变），
     * 直接遍历会导致 MCP 工具顺序每轮可能不同，进而使 tools 数组变化、
     * 前缀缓存失效。统一走这里，保证顺序稳定。
     */
    private fun sortedClients(): List<McpClient> =
        clients.values.sortedBy { it.id }

    private val _clients = MutableStateFlow<List<McpClient>>(emptyList())
    val clientList: StateFlow<List<McpClient>> = _clients.asStateFlow()

    /**
     * 启动所有启用状态的服务器。应在 App 启动时调用。
     */
    fun startAll() {
        val configs = McpConfigStore.list()
        DesktopLogger.info("MCP", "启动 ${configs.size} 个服务器")
        configs.forEach { cfg ->
            if (cfg.enabled) startServer(cfg)
        }
    }

    fun stopAll() {
        clients.values.forEach { scope.launch { it.disconnect() } }
        clients.clear()
        _clients.value = emptyList()
    }

    /** 释放全部资源（含协程作用域）。App 退出时调用。 */
    fun shutdown() {
        clients.values.forEach { it.shutdown() }
        clients.clear()
        _clients.value = emptyList()
        scope.cancel()
    }

    fun startServer(config: McpServerConfig) {
        val existing = clients[config.id]
        if (existing != null) {
            scope.launch { existing.disconnect() }
        }
        val client = McpClient(config)
        clients[config.id] = client
        _clients.value = sortedClients()
        scope.launch { client.connect() }
    }

    fun stopServer(id: String) {
        val c = clients.remove(id) ?: return
        scope.launch { c.disconnect() }
        _clients.value = sortedClients()
    }

    fun reload() {
        stopAll()
        startAll()
    }

    /**
     * 返回所有 MCP 工具。
     * 返回 (clientId, clientName, toolInfo)。
     */
    fun allTools(): List<Triple<String, String, McpClient.McpToolInfo>> {
        val out = mutableListOf<Triple<String, String, McpClient.McpToolInfo>>()
        // 用 sortedClients() 而非 clients.values，保证顺序稳定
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

    /**
     * 判断是否是 MCP 工具名
     */
    fun isMcpTool(name: String): Boolean = McpToolNames.isMcpTool(name)

    /** 工具名前缀：clientId 前 [McpToolNames.SHORT_ID_LENGTH] 位。 */
    fun prefixedToolName(clientId: String, toolName: String): String =
        McpToolNames.prefixedToolName(clientId, toolName)
}
