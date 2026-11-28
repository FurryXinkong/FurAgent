package net.xinkong.furagent.shared.tools

import org.json.JSONObject

/**
 * MCP 工具桥接的共享逻辑（双端唯一真相源）。
 *
 * 原先手机 McpTools 与桌面 McpTools 的 getTools()/execute() 逐字相同，
 * 只因 McpManager 的 import 路径不同而各写一份。现抽出通用逻辑，
 * 两端只需提供一个把平台 McpManager 适配到 [McpBridge] 的 object。
 */
object McpToolBridge {

    data class ToolView(
        val clientId: String,
        val clientName: String,
        val name: String,
        val description: String,
        val inputSchema: String?
    )

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    interface Bridge {
        fun allTools(): List<ToolView>
        fun isMcpTool(name: String): Boolean
        fun prefixedToolName(clientId: String, toolName: String): String
        suspend fun callTool(name: String, args: JSONObject): ToolResult
    }

    fun getToolDefs(bridge: Bridge): List<ToolDef> =
        bridge.allTools().map { info ->
            val prefixed = bridge.prefixedToolName(info.clientId, info.name)
            ToolDef(
                name = prefixed,
                displayName = "[MCP:${info.clientName}] ${info.name}",
                description = info.description.ifBlank { "MCP tool" },
                paramsSchema = info.inputSchema ?: """{"type":"object","properties":{}}"""
            )
        }

    suspend fun executeTool(bridge: Bridge, name: String, args: JSONObject): ToolResult? =
        if (!bridge.isMcpTool(name)) null else bridge.callTool(name, args)
}
