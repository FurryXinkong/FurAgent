package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.desktop.core.mcp.McpManager
import net.xinkong.furagent.shared.tools.McpToolBridge
import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONObject

/**
 * 把 MCP 工具桥接到 DesktopTools（共享逻辑在 McpToolBridge）。
 */
object McpTools {

    private val bridge = object : McpToolBridge.Bridge {
        override fun allTools() = McpManager.allTools().map { (id, clientName, info) ->
            McpToolBridge.ToolView(id, clientName, info.name, info.description, info.inputSchema?.toString())
        }
        override fun isMcpTool(name: String) = McpManager.isMcpTool(name)
        override fun prefixedToolName(clientId: String, toolName: String) =
            McpManager.prefixedToolName(clientId, toolName)
        override suspend fun callTool(name: String, args: JSONObject) = McpManager.callTool(name, args)
    }

    fun getTools(): List<McpToolBridge.ToolDef> = McpToolBridge.getToolDefs(bridge)

    suspend fun execute(name: String, args: JSONObject): ToolResult? =
        McpToolBridge.executeTool(bridge, name, args)
}
