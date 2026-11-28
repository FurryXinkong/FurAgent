package net.xinkong.furagent.shared.util

/**
 * 同签名工具重复调用拦截。
 *
 * 背景：模型把参数写错但工具返回文本里不含失败关键词时，纯「失败计数」拦不住，
 * 会机械重试十几次，每次重发完整上下文、烧 token 和时间。桌面端早有此拦截，
 * 手机端一直缺失；现在两端共用本实现，口径一致。
 *
 * 计数语义：
 *   - 不看成败，同签名连续出现就累加；
 *   - 签名变化时清空其他签名的计数（只关心「连续」）；
 *   - 读-改-写 + 清理在同一把锁内完成：并行工具分支同时进入时，
 *     若用裸 ConcurrentHashMap + retainAll 会抛 ConcurrentModificationException。
 */
object ToolRepeatGuard {
    const val DEFAULT_LIMIT = 3

    class Tracker {
        private val lock = Any()
        private val streaks = LinkedHashMap<String, Int>()
        private var lastSig: String? = null

        /** 记录一次调用，返回该签名的连续次数。 */
        fun record(sig: String, limit: Int = DEFAULT_LIMIT): Int = synchronized(lock) {
            val next = (streaks[sig] ?: 0) + 1
            streaks[sig] = next
            if (lastSig != null && lastSig != sig) {
                streaks.keys.retainAll { it == sig }
            }
            lastSig = sig
            next
        }

        fun reset() = synchronized(lock) {
            streaks.clear()
            lastSig = null
        }
    }

    /** 达到阈值时回灌给 AI 的纠正提示（英文协议，AI 输入协议只用英文）。 */
    fun correctionMessage(toolName: String, streak: Int): String =
        "[BLOCKED] You have called \"$toolName\" $streak times in a row with identical arguments, " +
            "and the result did not change. Another retry will not help.\n\n" +
            "Change your approach:\n" +
            "1. Recheck the argument names and structure against the tool schema.\n" +
            "2. Use a different tool to achieve the same goal.\n" +
            "3. Read the file or search the current state before deciding what to change.\n" +
            "4. If you are truly stuck, tell the user where you are blocked instead of retrying."
}
