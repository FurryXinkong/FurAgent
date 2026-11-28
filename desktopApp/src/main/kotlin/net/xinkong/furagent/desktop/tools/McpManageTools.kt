package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import net.xinkong.furagent.desktop.core.mcp.McpClient
import net.xinkong.furagent.desktop.core.mcp.McpManager
import net.xinkong.furagent.desktop.data.McpConfigStore
import net.xinkong.furagent.shared.util.McpServerConfig
import net.xinkong.furagent.desktop.data.desktopSummary
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.JsonFile
import net.xinkong.furagent.shared.util.McpManageContract
import net.xinkong.furagent.shared.util.ProtocolText
import org.json.JSONObject
import java.util.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * MCP 服务器管理工具（供 AI 调用）：接入 / 删除 / 测试 / 启停。
 *
 * 写入与设置页同一份 mcp.json，改完立即重连，新工具下一轮自动可用。
 */
object McpManageTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            McpManageContract.TOOL_NAME,
            "MCP 管理",
            McpManageContract.description(android = false),
            McpManageContract.paramsSchema(android = false)
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    private fun keyOf(args: JSONObject): String =
        args.str("id").ifBlank { args.str("name") }

    private fun stateText(id: String): String {
        val c = McpManager.clientList.value.firstOrNull { it.id == id } ?: return ProtocolText.NOT_CONNECTED
        return when (val s = c.state.value) {
            is McpClient.State.Ready -> "${ProtocolText.READY} (${c.tools.value.size}${ProtocolText.TOOLS_SUFFIX}"
            is McpClient.State.Error -> "${ProtocolText.ERROR}${s.msg}"
            is McpClient.State.Connecting -> ProtocolText.CONNECTING
            else -> ProtocolText.NOT_CONNECTED
        }
    }

    private fun findCfg(key: String): McpServerConfig? =
        McpManageContract.find(McpConfigStore.list(), key)

    private fun discoveredTools(id: String): String {
        val c = McpManager.clientList.value.firstOrNull { it.id == id } ?: return "${ProtocolText.NOT_CONNECTED}; ${ProtocolText.RUN_OP_TEST_VERIFY}"
        if (c.state.value !is McpClient.State.Ready) return "${ProtocolText.NOT_READY}; ${ProtocolText.RUN_OP_TEST_VERIFY}"
        val t = c.tools.value
        return if (t.isEmpty()) ProtocolText.NONE else t.joinToString(", ") { it.name }
    }

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != "mcp_manage") return null
        return try {
            ToolResult.ok(run(args))
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            ToolResult.fail("${ProtocolText.FAILED}${ProtocolText.MCP_SERVER} management: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun run(args: JSONObject): String {
        val op = args.str("op").lowercase()
        val all = { McpConfigStore.list() }
        return when (op) {
            "list" -> {
                val list = all()
                if (list.isEmpty()) return ProtocolText.NO_MCP_SERVERS
                buildString {
                    appendLine("${list.size} ${ProtocolText.MCP_SERVERS_CONNECTED}")
                    list.forEach { cfg ->
                        appendLine("- ${cfg.name} | id=${cfg.id} | ${cfg.transport} | ${cfg.desktopSummary()} | enabled=${cfg.enabled} | ${ProtocolText.STATUS} ${stateText(cfg.id)}")
                    }
                }.trim()
            }
            "add" -> {
                val cfg = McpServerConfig(
                    id = args.str("id").ifBlank { UUID.randomUUID().toString() },
                    name = args.str("name"),
                    transport = args.strOr("transport", "http").lowercase(),
                    command = args.str("command"),
                    args = JsonFile.jsonArrayToStringList(args.optJSONArray("args")),
                    env = JsonFile.jsonObjectToStringMap(args.optJSONObject("env") ?: JSONObject()),
                    url = args.str("url"),
                    headers = JsonFile.jsonObjectToStringMap(args.optJSONObject("headers") ?: JSONObject()),
                    enabled = args.optBoolean("enabled", true)
                )
                McpManageContract.validate(cfg, android = false)?.let { return "${ProtocolText.FAILED}$it" }
                McpConfigStore.add(cfg)
                if (cfg.enabled) McpManager.startServer(cfg)
                "${ProtocolText.CONNECTED_MCP_SERVER} ${cfg.name} (id=${cfg.id}, ${cfg.transport} ${cfg.desktopSummary()}). ${ProtocolText.RUN_OP_TEST_VERIFY}, then ${ProtocolText.LOAD_MCP_TOOLS}"
            }
            "get" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "${ProtocolText.FAILED}get ${ProtocolText.OP_REQUIRES_ID}"
                val cfg = findCfg(key) ?: return "${ProtocolText.FAILED}${ProtocolText.MCP_SERVER} \"$key\" ${ProtocolText.SERVER_NOT_FOUND} (${ProtocolText.USE_OP_LIST_CHECK})"
                buildString {
                    appendLine(McpManageContract.renderConfig(cfg))
                    appendLine("- ${ProtocolText.STATUS} ${stateText(cfg.id)}")
                    append("${ProtocolText.DISCOVERED_TOOLS} ${discoveredTools(cfg.id)}")
                }
            }
            "update" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "${ProtocolText.FAILED}update ${ProtocolText.OP_REQUIRES_ID}"
                val old = findCfg(key) ?: return "${ProtocolText.FAILED}${ProtocolText.MCP_SERVER} \"$key\" ${ProtocolText.SERVER_NOT_FOUND} (${ProtocolText.USE_OP_LIST_CHECK})"
                val next = McpManageContract.applyUpdate(old, args)
                McpManageContract.validate(next, android = false)?.let { return "${ProtocolText.FAILED}$it" }
                McpConfigStore.update(next)
                val reconnect = McpManageContract.connectionChanged(old, next) || old.enabled != next.enabled
                when {
                    !next.enabled -> McpManager.stopServer(old.id)
                    reconnect -> McpManager.startServer(next)
                }
                "${ProtocolText.UPDATED_MCP_SERVER} ${next.name} (id=${next.id}). ${ProtocolText.CHANGES_SAVED} ${if (reconnect) ProtocolText.RECONNECTED else ProtocolText.NO_RECONNECT}. ${ProtocolText.USE_LIST_TOOLS}"
            }
            "remove" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "${ProtocolText.FAILED}remove ${ProtocolText.OP_REQUIRES_ID}"
                val cfg = all().firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }
                    ?: return "${ProtocolText.FAILED}${ProtocolText.MCP_SERVER} \"$key\" ${ProtocolText.SERVER_NOT_FOUND} (${ProtocolText.USE_OP_LIST_CHECK})"
                McpManager.stopServer(cfg.id)
                McpConfigStore.delete(cfg.id)
                "${ProtocolText.REMOVED_MCP_SERVER} ${cfg.name} (id=${cfg.id}); ${ProtocolText.TOOLS_OFFLINE}"
            }
            "test" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "${ProtocolText.FAILED}test ${ProtocolText.OP_REQUIRES_ID}"
                val cfg = all().firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }
                    ?: return "${ProtocolText.FAILED}${ProtocolText.MCP_SERVER} \"$key\" ${ProtocolText.SERVER_NOT_FOUND} (${ProtocolText.USE_OP_LIST_CHECK})"
                McpManager.startServer(cfg)
                var result = "${ProtocolText.TIMEOUT} not ready within 12s; check url / command / network / auth (id=${cfg.id})"
                for (i in 0 until 40) {
                    val c = McpManager.clientList.value.firstOrNull { it.id == cfg.id }
                    when (val s = c?.state?.value) {
                        is McpClient.State.Ready -> {
                            val tools = c.tools.value
                            result = if (tools.isEmpty()) {
                                "${ProtocolText.CONNECTED}, ${ProtocolText.NO_TOOLS_PROVIDED} (id=${cfg.id})"
                            } else {
                                "${ProtocolText.CONNECTED} (${tools.size}${ProtocolText.TOOLS_SUFFIX}: " + tools.joinToString(", ") { it.name }
                            }
                            break
                        }
                        is McpClient.State.Error -> {
                            result = "${ProtocolText.CONNECTION_FAILED}${s.msg}"
                            break
                        }
                        else -> delay(300.milliseconds)
                    }
                }
                result
            }
            "enable", "disable" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "${ProtocolText.FAILED}$op ${ProtocolText.OP_REQUIRES_ID}"
                val cfg = all().firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }
                    ?: return "${ProtocolText.FAILED}${ProtocolText.MCP_SERVER} \"$key\" ${ProtocolText.SERVER_NOT_FOUND}"
                val enabled = op == "enable"
                val updated = cfg.copy(enabled = enabled)
                McpConfigStore.add(updated)
                if (enabled) McpManager.startServer(updated) else McpManager.stopServer(cfg.id)
                "${if (enabled) ProtocolText.ENABLED_MCP_SERVER else ProtocolText.DISABLED_MCP_SERVER} ${cfg.name} (id=${cfg.id})"
            }
            "list_tools" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "${ProtocolText.FAILED}list_tools ${ProtocolText.OP_REQUIRES_ID}"
                val cfg = findCfg(key) ?: return "${ProtocolText.FAILED}${ProtocolText.MCP_SERVER} \"$key\" ${ProtocolText.SERVER_NOT_FOUND} (${ProtocolText.USE_OP_LIST_CHECK})"
                "${ProtocolText.MCP_SERVER} ${cfg.name} (id=${cfg.id}) ${ProtocolText.DISCOVERED_TOOLS} ${discoveredTools(cfg.id)}. ${ProtocolText.IF_NOT_READY} ${ProtocolText.LOAD_MCP_TOOLS}"
            }
            else -> "${ProtocolText.FAILED}${ProtocolText.UNKNOWN_OP} \"$op\", ${ProtocolText.AVAILABLE} ${McpManageContract.OPS_TEXT}"
        }
    }
}
