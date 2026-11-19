package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex

/**
 * 事实演进分析（R4）。
 *
 * 评审要求区分三种关系，不能混为一谈：
 *  1. 内容重复：两条说同一件事 → 建议合并（走 MemoryHub.mergeDuplicates）；
 *  2. 事实冲突：对同一件事给出不同结论且无时间先后 → 仅报告，人工裁决；
 *  3. 历史演进：旧事实曾成立，后被新事实取代（如"脚本版"→"已迁移 MCP"）
 *     → 保留旧记忆作历史证据，建立关联，建议标记 supersededBy，默认检索优先新结论。
 *
 * 本对象只产出**可审查建议**，绝不自动修改任何记忆——处置权在用户。
 */
object EvolutionAnalyzer {

    enum class Relation { DUPLICATE, CONFLICT, EVOLUTION }

    data class Suggestion(
        val oldId: String,
        val newId: String,
        val relation: Relation,
        val reason: String,
        val actions: List<String>,
        val confidence: Double,
    )

    /** 演进线索：新事实推翻旧做法。 */
    private val EVOLUTION_CUES = listOf(
        "已迁移", "迁移至", "已升级", "升级为", "已弃用", "已废弃", "不再使用",
        "改为", "改成", "现在用", "换成", "替代", "已替换", "已改用"
    )
    /** 纯冲突线索：给出不同结论但无明显时间演进。 */
    private val CONFLICT_CUES = listOf("但是", "然而", "不对", "错误", "矛盾", "相反")

    /**
     * 分析一组记忆（按 id 可追溯），产出演进/冲突建议。
     * @param records 当前有效记忆；@param duplicates 已知的重复组（来自 MemoryHub.duplicates）
     */
    fun analyze(
        records: List<MemoryRecord>,
        duplicates: List<MemoryHub.DuplicateGroup> = emptyList(),
    ): List<Suggestion> {
        val out = mutableListOf<Suggestion>()

        // 1) 已知重复组 → 合并建议
        duplicates.forEach { g ->
            out += Suggestion(
                oldId = g.keepId, newId = g.keepId, relation = Relation.DUPLICATE,
                reason = "疑似重复（相似度 ${String.format("%.2f", g.similarity)}）",
                actions = listOf("人工确认后走 mergeDuplicates", "保留较新的一条", "不改写内容"),
                confidence = g.similarity,
            )
            g.dropIds.forEach { drop ->
                out += Suggestion(
                    oldId = drop, newId = g.keepId, relation = Relation.DUPLICATE,
                    reason = "与 ${g.keepId} 内容高度重合",
                    actions = listOf("人工确认后可废弃此条", "保留原始内容以便撤销"),
                    confidence = g.similarity,
                )
            }
        }

        // 2/3) 两两比较：识别历史演进与冲突
        val active = records.filter { MemoryGovernance.isAllowed(it) }
        for (i in active.indices) {
            for (j in i + 1 until active.size) {
                val a = active[i]; val b = active[j]
                val newer = if (a.createdAt >= b.createdAt) a else b
                val older = if (newer === a) b else a
                val ta = tokenize(a.content); val tb = tokenize(b.content)
                val inter = ta.count { it in tb }
                if (inter < 2) continue
                val union = ta.size + tb.size - inter
                val sim = if (union == 0) 0.0 else inter.toDouble() / union
                if (sim < 0.20) continue

                when {
                    EVOLUTION_CUES.any { newer.content.contains(it) } -> {
                        out += Suggestion(
                            oldId = older.id, newId = newer.id, relation = Relation.EVOLUTION,
                            reason = "较新记忆含演进线索，且主题相近（相似度 ${String.format("%.2f", sim)}）",
                            actions = listOf(
                                "保留 ${older.id} 作为历史证据（不要删除）",
                                "建立 ${older.id} → ${newer.id} 的替代关联",
                                "建议将 ${older.id} 标记 supersededBy=${newer.id}",
                                "默认检索优先返回 ${newer.id}"
                            ),
                            confidence = sim,
                        )
                    }
                    CONFLICT_CUES.any { newer.content.contains(it) || older.content.contains(it) } -> {
                        out += Suggestion(
                            oldId = older.id, newId = newer.id, relation = Relation.CONFLICT,
                            reason = "两条对同一主题给出不同表述，无明显时间演进",
                            actions = listOf("仅报告，请人工裁决", "不自动合并或删除"),
                            confidence = sim,
                        )
                    }
                }
            }
        }
        return out.take(30)
    }

    private fun tokenize(s: String): Set<String> =
        KnowledgeIndex.tokenize(s).filter { it.length in 2..16 }.toSet()
}
