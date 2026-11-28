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

    /**
     * 展示用 URL 遮盖：保留 scheme/host/port，丢掉 query 与 fragment。
     * MCP 服务器常用 `?token=` 鉴权（FurAgent 自己也是），list/add 回显原文等于泄漏凭据。
     */
    fun maskUrl(url: String): String {
        if (url.isBlank()) return ProtocolText.EMPTY
        val cut = url.indexOfAny(charArrayOf('?', '#'))
        return if (cut >= 0) url.substring(0, cut) + ProtocolText.MASKED_URL_SUFFIX else url
    }

    fun description(android: Boolean): String = buildString {
        append("MCP server management: connect, inspect, update, remove, test and toggle servers yourself.")
        append("op=list lists configured servers with connection status and tool counts; ")
        append("op=get reads full config by id or name (secrets are masked; the connection is untouched); ")
        append("op=add connects a new server (name required, transport=${transports(android).joinToString("/")}; http/sse needs url, stdio needs command; optional args array, env / headers objects, enabled); ")
        append("op=update partially updates by id or name - only pass fields to change, omitted fields stay as-is; ")
        append("op=remove deletes by id or name; ")
        append("op=test reconnects by id or name, waits for readiness and returns status plus tool list; ")
        append("op=list_tools reads discovered tools without reconnecting (run test first if not ready); ")
        append("op=enable / op=disable toggles a server. ")
        append("Use this tool for all MCP config changes; leave mcp.json untouched. ")
        append("After new tools appear, load the mcp__ prefixed ones with tool_search / tool_load before calling them.")
        if (android) append(" On Android only http / sse remote servers are supported (no stdio).")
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
        cfg.name.isBlank() -> ProtocolText.NAME_REQUIRED
        cfg.transport !in transports(android) ->
            if (android) "${ProtocolText.ANDROID_TRANSPORT_MUST} http / sse" else "${ProtocolText.TRANSPORT_MUST} http / sse / stdio"
        cfg.transport != "stdio" && cfg.url.isBlank() -> ProtocolText.HTTP_SSE_REQUIRES_URL
        cfg.transport == "stdio" && cfg.command.isBlank() -> ProtocolText.STDIO_REQUIRES_COMMAND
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
        appendLine("${ProtocolText.MCP_SERVER} \"${cfg.name}\" id=${cfg.id}")
        appendLine("- transport: ${cfg.transport}")
        appendLine("- url: ${maskUrl(cfg.url)}")
        appendLine("- command: ${cfg.command.ifBlank { ProtocolText.EMPTY }}")
        appendLine("- args: ${if (cfg.args.isEmpty()) ProtocolText.EMPTY else cfg.args.joinToString(" ")}")
        appendLine("- env: ${renderMap(cfg.env)}")
        appendLine("- headers: ${renderMap(cfg.headers)}")
        appendLine("- enabled: ${cfg.enabled}")
        appendLine("${ProtocolText.NOTE} ${ProtocolText.SECRETS_MASKED}; ${ProtocolText.UPDATE_ONLY_CHANGED}")
    }.trim()

    private fun renderMap(map: Map<String, String>): String =
        if (map.isEmpty()) ProtocolText.EMPTY
        else map.entries.joinToString(", ") { "${it.key}=${mask(it.key, it.value)}" }

    private fun mask(key: String, value: String): String = when {
        value.isBlank() -> ProtocolText.EMPTY
        SECRET_KEY.containsMatchIn(key) -> ProtocolText.MASKED_VALUE
        else -> value
    }
}
