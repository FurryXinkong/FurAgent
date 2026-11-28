package net.xinkong.furagent.shared

/**
 * 上下文压缩的触发阈值。
 *
 * 压缩 = 旧消息总结成 1 条摘要 + 最近 10 条原消息，请求视图变短（UI 聊天记录不动）。
 * 这个对象只负责：用量占比到用户设定的阈值时给出一句日志说明和触发来源。
 *
 * 设计约束：
 *  - 触发比例由用户在界面设定（0.50~0.95），默认 [DEFAULT_RATIO]。
 *    之前硬编码 0.60 且 decide() 的 budget 参数是死参数，导致用户调预算只改分母、
 *    永远在 60% 触发，UI 却标 85%「即将压缩」——设定形同虚设。
 *  - 判断与展示共用同一份比例：shouldCompact 用 [shouldCompact]，档位用 [level]。
 *
 * 纯函数，commonMain 可用，双端共用同一套规则。
 */
object CompactionPolicy {

    /** 默认触发比例，与 ContextUsage「即将压缩」档位一致。 */
    const val DEFAULT_RATIO = 0.85f
    const val MIN_RATIO = 0.50f
    const val MAX_RATIO = 0.95f

    /** 把用户设定（百分比整数 50~95）归一化为 0..1 比例。 */
    fun normalize(percent: Int): Float =
        (percent / 100f).coerceIn(MIN_RATIO, MAX_RATIO)

    /** 默认百分比，供设置项默认值使用。 */
    const val DEFAULT_RATIO_PERCENT = 85

    data class Decision(
        val reason: String,
        /** "manual" / "budget"，写进 ContextTrace 的触发来源。 */
        val trigger: String
    )

    fun decide(compactRatio: Float, lastRatio: Float, force: Boolean): Decision = Decision(
        reason = if (force) "用户请求立即压缩"
                else if (shouldCompact(compactRatio, lastRatio))
                    "上下文用量 ${(lastRatio * 100).toInt()}%，达到设定阈值 ${(compactRatio * 100).toInt()}%，触发压缩"
                else "",
        trigger = if (force) "manual" else "budget"
    )

    /** 用量是否达到用户设定的压缩阈值。双端 Agent 与 decide() 共用。 */
    fun shouldCompact(compactRatio: Float, lastRatio: Float): Boolean =
        lastRatio >= compactRatio.coerceIn(MIN_RATIO, MAX_RATIO)
}
