package net.xinkong.furagent.shared.wake

/**
 * 主动唤醒的「话题级」去重。
 *
 * [WakeRepeat] 比的是整句话是否换皮重复；但模型会把同一个话题反复换个说法说出来
 * （例如三次绕回同一处代码封装），字面完全不同，整句比对抓不到。
 * 这里把文本拆成轻量话题词：ASCII 词（in、xiaoi、api.run_action）+ 中文二元组（封装、一层），
 * 再按「共享至少两个话题词，且其中一个是 ASCII 词」判定同一话题已聊过。
 * 判定刻意保守：只给冷却提示，不做语义理解；宁可漏掉一次复读，也不误杀正常聊天。
 */
object WakeTopic {
    private val ASCII_WORD = Regex("[a-z][a-z0-9_.\\-/]{1,}")
    private val CJK_RUN = Regex("[\\u4e00-\\u9fff]{2,12}")
    private val DATE_TIME = Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")

    /** 只滤掉纯功能字，保留「一层 / 封装」这类能指认话题的片段。 */
    private const val STOP_CHARS = "我你他她它的了在是有和就都也把被给对从到吧呢吗啊唔恩还又这那不没很太只要会能说看想做时候着过里上来去年月日点多自己上下"
    private val STOP_WORDS = setOf("the", "and", "for", "you", "are", "with", "that", "this", "http", "https", "www")

    /** 工作语境词：单个 ASCII 词命中时，用它确认两边聊的是同一件事而不是日常闲聊。 */
    private val WORK_MARKERS = listOf("封装", "调用", "包一层", "键", "xiaoi", "api", "run_action", "库文件", "代码", "函数", "接口")

    /** 给提示词用的简短话题标签：显式交代哪些方向已经聊过，便于换一个新话题。 */
    fun labels(text: String, limit: Int = 3): List<String> {
        val lower = text.lowercase()
        val ascii = LinkedHashSet<String>()
        ASCII_WORD.findAll(lower).forEach {
            val w = it.value.trim('.', '/', '-', '_')
            if (w.length >= 2 && w !in STOP_WORDS) ascii += w
        }
        val cjk = LinkedHashSet<String>()
        CJK_RUN.findAll(text).forEach { match ->
            val run = match
            val s = run.value
            for (i in 0..(s.length - 2)) {
                val g = s.substring(i, i + 2)
                if (g.none { ch -> ch in STOP_CHARS }) cjk += g
            }
        }
        val out = LinkedHashSet<String>()
        for (i in 0 until maxOf(ascii.size, cjk.size)) {
            if (i < ascii.size) out += ascii.elementAt(i)
            if (i < cjk.size && out.size < limit) out += cjk.elementAt(i)
            if (out.size >= limit) break
        }
        return out.take(limit)
    }

    /** 完整话题词集合；上限只影响比较用的细节量，不影响话题判定。 */
    fun tokens(text: String): Set<String> = labels(text, 64).toSet()

    /** 候选话是否与 [recent] 中任一条属于同一话题。 */
    fun isTopicRepeat(candidate: String, recent: List<String>): Boolean {
        val c = tokens(candidate)
        if (c.isEmpty()) return false
        for (raw in recent) {
            val r = tokens(raw)
            val shared = c intersect r
            if (shared.isEmpty()) continue
            val hasAscii = shared.any { it.any { ch -> ch in 'a'..'z' } }
            if (shared.size >= 2 && (hasAscii || shared.size >= 3)) return true
            // 只剩一个 in 这类短词时，要求两边都带工作语境词才判定同一话题。
            if (shared.size == 1 && hasAscii && WORK_MARKERS.any { it in candidate && it in raw }) return true
        }
        return false
    }

    /** 从 header 的时间片段里取毫秒；旧格式没有时间时返回 null。 */
    fun timeOf(part: String): Long? =
        DATE_TIME.find(part)?.value?.let { net.xinkong.furagent.shared.util.DateFormats.parseDateTime(it) }
            ?.takeIf { it > 0 }
}
