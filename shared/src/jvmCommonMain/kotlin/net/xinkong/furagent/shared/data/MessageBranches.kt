package net.xinkong.furagent.shared.data

/**
 * 消息分支树（轻量实现）。
 *
 * 目标：重新生成/编辑时不再物理丢弃旧版本，而是把它们标记为同一 [branchKey] 的不同
 * [ChatMessage.branchIndex]；UI 可切换查看任一版本。旧数据 branchKey 为空，行为完全不变。
 *
 * 关键约束：
 *  - 分支只影响「展示与后续上下文」，不改动消息 id（缓存 toolCallId 保持稳定）。
 *  - 一个分支从某条 user 消息开始，到下一个 user 消息之前结束（一轮对话）。
 */
object MessageBranches {

    data class Branch(val key: String, val index: Int, val size: Int)

    /** 一段连续 assistant 轮次里，哪些消息属于同一个分支 key。 */
    fun branchesIn(history: List<ChatMessage>, anchorId: String): List<Branch> {
        val anchorIdx = history.indexOfFirst { it.id == anchorId }
        if (anchorIdx < 0) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<Int>>()
        var i = anchorIdx
        while (i < history.size) {
            val m = history[i]
            if (i > anchorIdx && m.role == "user" && m.type == "text") break
            if (m.branchKey.isNotBlank()) {
                grouped.getOrPut(m.branchKey) { mutableListOf() }.add(m.branchIndex)
            }
            i++
        }
        return grouped.map { (k, idxs) ->
            val distinct = idxs.distinct().sorted()
            Branch(k, distinct.lastOrNull() ?: 0, distinct.size)
        }
    }

    /**
     * 生成一个「只保留指定分支版本」的线性消息列表。
     * 对同 branchKey 的消息，仅保留 branchIndex == activeIndex 的整段；其它版本剔除。
     * 无分支消息原样保留。
     */
    fun selectBranch(history: List<ChatMessage>, key: String, activeIndex: Int): List<ChatMessage> {
        if (key.isBlank()) return history
        // 先找出该 key 出现的区间（同一轮内），区间外的消息不受影响。
        val first = history.indexOfFirst { it.branchKey == key }
        if (first < 0) return history
        var last = first
        while (last + 1 < history.size) {
            val next = history[last + 1]
            if (next.role == "user" && next.type == "text" && next.branchKey != key) break
            last++
        }
        return history.filterIndexed { idx, m ->
            if (idx < first || idx > last || m.branchKey != key) true
            else m.branchIndex == activeIndex
        }
    }

    /**
     * 重新生成时给一轮消息打分支标记，返回更新后的历史与新的 branchKey。
     * [startIndex] 是这轮 user 消息的位置；[endIndexExclusive] 是这轮结束位置（原列表）。
     */
    fun markBranch(
        history: List<ChatMessage>,
        startIndex: Int,
        endIndexExclusive: Int,
        newKey: String? = null
    ): Pair<List<ChatMessage>, String> {
        if (startIndex < 0 || endIndexExclusive <= startIndex) return history to (newKey ?: "")
        val key = newKey ?: history.getOrNull(startIndex)?.id?.let { "br_$it" } ?: "br_unknown"
        // 已有分支：沿用其 key，index 取最大值 +1；否则从 0 起。
        var maxIndex = -1
        for (i in startIndex until endIndexExclusive.coerceAtMost(history.size)) {
            val m = history[i]
            if (m.branchKey == key) maxIndex = maxOf(maxIndex, m.branchIndex)
        }
        val nextIndex = maxIndex + 1
        val updated = history.toMutableList()
        for (i in startIndex until endIndexExclusive.coerceAtMost(updated.size)) {
            updated[i] = updated[i].copy(branchKey = key, branchIndex = nextIndex)
        }
        return updated to key
    }
}
