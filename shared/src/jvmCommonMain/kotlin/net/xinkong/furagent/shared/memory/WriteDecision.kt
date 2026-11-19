package net.xinkong.furagent.shared.memory

/**
 * 写入决策诊断（R6）。
 *
 * 问题背景：评审指出「数据契约正确，不代表数据进入系统时的分类决策正确」。
 * 例如"小米 15 root 三件套"被归入画像的"其他"主题——这是决策层问题，不是存储层问题。
 *
 * 本对象把 MemoryPolicy.autoMode 的分类变成**可解释的决策记录**：
 * 每条新记忆保存时可得到「分到 always/query 的原因」，供管理页展示与自动化测试验证。
 * 不修改 autoMode 的判定规则（那会改变已通过的行为），只让它可观测。
 */
object WriteDecision {

    data class Decision(
        val mode: String,
        val reason: String,
        val signals: List<String>,
    )

    fun explain(content: String, sessionId: String = ""): Decision {
        val signals = mutableListOf<String>()
        val mode = MemoryPolicy.autoMode(content, sessionId)
        val reason = when {
            sessionId.isNotBlank() -> {
                signals += "sessionId=$sessionId"
                "来自会话摘要：过程性信息，只进检索索引"
            }
            content.startsWith("[项目]") -> {
                signals += "前缀[项目]"
                "项目笔记：工作上下文，按需检索"
            }
            content.startsWith("[日志]") -> {
                signals += "前缀[日志]"
                "工作日志：过程记录，按需检索"
            }
            content.startsWith("[偏好]") -> {
                signals += "前缀[偏好]"
                "用户显式偏好：跨场景恒定的个性化骨架，常驻注入"
            }
            else -> {
                signals += "普通用户事实"
                "未标注前缀的事实（姓名/职业/习惯等），常驻注入"
            }
        }
        return Decision(mode, reason, signals)
    }
}
