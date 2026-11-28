package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.playbook.Playbook
import java.io.File

/**
 * 统一检索门面。
 *
 * 底层召回仍由 KnowledgeIndex（BM25/向量）与 Playbook 负责；这里只做两件事：
 * 把各来源命中归一到 0..1 便于比较，以及统一 topK 截断。
 *
 * 「能不能查到」与「能不能注入」刻意分开：可注入语义由
 * [LegacyPromptAdapter.eligibleAlways] 在拼 prompt 时把关，不在这里重复一套过滤。
 */
object MemorySearch {

    data class Result(val items: List<MemoryHub.Item>) {
        val ids: List<String> get() = items.map { it.id }
    }

    fun search(
        root: File,
        query: String,
        topK: Int = 8,
        scopes: Set<String> = MemoryHub.ALL_SCOPES,
        groupId: String? = null,
    ): Result {
        if (query.isBlank()) return Result(emptyList())

        val raw = mutableListOf<Ranked>()
        val kbScopes = scopes.filter { it in KnowledgeIndex.ALL_SCOPES }.toSet()
        if (kbScopes.isNotEmpty()) {
            val hits = runCatching { KnowledgeIndex.search(root, query, topK, kbScopes, groupId) }
                .getOrDefault(emptyList())
            val max = hits.maxOfOrNull { it.score } ?: 0.0
            hits.forEach { h ->
                raw += Ranked(
                    id = h.id,
                    scope = h.scope,
                    title = h.title,
                    snippet = h.snippet,
                    normScore = if (max > 0.0) h.score / max else 0.0,
                    updatedAt = h.updatedAt,
                )
            }
        }
        if (MemoryHub.SCOPE_PLAYBOOK in scopes) {
            val hits = runCatching { Playbook.matchScored(root, query, topK) }.getOrDefault(emptyList())
            hits.forEach { (e, s) ->
                raw += Ranked(
                    id = e.id, scope = MemoryHub.SCOPE_PLAYBOOK, title = e.intent,
                    snippet = Playbook.brief(e), normScore = s.coerceIn(0.0, 1.0),
                    updatedAt = e.updatedAt,
                )
            }
        }

        val items = raw
            .sortedByDescending { it.normScore }
            .take(topK.coerceIn(1, 30))
            .map {
                MemoryHub.Item(
                    id = it.id, scope = it.scope, title = it.title,
                    snippet = it.snippet, score = it.normScore, updatedAt = it.updatedAt
                )
            }
        return Result(items)
    }

    private data class Ranked(
        val id: String, val scope: String, val title: String, val snippet: String,
        val normScore: Double, val updatedAt: Long,
    )
}
