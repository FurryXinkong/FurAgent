package net.xinkong.furagent.shared.util

/**
 * 工具执行中的实时状态，经 thinking 文本通道传递。
 *
 * thinking 只有一个 String 管道（DesktopAgent.onThinking → Main.sessionThinking → UI），
 * 无法另开结构。用一个不可见 marker 把「正在执行哪个工具 + 参数摘要」编进这个字符串：
 * UI 的气泡识别 marker 后渲染成执行中卡片，悬浮窗/日志用 [display] 还原成普通文案。
 *
 * 协议约定：marker 用 ASCII 控制字符，AI 永远看不到（不进 messages / system prompt），
 * 只在本机 UI 状态里流转。
 */
object ToolRunStatus {
    private const val MARK = "\u0001TASKRUN\u0001"
    private const val SEP = "\u0002"

    /**
     * @param startedAtMs 工具开始的真实时钟（System.currentTimeMillis），0 表示未知。
     *   消息流执行卡片据此算「已运行」，避免用「Composable 挂载后自己数秒」——
     *   那种做法每次重组/切会话都归零重数，数值和任务浮条、工具结果互相矛盾。
     */
    data class Run(val tool: String, val args: String, val startedAtMs: Long = 0L)

    /** 把工具名、开始时间与参数摘要编码成 thinking 文本。参数压成单行并限长，避免刷屏。 */
    fun encode(tool: String, argsJson: String, startedAtMs: Long = 0L): String {
        val clean = argsJson.replace(Regex("\\s+"), " ").trim().take(MAX_ARGS)
        return MARK + startedAtMs + SEP + tool.replace(SEP, " ") + SEP + clean
    }

    fun parse(text: String): Run? {
        if (!text.startsWith(MARK)) return null
        val body = text.removePrefix(MARK)
        val parts = body.split(SEP, limit = 3)
        if (parts.isEmpty()) return null
        val startedAtMs = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val tool = parts.getOrNull(1) ?: return null
        val args = parts.getOrNull(2) ?: ""
        return Run(tool, args, startedAtMs)
    }

    /** 给悬浮窗、日志等纯文本消费者看的友好文案：只显示主参数摘要，不暴露裸 JSON。 */
    fun display(text: String): String {
        val r = parse(text) ?: return text
        val summary = toolArgsSummary(r.args)
        return "正在执行工具：" + r.tool + if (summary.isNotBlank()) " $summary" else ""
    }

    private const val MAX_ARGS = 120
}
