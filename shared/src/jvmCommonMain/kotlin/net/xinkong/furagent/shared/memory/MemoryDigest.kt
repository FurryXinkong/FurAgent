package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 记忆地图：把散落的记忆条目按主题分组，生成一份紧凑的「我记了哪些事」概览。
 *
 * 为什么需要它：
 *   现在的记忆注入是**检索式**的——用户问什么就捞几条命中的。
 *   这有一个盲区：模型永远看不到记忆的全貌。它不知道「关于这个项目我记了 14 条」，
 *   也不知道「用户其实早就说过偏好，只是这次没命中」。结果就是回答时只会用眼前几条，
 *   像个只有手电筒、没有地图的人。
 *
 * 这一层补的就是地图：**一行一个主题**，告诉模型有哪些记忆簇、各多少条、最新到哪天。
 * 需要原文时再去 kb_search 检索——地图负责「知道有什么」，检索负责「取出细节」。
 *
 * 刻意不调 LLM、不改原始记忆：
 *   1. 聚类用本地 token 重合规则就够（这里只需要分组，不需要生成新话）；
 *   2. 让模型「总结记忆」会丢细节、会把相关但不同的事并成一句错话，
 *      而 memory.json 是用户说过的原话，是证据层，不能被推理产物污染；
 *   3. 输出里没有任何新生成的结论——主题标签直接取自簇内最新一条记忆的原文开头，
 *      所以地图里出现的每个字都能追溯回原始条目。
 *
 * 触发方式（事件驱动，不是日历驱动）：
 *   新增记忆 >= [MIN_NEW_MISSING] 条，或距上次重建 >= [REBUILD_DAYS] 天。
 *   没有新增就完全空跑，靠 hash 判定，"周一到了"本身不构成理由。
 */
object MemoryDigest {

    private const val DIGEST_FILE = "memory-digest.json"
    private const val META_FILE = "memory-digest.meta.json"

    /** 积累多少条新记忆才值得重排一次主题。太多会滞后，太少会频繁抖动。 */
    const val MIN_NEW_MISSING = 5
    const val REBUILD_DAYS = 3L

    private const val MAX_TOPICS = 12
    private const val LABEL_CHARS = 16
    /** 同主题判据：至少 2 个实词重合且 Jaccard 不低于此值。 */
    private const val TOPIC_OVERLAP = 2
    private const val TOPIC_JACCARD = 0.12

    const val HEADER = "【记忆地图 · 已知上下文的分布】"
    const val FOOTER = "（以上只是索引，不含原文。需要某条的完整内容时用 kb_search 按主题检索，并以原文为准。）"

    data class Topic(
        val label: String,
        val count: Int,
        val latestAt: Long,
        val ids: List<String>
    )

    data class Digest(
        val topics: List<Topic>,
        val total: Int,
        val builtAt: Long,
    )

    data class Meta(
        val builtAt: Long = 0L,
        val memoryCount: Int = 0,
        val memoryHash: Int = 0
    )

    fun digestFile(root: File): File = File(root, DIGEST_FILE)

    fun metaFile(root: File): File = File(root, META_FILE)

