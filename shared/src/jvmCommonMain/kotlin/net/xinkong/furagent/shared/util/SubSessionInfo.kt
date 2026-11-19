package net.xinkong.furagent.shared.util

/**
 * 子会话结果卡片的解析（双端共用）。
 *
 * 几乎逐字相同的 SUB_SESSION 文本解析逻辑，现统一到这里。
 *
 * 消息格式（tool_result 的 content，给 AI 的协议文本为英文）：
 * ```
 * SUB_SESSION:sub_1234_abcd
 * title: xxx
 * status: running
 * message_count: 1
 * result: pending
 * ```
 * 老日志里的「标题：/消息数：/子会话结果摘要：」同样能解析，保证历史卡片不消失。
 */
data class SubSessionInfo(
    val id: String,
    val title: String,
    val messageCount: String,
    val summary: String,
    /** running / done / failed；旧文本没有该行时按 done 处理。 */
    val status: String = "done"
) {
    companion object {
        const val PREFIX = "SUB_SESSION:"

        /** 判断一条 tool_result 是否是子会话返回。 */
        fun isSubSession(content: String): Boolean = content.startsWith(PREFIX)

        /**
         * 解析子会话返回文本。不是子会话格式（或 id 为空）时返回 null。
         */
        fun parse(content: String): SubSessionInfo? {
            if (!content.startsWith(PREFIX)) return null
            val lines = content.lines()
            val id = lines.getOrNull(0)?.removePrefix(PREFIX)?.trim().orEmpty()
            if (id.isBlank()) return null

            // New protocol is English (the model only reads English). Old logs use
            // Chinese labels; both are accepted so history cards keep working.
            fun valueOf(vararg prefixes: String): String {
                for (line in lines) {
                    for (p in prefixes) {
                        if (line.startsWith(p)) return line.removePrefix(p).trim()
                    }
                }
                return ""
            }
            val title = valueOf("title:", "标题：").ifBlank { "子会话" }
            val msgCount = valueOf("message_count:", "消息数：")
            val status = valueOf("status:", "状态：").ifBlank { "done" }
            val summary = when {
                "result:" in content -> {
                    val raw = content.substringAfter("result:", "").trim()
                    val first = raw.lineSequence().firstOrNull()?.trim().orEmpty()
                    // Dispatch text writes "result: pending" then the human hint below.
                    // Never show the protocol token as if it were a result.
                    if (first == "pending" || first == "running") {
                        val rest = raw.substringAfter('\n', "").trim()
                        if (rest.isBlank()) "" else rest
                    } else raw
                }
                "子会话结果摘要：" in content -> content.substringAfter("子会话结果摘要：", "").trim()
                else -> ""
            }
            return SubSessionInfo(id, title, msgCount, summary, status)
        }

        /**
         * 从一组消息文本里提取所有子会话（按 id 去重，保留最后一条——最新结果）。
         * 供"团队成员"聚合卡片用：当前会话派生过哪些子代理，一眼可见。
         */
        fun collectFromTexts(texts: List<String>): List<SubSessionInfo> {
            val byId = LinkedHashMap<String, SubSessionInfo>()
            texts.forEach { text ->
                parse(text)?.let { byId[it.id] = it }
            }
            return byId.values.toList()
        }
    }
}
