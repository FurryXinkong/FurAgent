package net.xinkong.furagent.shared.util

/**
 * 工具返回给 AI 的英文协议文案表（唯一真相源）。
 *
 * 设计（用户决策）：
 *   - 工具返回给 AI 的文本一律英文，英文训练数据更多、指令更准确；
 *   - 中文用户看到的界面走 i18n，由 [ProtocolDisplay] 把英文协议映射回中文；
 *   - en.json 里的值就是这里的英文文案，zh.json 里是中文展示文案。
 *
 * 因此这里的英文串既是「给 AI 的协议」，也是「展示映射的输入」——
 * 工具实现只用本表的常量拼装返回文本，映射规则从同一张表生成，永不漂移。
 *
 * 分三层：
 *   [EXACT]   整条消息就是一个固定状态词（无动态数据）
 *   [PREFIX]  消息开头的协议前缀，后面跟动态数据（路径、数字、错误详情）
 *   [PHRASES] 出现在消息中间的固定短语，做全文替换（短语足够独特，避免误伤动态数据）
 */
object ProtocolText {

    // ===== EXACT：整条状态词 =====
    const val NOT_CONNECTED = "Not connected"
    const val CONNECTING = "Connecting"
    const val READY = "Ready"
    const val NOT_READY = "Not ready"
    const val NONE = "(none)"
    const val EMPTY = "(empty)"
    const val UNKNOWN = "Unknown"
    const val CANCELLED = "Cancelled"

    // ===== PREFIX：消息前缀（后跟动态数据）=====
    const val FAILED = "Failed: "
    /** 旧式失败前缀（尚未迁移的工具仍在用），与 FAILED 共用同一展示文案。 */
    const val FAILED_TO = "Failed to "
    const val ERROR = "Error: "
    const val CONNECTION_FAILED = "Connection failed: "
    const val TIMEOUT = "Timeout: "
    const val NOT_FOUND = "Not found: "
    const val ILLEGAL_PATH = "Illegal path: "
    const val WRITE_FAILED = "Write failed: "

    // ===== PHRASES：消息中间的固定短语 =====
    const val MCP_SERVER = "MCP server"
    const val MCP_SERVERS_CONNECTED = "MCP server(s) connected:"
    const val NO_MCP_SERVERS = "No MCP servers connected. Use op=add to connect one."
    const val CONNECTED_MCP_SERVER = "Connected MCP server"
    const val UPDATED_MCP_SERVER = "Updated MCP server"
    const val REMOVED_MCP_SERVER = "Removed MCP server"
    const val ENABLED_MCP_SERVER = "Enabled MCP server"
    const val DISABLED_MCP_SERVER = "Disabled MCP server"
    const val STATUS = "Status:"
    const val DISCOVERED_TOOLS = "Discovered tools:"
    const val RUN_OP_TEST_VERIFY = "Run op=test to verify"
    const val USE_OP_LIST_CHECK = "use op=list to check"
    const val CHANGES_SAVED = "Changes saved;"
    const val RECONNECTED = "reconnected"
    const val NO_RECONNECT = "no reconnect needed"
    const val TOOLS_OFFLINE = "its tools are offline."
    const val NO_TOOLS_PROVIDED = "but the server provides no tools"
    const val CONNECTED = "Connected"
    const val TOOLS_SUFFIX = " tools)"
    const val SERVER_NOT_FOUND = "not found"
    const val OP_REQUIRES_ID = "requires id or name"
    const val UNKNOWN_OP = "Unknown op"
    const val AVAILABLE = "available:"
    const val USE_LIST_TOOLS = "Use op=list_tools to see discovered tools."
    const val LOAD_MCP_TOOLS = "load mcp__ tools with tool_search / tool_load before calling."
    const val IF_NOT_READY = "Run op=test first if not ready;"
    const val SECRETS_MASKED = "secrets are masked"
    const val UPDATE_ONLY_CHANGED = "op=update only needs the fields to change."

    // ---- 契约层（validate / renderConfig / 脱敏占位符）----
    const val MASKED_URL_SUFFIX = "?*** (masked)"
    const val MASKED_VALUE = "*** (masked)"
    const val NAME_REQUIRED = "name is required"
    const val TRANSPORT_MUST = "transport must be"
    const val ANDROID_TRANSPORT_MUST = "Android transport must be"
    const val HTTP_SSE_REQUIRES_URL = "http / sse requires url"
    const val STDIO_REQUIRES_COMMAND = "stdio requires command"
    const val NOTE = "Note:"
    const val SET_HIDDEN = "(set·hidden)"
    const val UNSET = "(unset)"

    // ---- 设置工具 ----
    const val EDITABLE_KEYS_PHONE = "Editable setting keys (phone):"
    const val EDITABLE_KEYS_DESKTOP = "Editable setting keys (top-level):"
    const val KEYS_MASKED_HINT = "Use settings(op=get, key=...) to read values; credential fields are masked."
    const val UNKNOWN_KEY_HINT = "(unknown key; use op=list to see valid keys)"
    const val KEY_REQUIRED = "key is required"
    const val VALUE_REQUIRED = "value is required"
    const val UNKNOWN_KEY = "Unknown key"
    const val SEE_VALID_KEYS = "use settings(op=list) to see valid keys"
    /** 设置成功前缀：用带结构的短语，避免与用户正文里的普通 "Set a reminder" 撞车。 */
    const val SET = "Setting updated:"
    const val REOPEN_HINT = "some settings take effect after reopening the page"
    const val FAILED_TO_WRITE = "Failed to write"
    const val OP_MUST_BE = "op must be"
    const val READ_SETTINGS_FAILED = "Failed to read settings.json or file does not exist"

