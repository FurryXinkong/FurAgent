package net.xinkong.furagent.shared.util

/**
 * LLM 文本输出的统一清洗。
 *
 * 模型经常不遵守「只输出 JSON / 只输出正文」：套 markdown 围栏、前面加"好的"，
 * 某处漏改会导致整层解析失效。这里集中处理，差异通过参数注入。
 */
object LlmOutput {

    /** 剥掉 markdown 代码块围栏（```json ... ```）。 */
    fun stripFence(raw: String): String {
        var s = raw.trim()
        if (!s.startsWith("```")) return s
        val firstNl = s.indexOf('\n')
        if (firstNl > 0) s = s.substring(firstNl + 1).trim()
        val end = s.lastIndexOf("```")
        if (end >= 0) s = s.substring(0, end).trim()
        return s
    }

    /**
     * 剥围栏 + 去掉第一行寒暄（"好的"/"Sure"/"Here is" 等）+ 压缩空行。
     *
     * @param chattyPrefixes 寒暄前缀；后缀为 ":" / "：" 的短首行也视为寒暄。
     */
    fun normalize(
        raw: String?,
        maxChars: Int,
        truncationNotice: String,
        chattyPrefixes: List<String> = DEFAULT_CHATTY
    ): String {
        if (raw.isNullOrBlank()) return ""
        var s = stripFence(raw)
        val first = s.lineSequence().firstOrNull()?.trim().orEmpty()
        if (first.length < 24 && (first.endsWith(":") || first.endsWith("：") ||
                chattyPrefixes.any { first.startsWith(it, ignoreCase = true) })
        ) {
            s = s.lineSequence().drop(1).joinToString("\n").trim()
        }
        s = s.replace(Regex("\n{3,}"), "\n\n").trim()
        return if (s.length > maxChars) s.take(maxChars) + truncationNotice else s
    }

    private val DEFAULT_CHATTY = listOf("Sure", "Here is", "Okay", "好的", "以下")
}
