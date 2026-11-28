package net.xinkong.furagent.shared.util

/**
 * 会话内聊天记录检索的纯算法（双端唯一真相源）。
 *
 * 背景：AI 的上下文会被压缩，早期自己说过的话/做过的决定查不回来。
 * 本工具让 AI 按需检索当前会话的历史消息，返回「片段 + 序号索引」，
 * 而不是把整段历史重新注入上下文（那会导致上下文爆炸）。
 */
object ChatHistorySearch {
    const val TOOL_NAME = "chat_history_search"
    const val DEFAULT_LIMIT = 8
    const val MAX_LIMIT = 30
    private const val SNIPPET_CHARS = 400

    val DESCRIPTION: String =
        "检索当前会话的历史消息，找回你早期说过的话、做过的决定或踩过的坑。" +
        "当你发现上下文被压缩、记不清自己之前做了什么时用本工具。" +
        "参数 query（关键词，多个词用空格分隔，任一命中即可）、可选 limit（返回条数，默认 8，最多 30）、可选 role（user/assistant/tool 过滤）。" +
        "返回的是命中消息的片段和它的序号，不是全文——需要看完整内容时用 index 指定再取。仅限当前会话，不会翻其他会话。"

    fun parametersSchema(): String =
        """{"type":"object","properties":{"query":{"type":"string","description":"Keywords, space-separated; any match counts"},"limit":{"type":"integer","description":"Number of results, default 8, max 30"},"role":{"type":"string","description":"Optional: only query one role, user/assistant/tool"}}}"""

    /** 一条命中结果。index 是消息在会话里的序号（0 基），供按需取全文。 */
    data class Hit(val index: Int, val role: String, val type: String, val snippet: String, val matched: Boolean)

    /**
     * 检索。messages 传本会话的全部消息（已按时间正序）。
     * 关键词大小写不敏感；空 query 返回空（不把整段历史倒给 AI）。
     */
    fun search(
        messages: List<Msg>,
        query: String,
        limit: Int = DEFAULT_LIMIT,
        role: String = ""
    ): List<Hit> {
        val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (terms.isEmpty()) return emptyList()
        val cap = limit.coerceIn(1, MAX_LIMIT)
        val roleFilter = role.trim().lowercase()
        val out = mutableListOf<Hit>()
        for ((idx, m) in messages.withIndex()) {
            if (roleFilter.isNotBlank() && m.role.lowercase() != roleFilter) continue
            val hit = terms.any { t -> t.lowercase() in m.content.lowercase() }
            if (!hit) continue
            val snippet = if (m.content.length <= SNIPPET_CHARS) m.content
            else m.content.take(SNIPPET_CHARS) + "…（共 ${m.content.length} 字，按需取全文）"
            out.add(Hit(idx, m.role, m.type, snippet, matched = true))
            if (out.size >= cap) break
        }
        return out
    }

    /** 平台传入的消息最小视图（避免算法层依赖具体 ChatMessage 类型）。 */
    data class Msg(val role: String, val type: String, val content: String)

    /** 生成给 AI 的返回文本。index 用「第 N 条」表述，方便它再按序号取全文。 */
    fun render(hits: List<Hit>): String = if (hits.isEmpty()) {
        "当前会话没有找到匹配的历史消息（注意：只检索当前会话）。"
    } else {
        buildString {
            appendLine("当前会话命中 ${hits.size} 条历史消息（只显示片段）：")
            hits.forEach { h ->
                appendLine("【第 ${h.index} 条 · ${h.role}${if (h.type != "text") "/${h.type}" else ""}】")
                appendLine(h.snippet)
                appendLine()
            }
            append("只检索当前会话。如需某条完整内容，可让我按「第 N 条」取全文。")
        }
    }
}