    fun read(root: File): Digest? {
        val f = digestFile(root)
        if (!f.isFile) return null
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val arr = o.optJSONArray("topics") ?: JSONArray()
            val topics = (0 until arr.length()).mapNotNull { i ->
                val t = arr.optJSONObject(i) ?: return@mapNotNull null
                val ids = JSONArray().let { ja ->
                    t.optJSONArray("ids")?.let { src ->
                        for (j in 0 until src.length()) ja.put(src.optString(j, ""))
                    }
                    (0 until ja.length()).map { ja.optString(it, "") }.filter { it.isNotBlank() }
                }
                val label = t.optString("label", "").trim()
                if (label.isBlank()) return@mapNotNull null
                Topic(label, t.optInt("count", ids.size), t.optLong("latestAt", 0L), ids)
            }
            Digest(topics, o.optInt("total", 0), o.optLong("builtAt", 0L))
        } catch (_: Exception) {
            null
        }
    }

    fun meta(root: File): Meta {
        val f = metaFile(root)
        if (!f.isFile) return Meta()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            Meta(
                builtAt = o.optLong("builtAt", 0L),
                memoryCount = o.optInt("memoryCount", 0),
                memoryHash = o.optInt("memoryHash", 0)
            )
        } catch (_: Exception) {
            Meta()
        }
    }

    /** 读 memory.json 的原文与哈希。哈希一致就说明没有新素材，没必要重排。 */
    private fun readMemories(root: File): Pair<List<Mem>, Int> {
        val f = MemoryRepository.file(root)
        if (!f.isFile) return emptyList<Mem>() to 0
        return try {
            val raw = f.readText(Charsets.UTF_8)
            // 工程包 A：解析统一走 Repository，这里只做投影需要的字段映射与排序。
            val out = MemoryRepository.parse(raw)
                .filter { MemoryGovernance.isAllowed(it) }
                .map { rec -> Mem(rec.id, rec.content, rec.createdAt) }
            // 倒序：簇的标签取「最新一条」的开头，保证标签描述的是当前状态。
            out.sortedByDescending { it.createdAt } to raw.hashCode()
        } catch (_: Exception) {
            emptyList<Mem>() to 0
        }
    }

    data class Mem(val id: String, val content: String, val createdAt: Long)

    private data class Bucket(var tokens: Set<String>, val items: MutableList<Mem>)

    /**
     * 本地聚类。
     *
     * 不用 embedding：这里只需要「大概分几类」，token 重合足够，
     * 而且 embedding 需要网络和配置，不该成为记忆地图能否生成的前置条件。
     */
    fun cluster(memories: List<Mem>): List<Topic> {
        if (memories.isEmpty()) return emptyList()
        val buckets = mutableListOf<Bucket>()
        for (m in memories) {
            // 不能用 2..4：tokenize 会把 "android" / "kotlin" 这类完整英文词
            // 作为长 term 返回，截到 4 字以内就全没了，含技术栈的记忆反而聚不到一起。
            // 这里要的是「主题相关性」，长词恰恰是最有区分度的信号。
            val toks = KnowledgeIndex.tokenize(m.content)
                .filter { it.length in 2..16 }
                .toSet()
            var target: Bucket? = null
            for (b in buckets) {
                if (b.tokens.isEmpty() || toks.isEmpty()) continue
                val inter = toks.count { it in b.tokens }
                if (inter < TOPIC_OVERLAP) continue
                val union = toks.size + b.tokens.size - inter
                if (union > 0 && inter.toDouble() / union >= TOPIC_JACCARD) {
                    target = b
                    break
                }
            }
            if (target == null) {
                target = Bucket(toks, mutableListOf())
                buckets.add(target)
            } else {
                target.tokens = target.tokens + toks
            }
            target.items.add(m)
        }

        // 簇太多时把最小的几个并进「其他」，避免地图本身变成一堵墙。
        val sorted = buckets.sortedByDescending { it.items.size }
        val kept = sorted.take(MAX_TOPICS - 1)
        val rest = sorted.drop(MAX_TOPICS - 1).flatMap { it.items }
        val groups = kept.toMutableList()
        if (rest.isNotEmpty()) {
            groups.add(
                Bucket(
                    emptySet(),
                    rest.sortedByDescending { it.createdAt }.toMutableList()
                )
            )
        }

        return groups.map { b ->
            val label = if (b === groups.lastOrNull() && b.tokens.isEmpty()) {
                "其他"
            } else {
                labelOf(b.items.first().content)
            }
            Topic(label, b.items.size, b.items.first().createdAt, b.items.map { it.id })
        }.sortedByDescending { it.count }
    }

    /** 标签直接取自原文开头，不做生成——这样地图里没有一句模型编出来的话。 */
    private fun labelOf(content: String): String {
        val body = content
            .removePrefix("[项目]")
            .removePrefix("[日志]")
            .removePrefix("[偏好]")
            .trim()
        return body.replace(Regex("\\s+"), " ").take(LABEL_CHARS)
            .ifBlank { "未命名" }
    }

    /** 全量重建。没有素材时返回 null 并清掉旧地图，避免遗留过期上下文。 */
    fun rebuild(root: File): Digest? {
        val (memories, hash) = readMemories(root)
        if (memories.isEmpty()) {
            clear(root)
            return null
        }
        val now = System.currentTimeMillis()
        val digest = Digest(cluster(memories), memories.size, now)
        try {
            JsonFile.atomicWrite(
                digestFile(root),
                JSONObject().apply {
                    put("total", digest.total)
                    put("builtAt", now)
                    put("topics", JSONArray().apply {
                        digest.topics.forEach { t ->
                            put(JSONObject().apply {
                                put("label", t.label)
                                put("count", t.count)
                                put("latestAt", t.latestAt)
                                put("ids", JSONArray().apply { t.ids.forEach { id -> put(id) } })
                            })
                        }
                    })
                }.toString()
            )
            JsonFile.atomicWrite(
                metaFile(root),
                JSONObject().apply {
                    put("builtAt", now)
                    put("memoryCount", memories.size)
                    put("memoryHash", hash)
                }.toString()
            )
        } catch (_: Exception) {
            return null
        }
        return digest
    }

    /**
     * 视情况重建。
     *
     * 注意 hash 判定放在最前：memory.json 没变就一字节都不写。
     * 这正是用户设想里「当天已经全量处理过就不再处理未处理记忆」的正确版本——
     * 不是靠周期跳过，而是靠内容没变跳过。
     */
    fun maybeRebuild(root: File): Boolean {
        val (memories, hash) = readMemories(root)
        if (memories.isEmpty()) return false
        val m = meta(root)
        if (m.builtAt > 0L && m.memoryHash == hash) return false
        val newCount = memories.size - m.memoryCount
        val days = (System.currentTimeMillis() - m.builtAt) / 86_400_000L
        if (m.builtAt > 0L && newCount < MIN_NEW_MISSING && days < REBUILD_DAYS) return false
        return rebuild(root) != null
    }

    /**
     * 注入 system prompt 的紧凑版。
     *
     * 只列主题名与条数，不展开原文：地图的使命是「让模型知道有什么」，
     * 原文由 kb_search 按需取。展开原文会与检索注入重复，白占几千 token。
     */
    fun renderForPrompt(root: File, groupId: String? = null): String {
        // R1 修复（二次）：只从持久化的 topic.ids 取最新时间有个漏洞——节流（<5 条）
        // 期间新增的记忆 id 根本不在 ids 快照里，它的日期渲染不出来。旧测试靠时区巧合
        // （旧记忆的 UTC 时间恰好格式化成同一天）假阳性通过，跨天后就露馅：实际已有
        // 11-16 的新记忆，地图仍显示 11-15。
        // 正解：渲染时用当前有效记忆【实时聚类】，时间与条数都取实时值；持久化地图仍
        // 按 maybeRebuild 节流不重写（结构稳定性不变），这里只影响渲染口径。
        val liveMems = MemoryRepository.readAll(root)
            .filter { MemoryGovernance.isAllowed(it) }
            .filter { m -> groupId == null || net.xinkong.furagent.shared.data.GroupScope.isVisible(m.groupId, groupId) }
            .map { Mem(it.id, it.content, it.createdAt) }
            .sortedByDescending { it.createdAt }
        if (liveMems.isEmpty()) return ""
        val liveTopics = cluster(liveMems).take(MAX_TOPICS)
        return buildString {
            appendLine(HEADER)
            appendLine("共 " + liveMems.size + " 条记忆，分布在 " + liveTopics.size + " 个主题：")
            liveTopics.forEach { t ->
                val day = if (t.latestAt > 0L)
                    net.xinkong.furagent.shared.util.DateFormats.formatDate(t.latestAt).takeLast(5)
                else ""
                appendLine("· " + t.label + "（" + t.count + " 条" +
                        (if (day.isNotBlank()) "，最新 $day" else "") + "）")
            }
            append(FOOTER)
        }.trim()
    }

    fun clear(root: File) {
        try { digestFile(root).delete() } catch (_: Exception) { }
        try { metaFile(root).delete() } catch (_: Exception) { }
    }
}
