package net.xinkong.furagent.shared.context

/**
 * 跨来源去重（工程包 C · C3）。
 *
 * 评审红线：不能看到文本相似就直接删除其中一份。
 * 因此采用五层处理，只有前两层「安全去重」，后三层只建立关联、保留内容：
 *  1. 相同来源 ID（sourceType + sourceId 都相同）→ 同一来源，去重；
 *  2. 完全相同的规范化内容 → 安全去重；
 *  3. 语义相似但表达不同 → 建立 relatedTo 关联，不删除；
 *  4. 内容存在时间差异 → 保留时间关系，不删除（较新的优先，但旧的仍可见）；
 *  5. 内容存在事实冲突 → 保留冲突信息，绝不误判为重复。
 *
 * 去重只影响最终上下文（ContextItem.eligibility），绝不修改原始数据。
 */
object ContextDeduplicator {

    data class Result(
        val items: List<ContextItem>,
        /** 每一条被去项的去向说明，供诊断。 */
        val decisions: List<Decision>,
    )

    data class Decision(
        val id: String,
        val action: Action,
        val relatedTo: String,
        val reason: String,
    )

    enum class Action {
        KEEP, DEDUPLICATED, RELATED, TIME_VARIANT, CONFLICT,
    }

    /** 事实冲突线索——出现这些词说明后写的一条可能在推翻前一条。 */
    private val CONFLICT_CUES = listOf("不再", "改成", "改为", "不要", "别再", "取消", "现在用", "换成", "反了")

    fun deduplicate(items: List<ContextItem>): Result {
        val decisions = mutableListOf<Decision>()
        val kept = mutableListOf<ContextItem>()
        val seenIds = mutableSetOf<String>()
        val seenContent = mutableMapOf<String, ContextItem>()

        // 按优先级 + 时间排序：高优先级、较新的先被保留，符合「保留最有价值的一份」。
        val ordered = items.sortedWith(
            compareBy<ContextItem> { it.priority.rank }
                .thenByDescending { it.updatedAt }
                .thenBy { it.sourceId }
        )

        ordered.forEach { item ->
            val key = "${item.sourceType}:${item.sourceId}"
            when {
                // 1. 相同来源 ID
                key in seenIds -> {
                    decisions += Decision(item.sourceId, Action.DEDUPLICATED, key, "相同来源 ID $key")
                    kept += item.copy(eligibility = ContextItem.Eligibility.DEDUPLICATED, relatedTo = listOf(key))
                }

                // 2. 规范化后完全相同
                normalize(item.content) in seenContent -> {
                    val same = seenContent[normalize(item.content)]!!
                    decisions += Decision(item.sourceId, Action.DEDUPLICATED, same.sourceId, "规范化内容完全相同")
                    kept += item.copy(eligibility = ContextItem.Eligibility.DEDUPLICATED, relatedTo = listOf(same.sourceId))
                }

                else -> {
                    // 3/4/5：与其他项建立关联但不删除。
                    val relations = mutableListOf<String>()
                    var action = Action.KEEP
                    var reason = "保留"
                    for (other in kept) {
                        if (other.eligibility != ContextItem.Eligibility.ELIGIBLE) continue
                        val a = normalize(item.content)
                        val b = normalize(other.content)
                        val sim = jaccard(a, b)
                        when {
                            // 5. 冲突优先判定：有否定线索且 token 有交集
                            hasConflict(item.content, other.content) && sim > 0.0 -> {
                                action = Action.CONFLICT
                                reason = "与 ${other.sourceId} 可能存在事实冲突，保留双方"
                                relations += other.sourceId
                            }
                            // 4. 时间差异：内容相似但时间不同
                            sim >= SEMANTIC_THRESHOLD && item.updatedAt != other.updatedAt &&
                                    item.updatedAt > 0 && other.updatedAt > 0 -> {
                                if (action == Action.KEEP) {
                                    action = Action.TIME_VARIANT
                                    reason = "与 ${other.sourceId} 是同一事实的不同时间版本"
                                }
                                relations += other.sourceId
                            }
                            // 3. 语义相似但表达不同
                            sim >= SEMANTIC_THRESHOLD -> {
                                if (action == Action.KEEP) {
                                    action = Action.RELATED
                                    reason = "与 ${other.sourceId} 语义相似，保留并建立关联"
                                }
                                relations += other.sourceId
                            }
                        }
                    }
                    seenIds += key
                    seenContent[normalize(item.content)] = item
                    decisions += Decision(item.sourceId, action, relations.firstOrNull() ?: "", reason)
                    kept += item.copy(relatedTo = relations.distinct())
                }
            }
        }

        return Result(kept, decisions)
    }

    // ------------------------------------------------------------------

    /** 语义相似阈值：只用来「建立关联」，不用来删除。 */
    const val SEMANTIC_THRESHOLD = 0.50

    private fun normalize(s: String): String =
        s.replace(Regex("\\s+"), "").lowercase()

    private fun hasConflict(a: String, b: String): Boolean =
        CONFLICT_CUES.any { a.contains(it) || b.contains(it) }

    private fun jaccard(a: String, b: String): Double {
        val ta = a.toCharArray().map { it.toString() }.toSet()
        val tb = b.toCharArray().map { it.toString() }.toSet()
        val inter = ta.intersect(tb).size
        val union = ta.union(tb).size
        return if (union == 0) 0.0 else inter.toDouble() / union
    }
}
