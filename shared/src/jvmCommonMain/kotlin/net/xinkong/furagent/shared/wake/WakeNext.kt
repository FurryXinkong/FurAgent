package net.xinkong.furagent.shared.wake

/**
 * 从醒来那轮的回复里拆出"下次什么时候回来"的调度指令。
 *
 * 人不会按随机数决定"我过一会儿再找你"，所以默认由它自己定：
 * 回复最后另起一行写 `NEXT_WAKE: 600`，或 `NEXT_WAKE: never`。
 * 这一行只用于调度，不会发给对方；没写、写错时退回配置里的随机区间。
 */
object WakeNext {

    data class Parsed(
        /** 去掉调度行之后、真正要发给对方的话。 */
        val text: String,
        /** 它自己选的秒数（已夹到安全区间）；没写就是 null。 */
        val seconds: Int? = null,
        /** 它明确说了不想再主动回来。 */
        val never: Boolean = false,
        /** 本轮不打扰：正文写了独立的 SKIP 行。 */
        val skip: Boolean = false
    ) {
        val hasDirective: Boolean get() = seconds != null || never
    }

    private val LINE = Regex(
        """^\s*(?:NEXT_WAKE|NEXT|下次醒来)\s*[:：]\s*(.+?)\s*$""",
        RegexOption.IGNORE_CASE
    )

    /** 独立成行的 SKIP 是控制指令，必须剥离，不能当成一条消息发给对方。 */
    private val SKIP_LINE = Regex("""^\s*SKIP\s*$""", RegexOption.IGNORE_CASE)

    /** 最长一周：再久就等于"不回来了"，让它显式写 never。 */
    const val MAX_SECONDS = 7 * 24 * 3600

    fun parse(raw: String): Parsed {
        val kept = mutableListOf<String>()
        var seconds: Int? = null
        var never = false
        var skip = false
        raw.lines().forEach { line ->
            if (SKIP_LINE.matches(line)) { skip = true; return@forEach }
            val m = LINE.find(line)
            if (m == null) {
                kept += line
                return@forEach
            }
            val v = m.groupValues[1].trim()
            if (v.equals("never", true) || v.equals("none", true) ||
                v.contains("不回来") || v.contains("不想回来")
            ) {
                never = true
            } else {
                v.toIntOrNull()?.let {
                    // 负数/0 视为无效指令，退回配置兜底区间，而不是夹成 5 秒高频打扰。
                    if (it >= WakeSchedule.MIN_DURATION) seconds = it.coerceAtMost(MAX_SECONDS)
                }
            }
        }
        return Parsed(kept.joinToString("\n").trim(), seconds, never, skip)
    }
}
