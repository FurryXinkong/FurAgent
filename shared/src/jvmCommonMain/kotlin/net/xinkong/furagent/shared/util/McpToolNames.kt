package net.xinkong.furagent.shared.util

/**
 * MCP 工具名的编解码（双端共用）。
 *
 * 格式："mcp__<clientIdShort>__<toolName>"，short 默认取 clientId 前 12 位。
 * 8 位前缀在注册多个 MCP server 时存在碰撞风险（两个工具会互相覆盖），
 * 扩到 12 位把碰撞空间从 2^32 提到 2^48；解析侧兼容历史 8 位名字。
 */
object McpToolNames {

    fun isMcpTool(name: String): Boolean =
        net.xinkong.furagent.shared.tools.ToolPrefixes.isMcp(name)

    const val SHORT_ID_LENGTH = 12

    fun prefixedToolName(clientId: String, toolName: String): String =
        "mcp__${clientId.take(SHORT_ID_LENGTH)}__$toolName"

    /** 解析成 (shortId, toolName)；格式不符返回 null。 */
    fun parsePrefixedToolName(prefixedName: String): Pair<String, String>? {
        val parts = prefixedName.split("__")
        if (parts.size < 3 || parts[0] != "mcp") return null
        val shortId = parts[1]
        val toolName = parts.drop(2).joinToString("__")
        return shortId to toolName
    }
}
