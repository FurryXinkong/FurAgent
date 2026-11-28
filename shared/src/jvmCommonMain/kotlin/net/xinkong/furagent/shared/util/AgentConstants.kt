package net.xinkong.furagent.shared.util

/**
 * Agent 级共享常量（双端同口径）。
 *
 * 这些集合一旦漂移（例如新增只读工具只加了一端），会出现
 * "一端写文件后提醒写日记、另一端不提醒"这类难以定位的行为差异。
 */
object AgentConstants {
    /**
     * 不算「干了活」的工具：元工具、只读探测、等待、子会话轮询。
     * 它们不该触发「写工作日记」的兜底提醒，否则查个时间也会被要求写日记。
     */
    val NON_WORK_TOOLS: Set<String> = setOf(
        "tool_search", "tool_load", "time", "calculate", "sleep",
        "sub_session", "run_sub_session", "memory", "diary",
        // 纯只读探测：与 DiaryProtocol「只查了一下信息不必写」对齐。
        // history/kb 含 restore/add 写操作，不列入。
        "read_file", "list_files", "view_image", "screenshot", "kb_search", "handle", "http_request", "web", "search_files",
        "get_location", "check_permission"
    )

    /** 压缩后原样保留的最近完整对话消息条数（用户要求：10 条，不含工具调用）。 */
    const val RECENT_KEEP_MESSAGES = 10
}
