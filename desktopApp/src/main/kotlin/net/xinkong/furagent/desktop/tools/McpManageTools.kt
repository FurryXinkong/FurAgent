package net.xinkong.furagent.desktop.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import net.xinkong.furagent.desktop.core.mcp.McpClient
import net.xinkong.furagent.desktop.core.mcp.McpManager
import net.xinkong.furagent.desktop.data.McpConfigStore
import net.xinkong.furagent.desktop.data.McpServerConfig
import net.xinkong.furagent.desktop.data.desktopSummary
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.JsonFile
import net.xinkong.furagent.shared.util.McpManageContract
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
        args.optString("id", "").trim().ifBlank { args.optString("name", "").trim() }

    private fun stateText(id: String): String {
        val c = McpManager.clientList.value.firstOrNull { it.id == id } ?: return "未连接"
        return when (val s = c.state.value) {
            is McpClient.State.Ready -> "就绪（${c.tools.value.size} 个工具）"
            is McpClient.State.Error -> "错误：${s.msg}"
            is McpClient.State.Connecting -> "连接中"
            else -> "未连接"
        }
    }

    private fun findCfg(key: String): McpServerConfig? =
        McpManageContract.find(McpConfigStore.list(), key)

    private fun discoveredTools(id: String): String {
        val c = McpManager.clientList.value.firstOrNull { it.id == id } ?: return "未连接，先 op=test"
        if (c.state.value !is McpClient.State.Ready) return "未就绪，先 op=test"
        val t = c.tools.value
        return if (t.isEmpty()) "（无）" else t.joinToString(", ") { it.name }
    }

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != "mcp_manage") return null
        return try {
            ToolResult.ok(run(args))
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            ToolResult.fail("MCP 管理失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun run(args: JSONObject): String {
        val op = args.optString("op", "").trim().lowercase()
        val all = { McpConfigStore.list() }
        return when (op) {
            "list" -> {
                val list = all()
                if (list.isEmpty()) return "当前没有接入任何 MCP 服务器。可用 op=add 接入。"
                buildString {
                    appendLine("已接入 ${list.size} 个 MCP 服务器：")
                    list.forEach { cfg ->
                        appendLine("- ${cfg.name} | id=${cfg.id} | ${cfg.transport} | ${cfg.desktopSummary()} | enabled=${cfg.enabled} | 状态=${stateText(cfg.id)}")
                    }
                }.trim()
            }
            "add" -> {
                val cfg = McpServerConfig(
                    id = args.optString("id", "").trim().ifBlank { UUID.randomUUID().toString() },
                    name = args.optString("name", "").trim(),
                    transport = args.optString("transport", "http").trim().lowercase(),
                    command = args.optString("command", "").trim(),
                    args = JsonFile.jsonArrayToStringList(args.optJSONArray("args")),
                    env = JsonFile.jsonObjectToStringMap(args.optJSONObject("env") ?: JSONObject()),
                    url = args.optString("url", "").trim(),
                    headers = JsonFile.jsonObjectToStringMap(args.optJSONObject("headers") ?: JSONObject()),
                    enabled = args.optBoolean("enabled", true)
                )
                McpManageContract.validate(cfg, android = false)?.let { return "失败：$it" }
                McpConfigStore.add(cfg)
                if (cfg.enabled) McpManager.startServer(cfg)
                "已接入 MCP 服务器 ${cfg.name}（id=${cfg.id}，${cfg.transport} ${cfg.desktopSummary()}）。建议先 op=test 验证连接，再用 tool_search / tool_load 加载 mcp__ 前缀工具。"
            }
            "get" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "失败：get 需要 id 或 name"
                val cfg = findCfg(key) ?: return "失败：找不到 MCP 服务器「$key」（先用 op=list 查看）"
                buildString {
                    appendLine(McpManageContract.renderConfig(cfg))
                    appendLine("- 连接状态: ${stateText(cfg.id)}")
                    append("已发现工具: ${discoveredTools(cfg.id)}")
                }
            }
            "update" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "失败：update 需要 id 或 name"
                val old = findCfg(key) ?: return "失败：找不到 MCP 服务器「$key」（先用 op=list 查看）"
                val next = McpManageContract.applyUpdate(old, args)
                McpManageContract.validate(next, android = false)?.let { return "失败：$it" }
                McpConfigStore.update(next)
                val reconnect = McpManageContract.connectionChanged(old, next) || old.enabled != next.enabled
                when {
                    !next.enabled -> McpManager.stopServer(old.id)
                    reconnect -> McpManager.startServer(next)
                }
                "已更新 MCP 服务器 ${next.name}（id=${next.id}）。字段变化已保存；${if (reconnect) "已重连" else "无需重连"}。用 op=list_tools 查看已发现工具。"
            }
            "remove" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "失败：remove 需要 id 或 name"
                val cfg = all().firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }
                    ?: return "失败：找不到 MCP 服务器「$key」（先用 op=list 查看）"
                McpManager.stopServer(cfg.id)
                McpConfigStore.delete(cfg.id)
                "已删除 MCP 服务器 ${cfg.name}（id=${cfg.id}），其工具已下线。"
            }
            "test" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "失败：test 需要 id 或 name"
                val cfg = all().firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }
                    ?: return "失败：找不到 MCP 服务器「$key」（先用 op=list 查看）"
                McpManager.startServer(cfg)
                var result = "超时：12 秒内未就绪，请检查 url/command / 网络 / 鉴权（id=${cfg.id}）"
                for (i in 0 until 40) {
                    val c = McpManager.clientList.value.firstOrNull { it.id == cfg.id }
                    when (val s = c?.state?.value) {
                        is McpClient.State.Ready -> {
                            val tools = c.tools.value
                            result = if (tools.isEmpty()) {
                                "连接成功，但该服务器未提供任何工具（id=${cfg.id}）"
                            } else {
                                "连接成功（${tools.size} 个工具）：" + tools.joinToString(", ") { it.name }
                            }
                            break
                        }
                        is McpClient.State.Error -> {
                            result = "连接失败：${s.msg}"
                            break
                        }
                        else -> delay(300.milliseconds)
                    }
                }
                result
            }
            "enable", "disable" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "失败：$op 需要 id 或 name"
                val cfg = all().firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }
                    ?: return "失败：找不到 MCP 服务器「$key」"
                val enabled = op == "enable"
                val updated = cfg.copy(enabled = enabled)
                McpConfigStore.add(updated)
                if (enabled) McpManager.startServer(updated) else McpManager.stopServer(cfg.id)
                "已${if (enabled) "启用" else "停用"} MCP 服务器 ${cfg.name}（id=${cfg.id}）"
            }
            "list_tools" -> {
                val key = keyOf(args)
                if (key.isBlank()) return "失败：list_tools 需要 id 或 name"
                val cfg = findCfg(key) ?: return "失败：找不到 MCP 服务器「$key」（先用 op=list 查看）"
                "MCP 服务器 ${cfg.name}（id=${cfg.id}）的已发现工具：${discoveredTools(cfg.id)}。若未就绪先 op=test；要调用这些工具，先用 tool_search / tool_load 加载 mcp__ 前缀工具。"
            }
            else -> "失败：未知 op「$op」，可用 ${McpManageContract.OPS_TEXT}"
        }
    }
}
