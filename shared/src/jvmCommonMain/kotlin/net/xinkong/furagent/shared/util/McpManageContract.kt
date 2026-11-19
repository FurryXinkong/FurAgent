package net.xinkong.furagent.shared.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * mcp_manage 工具的唯一契约：op 集、schema、提示词描述、局部更新与配置渲染。
 *
 * 为什么需要它：
 *   两端曾各自手抄 schema 与提示词里的 op 列表，改了一处忘了另一处；
 *   更关键的是原来只有 list/add/remove/test，AI 拿不到完整配置，改配置只能
 *   全量覆盖 add，于是退化成自己去读 mcp.json——这正是用户抱怨的根因。
 *   现在所有对外描述都由本对象生成，实现端只需覆盖 OPS 里的每个 op。
 *
 * 本对象只做纯函数，不碰配置存储、不碰连接。
 */
object McpManageContract {
    const val TOOL_NAME = "mcp_manage"

    /** 顺序即提示词展示顺序。新增 op 必须同步两端 execute 分支与守卫测试。 */
    val OPS: List<String> = listOf(
        "list", "add", "get", "update", "remove", "test", "enable", "disable", "list_tools"
    )
    val OPS_TEXT: String = OPS.joinToString(" / ")

    private val SECRET_KEY = Regex("(?i)token|key|secret|auth|password|credential|cookie|signature")

    fun transports(android: Boolean): List<String> =
        if (android) listOf("http", "sse") else listOf("http", "sse", "stdio")

    fun description(android: Boolean): String = buildString {
        append("MCP 服务器管理（AI 自行接入 / 查看 / 更新 / 删除 / 测试 / 启停）。")
        append("op=list 列出已接入服务器、连接状态与工具数；")
        append("op=get 按 id 或 name 读取完整配置（敏感值自动遮盖，不改动连接）；")
        append("op=add 接入新服务器（需要 name，transport=${transports(android).joinToString("/")}；http/sse 需要 url，stdio 需要 command；可选 args 数组、env / headers 对象、enabled）；")
        append("op=update 按 id 或 name 局部更新，只传要改的字段，未传字段保持不变；")
        append("op=remove 按 id 或 name 删除；")
        append("op=test 按 id 或 name 重连并等待就绪，返回状态与工具列表；")
        append("op=list_tools 按 id 或 name 读取已发现工具（不重连；未就绪时先 test）；")
        append("op=enable / op=disable 启停服务器。")
        append("不要自己读取或编辑 mcp.json，一律用本工具；")
        append("新工具出现后先用 tool_search / tool_load 加载 mcp__ 前缀工具才能调用。")
        if (android) append("Android 端不支持 stdio，只能接入 http / sse 远程服务器。")
    }

    fun paramsSchema(android: Boolean): String = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply {
            put("op", JSONObject().apply {
                put("type", "string")
                put("enum", JSONArray().apply { OPS.forEach { put(it) } })
            })
            put("id", JSONObject().put("type", "string"))
            put("name", JSONObject().put("type", "string"))
            put("transport", JSONObject().apply {
                put("type", "string")
                put("enum", JSONArray().apply { transports(android).forEach { put(it) } })
            })
            put("url", JSONObject().put("type", "string"))
            put("command", JSONObject().put("type", "string"))
            put("args", JSONObject().apply {
                put("type", "array")
                put("items", JSONObject().put("type", "string"))
            })
            put("env", JSONObject().put("type", "object"))
            put("headers", JSONObject().put("type", "object"))
            put("enabled", JSONObject().put("type", "boolean"))
        })
        put("required", JSONArray().put("op"))
    }.toString()

    fun functionSchema(android: Boolean): String = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", TOOL_NAME)
            put("description", description(android))
            put("parameters", JSONObject(paramsSchema(android)))
        })
    }.toString()

    fun find(items: List<McpServerConfig>, key: String): McpServerConfig? =
        items.firstOrNull { it.id == key || it.name.equals(key, ignoreCase = true) }

    fun validate(cfg: McpServerConfig, android: Boolean): String? = when {
        cfg.name.isBlank() -> "name 不能为空"
        cfg.transport !in transports(android) ->
            if (android) "Android 端 transport 只能是 http / sse" else "transport 只能是 http / sse / stdio"
        cfg.transport != "stdio" && cfg.url.isBlank() -> "http / sse 需要 url"
        cfg.transport == "stdio" && cfg.command.isBlank() -> "stdio 需要 command"
        else -> null
    }

    /** 只覆盖 args 里显式出现的字段；空数组 / 空对象表示清空。 */
    fun applyUpdate(cfg: McpServerConfig, args: JSONObject): McpServerConfig {
        var out = cfg
        if (args.has("name")) out = out.copy(name = args.optString("name", out.name).trim().ifBlank { out.name })
        if (args.has("transport")) out = out.copy(transport = args.optString("transport", out.transport).trim().lowercase().ifBlank { out.transport })
        if (args.has("url")) out = out.copy(url = args.optString("url", out.url).trim())
        if (args.has("command")) out = out.copy(command = args.optString("command", out.command).trim())
        if (args.has("args")) out = out.copy(args = JsonFile.jsonArrayToStringList(args.optJSONArray("args")))
        if (args.has("env")) out = out.copy(env = JsonFile.jsonObjectToStringMap(args.optJSONObject("env")))
        if (args.has("headers")) out = out.copy(headers = JsonFile.jsonObjectToStringMap(args.optJSONObject("headers")))
        if (args.has("enabled")) out = out.copy(enabled = args.optBoolean("enabled", out.enabled))
        return out
    }

    /** 连接参数是否变化；只有变化时才需要重启 client。 */
    fun connectionChanged(old: McpServerConfig, new: McpServerConfig): Boolean =
        old.transport != new.transport || old.url != new.url || old.command != new.command ||
            old.args != new.args || old.env != new.env || old.headers != new.headers

    fun renderConfig(cfg: McpServerConfig): String = buildString {
        appendLine("MCP 服务器「${cfg.name}」 id=${cfg.id}")
        appendLine("- transport: ${cfg.transport}")
        appendLine("- url: ${cfg.url.ifBlank { "(空)" }}")
        appendLine("- command: ${cfg.command.ifBlank { "(空)" }}")
        appendLine("- args: ${if (cfg.args.isEmpty()) "(空)" else cfg.args.joinToString(" ")}")
        appendLine("- env: ${renderMap(cfg.env)}")
        appendLine("- headers: ${renderMap(cfg.headers)}")
        appendLine("- enabled: ${cfg.enabled}")
        appendLine("提示：敏感值已遮盖；op=update 只需传要改的字段。")
    }.trim()

    private fun renderMap(map: Map<String, String>): String =
        if (map.isEmpty()) "(空)"
        else map.entries.joinToString(", ") { "${it.key}=${mask(it.key, it.value)}" }

    private fun mask(key: String, value: String): String = when {
        value.isBlank() -> "(空)"
        SECRET_KEY.containsMatchIn(key) -> "***（已遮盖）"
        else -> value
    }
}
