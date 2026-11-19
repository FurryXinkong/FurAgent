package net.xinkong.furagent.shared.memory

/**
 * 记忆状态治理判定（工程包 A · 状态规则收敛）。
 *
 * 职责严格限定为**状态判定**，纯函数、无 I/O、无副作用：
 * - 统一散落在 8+ 处的 `enabled` / `lifecycle` / `supersededBy` 判断；
 * - 明确三者语义，杜绝「一个字段推导另一个字段」。
 *
 * 与相邻模块的边界（评审红线）：
 * - [MemoryRepository] 管数据读写，不管规则；
 * - [MemoryPolicy] 管「是否允许参与某操作」（injectMode 常驻 / 仅查询）；
 * - 本对象管「这条记忆当前处于什么状态」（许可 / 生命周期 / 替代关系）；
 * - 治理操作（合并 / 撤销）的实现仍在 MemoryHub，本对象只提供判定依据。
 */
object MemoryGovernance {

    /** 用户是否允许这条记忆参与使用。只看 enabled。 */
    fun isAllowed(r: MemoryRecord): Boolean = r.enabled

    /** 事实是否处于当前有效生命周期。只看 lifecycle。 */
    fun isCurrent(r: MemoryRecord): Boolean = r.lifecycle == MemoryRecord.LIFECYCLE_ACTIVE

    /** 是否被替代：supersededBy 非空 或 lifecycle=superseded。两者不互相推导，这里只做「或」判定。 */
    fun isSuperseded(r: MemoryRecord): Boolean =
        r.supersededBy.isNotBlank() || r.lifecycle == MemoryRecord.LIFECYCLE_SUPERSEDED

    /** 是否存在未裁决冲突。 */
    fun isDisputed(r: MemoryRecord): Boolean = r.lifecycle == MemoryRecord.LIFECYCLE_DISPUTED

    /** 是否已归档。 */
    fun isArchived(r: MemoryRecord): Boolean = r.lifecycle == MemoryRecord.LIFECYCLE_ARCHIVED

    /**
     * 是否可作为默认检索候选。
     * = 用户允许 && 生命周期当前 && 未被替代。
     *
     * 这是「默认注入/默认召回」的统一口径，替代各处手写的
     * `enabled && supersededBy.isBlank()` 之类判断。
     */
    fun isDefaultCandidate(r: MemoryRecord): Boolean =
        isAllowed(r) && isCurrent(r) && r.supersededBy.isBlank()

    /**
     * 是否可被显式查询（kb_search）召回。
     * 只要用户允许即可——superseded / disputed / archived 仍可按用户要求查出并附状态标注。
     * 这与「默认注入」刻意分开：能查到 ≠ 该常驻。
     */
    fun isQueryable(r: MemoryRecord): Boolean = isAllowed(r)

    /**
     * 是否常驻注入 system prompt。
     * = 默认候选 && injectMode=always。
     * injectMode 规则来自 MemoryPolicy，这里只做状态与策略的组合判定。
     */
    fun isAlwaysInjected(r: MemoryRecord): Boolean =
        isDefaultCandidate(r) && MemoryPolicy.shouldInject(r.injectMode)

    /**
     * 过程性记忆（会话摘要 / 工作日志）判定。
     * MemoryHub 的冷热分级只作用于这类记忆：用户明确要求的事实永不冷却。
     */
    fun isProcedural(r: MemoryRecord): Boolean =
        r.sessionId.isNotBlank() || r.content.startsWith("[日志]")
}