    /** 整条精确匹配：英文文案 → i18n key。按长度降序匹配。 */
    val EXACT: List<Pair<String, String>> = listOf(
        NO_MCP_SERVERS to "proto.no_mcp_servers",
        NOT_CONNECTED to "proto.not_connected",
        CONNECTING to "proto.connecting",
        READY to "proto.ready",
        NOT_READY to "proto.not_ready",
        NONE to "proto.none",
        EMPTY to "proto.empty",
        UNKNOWN to "proto.unknown",
        CANCELLED to "proto.cancelled",
        NAME_REQUIRED to "proto.name_required",
        HTTP_SSE_REQUIRES_URL to "proto.http_sse_requires_url",
        STDIO_REQUIRES_COMMAND to "proto.stdio_requires_command",
        READ_SETTINGS_FAILED to "proto.read_settings_failed",
        KEY_REQUIRED to "proto.key_required",
        VALUE_REQUIRED to "proto.value_required",
        UNKNOWN_KEY_HINT to "proto.unknown_key_hint",
        EDITABLE_KEYS_PHONE to "proto.editable_keys_phone",
        EDITABLE_KEYS_DESKTOP to "proto.editable_keys_desktop",
        KEYS_MASKED_HINT to "proto.keys_masked_hint",
        OP_MUST_BE to "proto.op_must_be",
        SET_HIDDEN to "proto.set_hidden",
        UNSET to "proto.unset",
        MASKED_URL_SUFFIX to "proto.masked_url_suffix",
        MASKED_VALUE to "proto.masked_value",
    ).sortedByDescending { it.first.length }

    /** 前缀匹配：英文前缀 → i18n key。命中后保留动态尾部。按长度降序。 */
    val PREFIX: List<Pair<String, String>> = listOf(
        CONNECTION_FAILED to "proto.connection_failed",
        FAILED_TO to "proto.failed_to",
        FAILED to "proto.failed_to",
        ERROR to "proto.error_prefix",
        TIMEOUT to "proto.timeout",
        NOT_FOUND to "proto.not_found_prefix",
        ILLEGAL_PATH to "proto.illegal_path",
        WRITE_FAILED to "proto.write_failed",
        FAILED_TO_WRITE to "proto.failed_to_write",
        UNKNOWN_KEY to "proto.unknown_key",
        // 成功类消息也以固定短语开头，纳入前缀层，避免落入不安全的全文替换。
        CONNECTED_MCP_SERVER to "proto.connected_mcp_server",
        UPDATED_MCP_SERVER to "proto.updated_mcp_server",
        REMOVED_MCP_SERVER to "proto.removed_mcp_server",
        ENABLED_MCP_SERVER to "proto.enabled_mcp_server",
        DISABLED_MCP_SERVER to "proto.disabled_mcp_server",
        NO_MCP_SERVERS to "proto.no_mcp_servers",
        NOTE to "proto.note",
        SET to "proto.set",
        MCP_SERVERS_CONNECTED to "proto.mcp_servers_connected",
    ).sortedByDescending { it.first.length }

    /** 全文短语替换：英文短语 → i18n key。按长度降序，避免短短语先命中。 */
    val PHRASES: List<Pair<String, String>> = listOf(
        MCP_SERVERS_CONNECTED to "proto.mcp_servers_connected",
        NO_MCP_SERVERS to "proto.no_mcp_servers",
        CONNECTED_MCP_SERVER to "proto.connected_mcp_server",
        UPDATED_MCP_SERVER to "proto.updated_mcp_server",
        REMOVED_MCP_SERVER to "proto.removed_mcp_server",
        ENABLED_MCP_SERVER to "proto.enabled_mcp_server",
        DISABLED_MCP_SERVER to "proto.disabled_mcp_server",
        USE_LIST_TOOLS to "proto.use_list_tools",
        LOAD_MCP_TOOLS to "proto.load_mcp_tools",
        RUN_OP_TEST_VERIFY to "proto.run_op_test_verify",
        USE_OP_LIST_CHECK to "proto.use_op_list_check",
        ANDROID_TRANSPORT_MUST to "proto.android_transport_must",
        TRANSPORT_MUST to "proto.transport_must",
        REOPEN_HINT to "proto.reopen_hint",
        SEE_VALID_KEYS to "proto.see_valid_keys",
        KEYS_MASKED_HINT to "proto.keys_masked_hint",
        NO_RECONNECT to "proto.no_reconnect",
        CHANGES_SAVED to "proto.changes_saved",
        NO_TOOLS_PROVIDED to "proto.no_tools_provided",
        SECRETS_MASKED to "proto.secrets_masked",
        UPDATE_ONLY_CHANGED to "proto.update_only_changed",
        IF_NOT_READY to "proto.if_not_ready",
        MCP_SERVER to "proto.mcp_server",
        DISCOVERED_TOOLS to "proto.discovered_tools",
        STATUS to "proto.status",
        RECONNECTED to "proto.reconnected",
        TOOLS_OFFLINE to "proto.tools_offline",
        OP_REQUIRES_ID to "proto.op_requires_id",
        UNKNOWN_OP to "proto.unknown_op",
        AVAILABLE to "proto.available",
        NOTE to "proto.note",
        CONNECTED to "proto.connected",
        SERVER_NOT_FOUND to "proto.server_not_found",
        TOOLS_SUFFIX to "proto.tools_suffix",
        SET to "proto.set",
    ).sortedByDescending { it.first.length }

    /** 供测试校验：所有规则引用的 i18n key 集合。 */
    val ALL_KEYS: Set<String> =
        (EXACT.map { it.second } + PREFIX.map { it.second } + PHRASES.map { it.second }).toSet()
}
