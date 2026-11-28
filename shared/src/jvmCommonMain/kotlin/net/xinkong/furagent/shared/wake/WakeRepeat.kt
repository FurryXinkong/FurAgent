package net.xinkong.furagent.shared.wake

/**
 * 「别复读」的判定。
 *
 * 为什么需要它在代码里，而不是只写进提示词：
 * 醒来时的场景往往一模一样（同一个前台窗口、同样没人在打字），模型看着同一份环境，
 * 很容易得出同一个结论、写出同一句话。提示词只能"请求"它别说重复的话，
 * 真正的兜底必须是文本比对 —— 否则一个配置项写错（比如把去重窗口设成 0），
 * 它就会一分钟一条、一模一样地刷十几遍。
 *
 * 判定刻意保守，宁可放过也不误杀：
 *  - 归一化后完全相同 → 重复
 *  - 一方完整包含另一方（较短的一侧至少 [MIN_CONTAIN] 个字）→ 重复
 *  - 开头 [MIN_PREFIX] 个字完全相同（两句都够长）→ 重复
 *
 * 归一化会去掉空白、标点、emoji，只保留字母与数字（含中文），
 * 所以"今天的日志还是同一个错 😮‍💨"和"今天的日志还是同一个错"算同一句。
 */
object WakeRepeat {

    /** 一方包含另一方时，较短一侧至少要这么长，避免"好"这种短句误判。 */
    private const val MIN_CONTAIN = 8

    /** 开头完全相同时的最小长度，避免"今天…"这类常见开头误伤。 */
    private const val MIN_PREFIX = 16

    fun normalize(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    /** [candidate] 是否和 [recent] 里任何一条实质重复。 */
    fun isRepeat(candidate: String, recent: List<String>): Boolean {
        val c = normalize(candidate)
        if (c.isEmpty()) return false
        for (raw in recent) {
            val r = normalize(raw)
            if (r.isEmpty()) continue
            if (c == r) return true
            val shorter = minOf(c.length, r.length)
            if (shorter >= MIN_CONTAIN && (c.contains(r) || r.contains(c))) return true
            if (shorter >= MIN_PREFIX && c.take(MIN_PREFIX) == r.take(MIN_PREFIX)) return true
        }
        return false
    }
}
