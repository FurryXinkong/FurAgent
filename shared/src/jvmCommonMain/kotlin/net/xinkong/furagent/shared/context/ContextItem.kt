package net.xinkong.furagent.shared.context

/**
 * 上下文投影项（工程包 C · C2）。
 *
 * 关键定位：ContextItem 是**上下文投影**，不是新的原始记忆对象。
 * 它只描述「一段内容准备进入 Prompt 时的样子」，绝不反向修改 MemoryRecord / memory.json。
 * 这正是评审红线「不能让 ContextItem 反向修改 MemoryRecord」的落点。
 */
data class ContextItem(
    /** 来源类型：memory / diary / kb / profile / digest / project / playbook。 */
    val sourceType: String,
    /** 原始来源 ID，可追溯到具体记录。 */
    val sourceId: String,
    /** 实际进入上下文的内容。 */
    val content: String,
    /** 注入优先级，P0 最高。见 [Priority]。 */
    val priority: Priority,
    /** 预算占用（token 估算；字符数另见 [charCost]）。 */
    val tokenCost: Int,
    /** 来源追溯说明。 */
    val provenance: String,
    /** 所属上下文分组：偏好 / 用户事实 / 项目 / 日志 / 知识 / 画像 / 路径。 */
    val group: String,
    /** 是否允许进入最终上下文。false 的项保留诊断但不渲染。 */
    val eligibility: Eligibility = Eligibility.ELIGIBLE,
    /** 字符占用——最终渲染沿用字符预算，保持与旧实现行为一致。 */
    val charCost: Int = content.length,
    /** 去重关联：语义相似但保留的内容指向其关联项 id。 */
    val relatedTo: List<String> = emptyList(),
    /** 时间信息，用于识别「同一事实的时间变化」。 */
    val updatedAt: Long = 0L,
) {
    /** 注入优先级。数值越小越优先。 */
    enum class Priority(val rank: Int) {
        /** 系统约束与当前任务必要信息。 */
        P0(0),
        /** 用户明确偏好及当前有效的重要事实。 */
        P1(1),
        /** 当前项目、会话和工作上下文。 */
        P2(2),
        /** 与当前问题高度相关的长期记忆。 */
        P3(3),
        /** 辅助性知识、历史摘要和低优先级内容。 */
        P4(4),
    }

    /** 资格状态：区分「不可用」的原因，用于可解释性。 */
    enum class Eligibility {
        /** 允许进入最终上下文。 */
        ELIGIBLE,
        /** 用户禁用/失效/被替代——禁止注入。 */
        INELIGIBLE,
        /** 仅查询模式——可检索但不注入。 */
        QUERY_ONLY,
        /** 被跨来源去重合并——保留来源关系但不再单独渲染。 */
        DEDUPLICATED,
    }

    val eligible: Boolean get() = eligibility == Eligibility.ELIGIBLE

    companion object {
        const val SOURCE_MEMORY = "memory"
        const val SOURCE_DIARY = "diary"
        const val SOURCE_KB = "kb"
        const val SOURCE_PROFILE = "profile"
        const val SOURCE_DIGEST = "digest"
        const val SOURCE_PROJECT = "project"
        const val SOURCE_PLAYBOOK = "playbook"

        const val GROUP_PREFERENCE = "偏好"
        const val GROUP_USER_FACT = "用户事实"
        const val GROUP_PROJECT = "项目"
        const val GROUP_LOG = "日志"
        const val GROUP_KNOWLEDGE = "知识"
        const val GROUP_PROFILE = "画像"
        const val GROUP_PATH = "路径"
    }
}
