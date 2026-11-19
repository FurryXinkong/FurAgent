package net.xinkong.furagent.shared.util

/**
 * 流式 Markdown 的按行增量状态。
 *
 * 为什么不直接对整段文本做 parseBlocks(text)：
 *  - 流式每 32ms 一个 token，整段重解析是 O(n) × 高频，长回复明显卡顿；
 *  - 流式期间又不能只做纯文本，否则用户要等气泡结束才看到 Markdown 排版。
 *
 * 这里把文本切成两段：
 *  - **稳定前缀**：到最后一个换行为止（含换行）。只有新行完成时才变化，
 *    变化时才重新 parseBlocks，且结果按前缀缓存；
 *  - **活跃尾部**：最后一行（还没换行）。每字符都在变，只做行内解析，
 *    绝不碰块级结构，所以成本恒定。
 *
 * 跨行块（代码块 / 表格 / 多行列表）不会被按行切断破坏：它们始终留在
 * 稳定前缀里由原解析器按完整多行语义处理；只有尚未换行的那一行才走轻量路径。
 */
class IncrementalMarkdown {

    data class Split(val stable: String, val tail: String)

    /** 按最后一个换行符切分。没有换行时全部算尾部。 */
    fun split(text: String): Split {
        val lastNl = text.lastIndexOf('\n')
        return if (lastNl < 0) Split("", text)
        else Split(text.substring(0, lastNl + 1), text.substring(lastNl + 1))
    }

    private var cachedPrefix = ""
    private var cachedBlocks: List<MdBlock> = emptyList()

    /**
     * 取稳定前缀的块。前缀没变直接返回缓存（绝大多数 token 更新都命中这里）。
     * 前缀变了才解析，且只在实际内容增长时接受新结果。
     */
    fun blocksFor(stable: String): List<MdBlock> {
        if (stable == cachedPrefix) return cachedBlocks
        cachedBlocks = MarkdownParser.parseBlocks(stable)
        cachedPrefix = stable
        return cachedBlocks
    }

    /** 尾部行的行内 span，未闭合标记会自然退化为普通文本。 */
    fun tailSpans(tail: String): List<MdSpan> = MarkdownParser.parseInline(tail)

    fun reset() {
        cachedPrefix = ""
        cachedBlocks = emptyList()
    }

    companion object {
        /**
         * 把尾部活跃行渲染成 AnnotatedString 时可复用的行内 span 序列。
         * 这里只暴露 spans，具体样式由渲染层决定，避免共享层依赖具体主题色。
         */
        fun summarize(spans: List<MdSpan>): String = buildString {
            spans.forEach { span ->
                append(
                    when (span) {
                        is MdSpan.Text -> span.text
                        is MdSpan.Bold -> span.text
                        is MdSpan.Italic -> span.text
                        is MdSpan.BoldItalic -> span.text
                        is MdSpan.InlineCode -> span.text
                        is MdSpan.Strikethrough -> span.text
                        is MdSpan.Link -> span.text
                    }
                )
            }
        }
    }
}
