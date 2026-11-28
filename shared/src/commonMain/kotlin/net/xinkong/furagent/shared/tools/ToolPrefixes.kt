package net.xinkong.furagent.shared.tools

/**
 * 工具名前缀（双端唯一真相源）。
 *
 * 前缀同时参与三处判定：工具分类、上下文 token 计费、KV 存储键。
 * 任一处写死字面量都会导致口径漂移，因此统一在此定义。
 */
object ToolPrefixes {
    const val MCP = "mcp__"
    const val PYTOOL = "pytool_"
    const val ENV = "env_"

    fun isMcp(name: String): Boolean = name.startsWith(MCP)
    fun isPytool(name: String): Boolean = name.startsWith(PYTOOL) || name == "pytool"
    fun isEnv(name: String): Boolean = name.startsWith(ENV)
}
