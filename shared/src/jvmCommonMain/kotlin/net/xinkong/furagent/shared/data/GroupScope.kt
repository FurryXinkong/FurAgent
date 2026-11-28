package net.xinkong.furagent.shared.data

/**
 * 分组作用域可见性判定（纯函数，无 I/O）。
 *
 * 规则（用户选定：组私有 + 全局两层）：
 * - groupId 为空的记忆/资料 = 全局，所有分组（含未分组会话）都可见；
 * - groupId 非空的记忆/资料 = 组私有，仅当「当前会话所属组」与之相同时可见；
 * - 未分组会话（currentGroupId 为空）只看得到全局内容，组私有内容一律不可见。
 *
 * 注意这是**正交于** enabled/lifecycle 的独立维度：可见性管「在哪能看见」，
 * 许可/生命周期管「是否可用」。两者都与评分/检索无关，故独立成对象，
 * 避免再往 MemoryGovernance 塞一个不相关的职责。
 */
object GroupScope {
    /** 全局作用域常量。 */
    const val GLOBAL = ""

    /**
     * 一条带 groupId 的内容，对当前组是否可见。
     * @param itemGroupId 内容自身的分组归属（空=全局）
     * @param currentGroupId 当前会话所属分组（空=未分组会话）
     */
    fun isVisible(itemGroupId: String, currentGroupId: String): Boolean {
        val g = itemGroupId.trim()
        val cur = currentGroupId.trim()
        if (cur.isEmpty()) return g.isEmpty()
        return g.isEmpty() || g == cur
    }

    /** 快捷：从字符串的 groupId 判断。 */
    fun visible(itemGroupId: String?, currentGroupId: String?): Boolean =
        isVisible(itemGroupId.orEmpty(), currentGroupId.orEmpty())
}
