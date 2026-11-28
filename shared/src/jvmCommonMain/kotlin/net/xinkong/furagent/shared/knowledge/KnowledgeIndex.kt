package net.xinkong.furagent.shared.knowledge

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex.searchLexicalScored
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.*
import kotlin.math.ln

/**
 * 统一知识索引（双端共用）。
 *
 * 为什么要这一层：
 *   之前「记忆」是 MemoryStore.search() 的纯 contains，「工作日记」是 DiaryStore.read()
 *   的按天/关键词过滤，导入的资料压根没有入口。三者互不相通，而且 system prompt
 *   只做 takeLast(20) —— 记忆一多，真正跟当前问题相关的那条反而被挤掉了。
 *   知识库不是「再加一个存储」，而是「给已有存储加一个检索层」。
 *
 * 索引来源（都以 {root} 为根，双端目录约定一致，因此无需平台注入）：
 *   - {root}/memory.json          长期记忆 / 会话摘要      scope=memory
 *   - {root}/diary/YYYY-MM-DD.md 按天工作日记，按 ## 分段  scope=diary
 *   - {root}/kb/docs.json         用户/AI 导入的资料        scope=doc
 *
 * 索引不落盘，按「文件名 + size + mtime」签名做内存缓存：
 *   源数据本来就在磁盘上，再存一份倒排索引只会带来双写不一致。
 *   每次 rebuild 只是读几个小文件 + 分词，成本远小于一次 LLM 请求。
 *
 * 打分：简化 BM25 + 中文 bigram 分词 + 覆盖率/标题/来源加权。
 *   中文没有空格，纯 contains 对「上次那个压缩模型」这类问法完全无能为力，
 *   所以中文按「单字 + 相邻二字 + 长串」一起建 term，英文/数字按词。
 */
object KnowledgeIndex {

    const val SCOPE_MEMORY = "memory"
    const val SCOPE_DIARY = "diary"
    const val SCOPE_DOC = "doc"

    /** 命中来源标记，供渲染层告诉 AI「这条是词面命中还是语义命中」。 */
    const val SOURCE_LEXICAL = "lexical"
    const val SOURCE_VECTOR = "vector"
    const val SOURCE_HYBRID = "hybrid"

    val ALL_SCOPES: Set<String> = setOf(SCOPE_MEMORY, SCOPE_DIARY, SCOPE_DOC)

    private const val KB_DIR = "kb"
    private const val DOCS_FILE = "docs.json"
    private const val MAX_DOC_CHARS = 300_000
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val MAX_DIARY_FILES = 120
    private const val CHUNK_CHARS = 600
    private const val CHUNK_OVERLAP = 80
    private const val MAX_CHUNKS_PER_TEXT = 60
    private const val K1 = 1.5
    private const val B = 0.75

    private val lock = Any()

    /** 一个可检索的最小单元。id 形如 "<源 id>#<块序号>"，substringBefore('#') 可回查原始记录。 */
    data class Chunk(
        val id: String,
        val scope: String,
        val title: String,
        val text: String,
        val updatedAt: Long,
        /** 分组归属。空串=全局可见；非空=仅该组可见。 */
        val groupId: String = ""
    )

    data class Hit(
        val id: String,
        val scope: String,
        val title: String,
        val text: String,
        val snippet: String,
        val score: Double,
        val updatedAt: Long,
        /** 命中来源：lexical（词面）/ vector（语义）/ hybrid（两者都有）。 */
        val source: String = SOURCE_LEXICAL,
        /** 分组归属，从 Chunk 传播，供 search 返回前按当前组过滤。 */
        val groupId: String = ""
    )

    data class Doc(
        val id: String,
        val title: String,
        val text: String,
        val tags: List<String>,
        val createdAt: Long,
        /** 最近一次修改时间。时间衰减用它，而不是创建时间——改过的资料应当重新变「新」。 */
        val updatedAt: Long = createdAt,
        val origin: String = "",
        /** 分组作用域。空串=全局可见；非空=仅该分组可见。 */
        val groupId: String = ""
    )

    data class Stats(
        val docs: Int,
        val chunks: Int,
        val memory: Int,
        val diary: Int,
        val kb: Int,
        /** 已缓存的向量条数（未启用向量检索时为 0）。 */
        val vectors: Int = 0,
        val dims: Int = 0,
        /** 最近一次检索实际使用的模式：bm25 / hybrid。 */
        val mode: String = "bm25"
    )

    private data class Cache(val key: String, val chunks: List<Chunk>)

    @Volatile
    private var cache: Cache? = null

    // 检索分词缓存：BM25 每轮都会对全部 chunk 重新 tokenize，这是检索的 CPU 大头。
    // chunk 内容不变则分词结果不变，按 (id, text/title hash) 缓存；索引重建后内容变了
    // 签名自然不同。设上限防止反复重建时旧签名无限累积。
    private data class Tokens(val all: List<String>, val title: Set<String>)
    private val tokenCache = java.util.concurrent.ConcurrentHashMap<String, Tokens>()

    private fun tokensOf(c: Chunk): Tokens {
        val key = c.id + "#" + c.title.hashCode() + "#" + c.text.hashCode()
        tokenCache[key]?.let { return it }
        val t = Tokens(tokenize(c.title + " " + c.text), tokenize(c.title).toSet())
        if (tokenCache.size > 20000) tokenCache.clear()
        tokenCache[key] = t
        return t
    }

    // region 分词 / 打分

    private val STOP_WORDS = setOf(
        "的", "了", "是", "在", "和", "与", "或", "也", "就", "都", "而", "及", "着", "过",
        "吗", "呢", "吧", "啊", "把", "被", "让", "给", "对", "从", "到", "为", "以", "这",
        "那", "有", "我", "你", "他", "它", "们", "个", "中", "上", "下", "不", "要", "会",
        "能", "可", "请", "帮", "一下", "什么", "怎么", "如何", "为什么", "一个", "可以",
        "这个", "那个", "还有", "以及", "然后", "现在", "之前", "之后", "用户", "a", "an",
        "the", "is", "are", "to", "of", "and", "for", "in", "on", "with", "at", "by", "i",
        "you", "my", "me", "it", "do", "does", "be", "this", "that"
    )

    private fun isCjk(c: Char): Boolean {
        val code = c.code
        return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF
    }

    /** 英文/数字按词，中文按单字 + bigram + 长串。返回顺序无关，调用方按集合用。 */
    fun tokenize(input: String): List<String> {
        val s = input.lowercase()
        val out = mutableListOf<String>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.code < 128 && c.isLetterOrDigit() -> {
                    val start = i
                    while (i < s.length && s[i].code < 128 && s[i].isLetterOrDigit()) i++
                    val w = s.substring(start, i)
                    if (w.length >= 2 && w !in STOP_WORDS) out.add(w)
                }
                isCjk(c) -> {
                    val start = i
                    while (i < s.length && isCjk(s[i])) i++
                    val seg = s.substring(start, i)
                    for (ch in seg) {
                        val one = ch.toString()
                        if (one !in STOP_WORDS) out.add(one)
                    }
                    for (j in 0 until seg.length - 1) {
                        val bg = seg.substring(j, j + 2)
                        if (bg !in STOP_WORDS) out.add(bg)
                    }
                    // 整段（>=3 字）作为长 term，命中时权重更高，避免单字噪声刷分
                    if (seg.length >= 3) out.add(seg)
                }
                else -> i++
            }
        }
        return out
    }

    private fun snippet(text: String, qTokens: List<String>): String {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        if (flat.length <= 260) return flat
        val lower = flat.lowercase()
        val pos = qTokens.map { lower.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: 0
        val start = (pos - 60).coerceAtLeast(0)
        val end = (start + 260).coerceAtMost(flat.length)
        return (if (start > 0) "…" else "") + flat.substring(start, end) +
                (if (end < flat.length) "…" else "")
    }

    // endregion

    // region 索引构建

    /** 源数据签名：只 stat 不读正文，命中缓存时零解析开销。 */
    private fun signature(root: File): String {
        val sb = StringBuilder()
        // 必须带上根目录：不同数据目录（多会话 / 单测临时目录 / 导入的备份）
        // 里的同名文件 size+mtime 完全可能一致，不带路径会直接串缓存，
        // 表现为「在 A 目录搜到了 B 目录的记忆」。
        sb.append(root.absolutePath).append('|')
        fun mark(f: File) {
            sb.append(f.name).append(':')
                .append(if (f.isFile) f.length() else -1L).append(':')
                .append(f.lastModified()).append(';')
        }
        mark(File(root, "memory.json"))
        mark(File(root, "$KB_DIR/$DOCS_FILE"))
        val d = File(root, "diary")
        if (d.isDirectory) {
            (d.listFiles() ?: emptyArray())
                .filter { it.isFile && it.name.endsWith(".md") }
                .sortedBy { it.name }
                .takeLast(MAX_DIARY_FILES)
                .forEach { mark(it) }
        }
        return sb.toString()
    }

    /** 主动失效缓存（导入/删除资料后调用）。 */
    fun invalidate() {
        cache = null
    }

    fun allChunks(root: File): List<Chunk> = synchronized(lock) {
        val key = signature(root)
        val hit = cache
        if (hit != null && hit.key == key) hit.chunks
        else {
            val built = buildChunks(root)
            cache = Cache(key, built)
            built
        }
    }

    /** 把长文本切成有重叠的块，短文本原样返回。 */
    private fun splitText(text: String): List<String> {
        val clean = text.trim()
        if (clean.length <= CHUNK_CHARS) return listOf(clean)
        val out = mutableListOf<String>()
        var start = 0
        while (start < clean.length && out.size < MAX_CHUNKS_PER_TEXT) {
            var end = (start + CHUNK_CHARS).coerceAtMost(clean.length)
            // 尽量在换行/句号处断开，避免把一句话劈成两半
            if (end < clean.length) {
                val last = end.coerceAtMost(clean.length - 1)
                val probe = clean.lastIndexOf('\n', last)
                val dot = maxOf(clean.lastIndexOf('。', last), clean.lastIndexOf('.', last))
                val cut = maxOf(probe, dot)
                if (cut > start + CHUNK_CHARS / 2) end = cut + 1
            }
            out.add(clean.substring(start, end).trim())
            if (end >= clean.length) break
            start = (end - CHUNK_OVERLAP).coerceAtLeast(start + 1)
        }
        return out.filter { it.isNotBlank() }
    }

    private fun buildChunks(root: File): List<Chunk> {
        val out = mutableListOf<Chunk>()

        // 1) 长期记忆 / 会话摘要
        // 工程包 A：解析统一走 MemoryRepository，这里只保留「切成检索 chunk」的职责。
        // emptyIdPrefix="m" 保持历史 chunk id 契约（原实现空 id 用 "m$i" 兜底）。
        val mf = net.xinkong.furagent.shared.memory.MemoryRepository.file(root)
        if (mf.isFile) {
            try {
                net.xinkong.furagent.shared.memory.MemoryRepository
                    .readAll(root, emptyIdPrefix = "m")
                    .filter { net.xinkong.furagent.shared.memory.MemoryGovernance.isAllowed(it) }
                    .forEach { rec ->
                        val title = when {
                            rec.sessionId.isNotBlank() -> "会话摘要"
                            rec.content.startsWith("[项目]") -> "项目笔记"
                            rec.content.startsWith("[日志]") -> "工作日志"
                            else -> "长期记忆"
                        }
                        val ts = if (rec.createdAt > 0L) rec.createdAt else mf.lastModified()
                        splitText(rec.content).forEachIndexed { j, part ->
                            out.add(Chunk("${rec.id}#$j", SCOPE_MEMORY, title, part, ts, rec.groupId))
                        }
                    }
            } catch (_: Exception) {
                // 记忆文件损坏时不影响日记/资料检索
            }
        }

        // 2) 工作日记：按 ## 分段，一段一个可检索单元
        val dd = File(root, "diary")
        if (dd.isDirectory) {
            val files = (dd.listFiles() ?: emptyArray())
                .filter { it.isFile && Regex("""^\d{4}-\d{2}-\d{2}\.md$""").matches(it.name) }
                .sortedByDescending { it.name }
                .take(MAX_DIARY_FILES)
            var seq = 0
            for (f in files) {
                val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { continue }
                if (text.isBlank()) continue
                val sections = text.split(Regex("(?m)^(?=## )"))
                for (s in sections) {
                    val body = s.trim()
                    if (!body.startsWith("## ")) continue
                    val head = body.lineSequence().firstOrNull().orEmpty()
                        .removePrefix("## ").trim().take(80)
                    splitText(body).forEachIndexed { j, part ->
                        out.add(
                            Chunk(
                                "diary:${f.nameWithoutExtension}:${seq++}#$j",
                                SCOPE_DIARY,
                                "${f.nameWithoutExtension} · $head",
                                part,
                                f.lastModified()
                            )
                        )
                    }
                }
            }
        }

        // 3) 导入的资料
        for (doc in readDocs(root)) {
            splitText(doc.text).forEachIndexed { j, part ->
                out.add(Chunk("${doc.id}#$j", SCOPE_DOC, doc.title, part, doc.updatedAt, doc.groupId))
            }
        }

        return out
    }

    // endregion

    // region 检索

    /**
     * 统一检索入口。
     *
     * 先看有没有「本轮预热好的混合检索结果」（Agent 在请求前异步算好），
     * 有就直接用；没有则走纯 BM25。这样设计的原因：
     *   - 不开向量检索时行为与之前完全一致，零回归；
     *   - 开了以后 AI 每轮对话都能吃到语义召回，而所有同步调用点
     *     （MemoryStore.toPromptString / KnowledgeTools.renderForPrompt）
     *     不必改成 suspend，改动面小、不会把 UI 线程拖进网络请求。
     */
    fun search(
        root: File,
        query: String,
        topK: Int = 6,
        scopes: Set<String> = ALL_SCOPES,
        /**
         * 当前会话所属分组。null=不过滤（向后兼容旧调用，等同全局视图）；
         * 传值时只返回「全局 + 该组」内容，其他组私有内容在此被挡住。
         */
        groupId: String? = null
    ): List<Hit> {
        if (groupId == null) {
            hybridCached(root, query, scopes)?.let { return it.take(topK.coerceIn(1, 30)) }
            return searchLexical(root, query, topK, scopes)
        }
        // 按组过滤时放大候选池：别组内容若占满 topK，本组内容会取不到。
        // 缓存按全量保存，这里只过滤返回值，各组互不污染。
        val wide = (topK.coerceIn(1, 30) * 6).coerceAtMost(180)
        val raw = hybridCached(root, query, scopes)?.let { it.take(wide) }
            ?: searchLexical(root, query, wide, scopes)
        return raw.filter {
            net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, groupId)
        }.take(topK.coerceIn(1, 30))
    }

    /**
     * BM25-ish 打分（不设置信门槛，返回全量排序结果）。
     *
     * 拆出这一层是为了让混合检索能拿到「完整的词面候选」，
     * 而不是被门槛提前砍掉——融合时需要知道某条到底是第几名、分数多少。
     *
     * @param scopes 限定来源；MemoryStore 注入 prompt 时只取 memory + doc，
     *               避免把流水账日记塞进 system prompt。
     */
    private fun searchLexicalScored(
        root: File,
        query: String,
        scopes: Set<String> = ALL_SCOPES
    ): List<Pair<Hit, Int>> {
        val qTokens = tokenize(query).distinct()
        if (qTokens.isEmpty()) return emptyList()
        val chunks = allChunks(root).filter { it.scope in scopes }
        if (chunks.isEmpty()) return emptyList()

        val tokenLists = chunks.map { tokensOf(it).all }
        val df = HashMap<String, Int>()
        tokenLists.forEach { tks ->
            tks.toSet().forEach { df[it] = (df[it] ?: 0) + 1 }
        }
        val n = chunks.size.toDouble()
        val avgdl = tokenLists.map { it.size }.average().coerceAtLeast(1.0)
        val nowMs = System.currentTimeMillis()

        // (命中, 命中的强 term 数)。强 term 数用来做绝对置信判定。
        val hits = mutableListOf<Pair<Hit, Int>>()
        for ((idx, c) in chunks.withIndex()) {
            val tks = tokenLists[idx]
            if (tks.isEmpty()) continue
            val tf = HashMap<String, Int>()
            tks.forEach { tf[it] = (tf[it] ?: 0) + 1 }
            var score = 0.0
            var matched = 0
            var strongMatched = 0
            for (q in qTokens) {
                val f = tf[q] ?: continue
                val docFreq = df[q] ?: continue
                val idf = ln(1.0 + (n - docFreq + 0.5) / (docFreq + 0.5))
                val norm = f + K1 * (1 - B + B * tks.size / avgdl)
                // 中文单字的 df 接近全集、几乎不携带信息。实测问「用户多大 昵称叫什么」
                // 时，长日记块靠一堆单字累加就能刷到第一名，把无关内容喂给 AI。
                // 单字降到极低权重，bigram 正常，>=3 字的长 term 加权。
                val weight = when {
                    q.length >= 3 -> 1.6
                    q.length == 2 -> 1.0
                    else -> 0.12
                }
                score += idf * (f * (K1 + 1.0)) / norm * weight
                matched++
                if (q.length >= 2) strongMatched++
            }
            if (score <= 0.0) continue
            // query 里有 bigram/词时，纯靠单字凑出来的「命中」不算命中；
            // query 本身全是单字（如「钱」）时放行，避免一个结果都搜不到。
            if (qTokens.any { it.length >= 2 } && strongMatched == 0) continue
            // 覆盖率：只命中一个高频字不该排到前面
            score *= 1.0 + 0.35 * (matched.toDouble() / qTokens.size)
            val titleTokens = tokensOf(c).title
            if (qTokens.any { it in titleTokens }) score *= 1.25
            score *= when (c.scope) {
                SCOPE_MEMORY -> 1.15   // 用户明确记住的事实优先
                SCOPE_DOC -> 1.05
                else -> 1.0            // 日记是过程记录，事实密度低
            }
            score *= recencyWeight(c.updatedAt, nowMs)
            hits.add(
                Hit(
                    id = c.id,
                    scope = c.scope,
                    title = c.title,
                    text = c.text,
                    snippet = snippet(c.text, qTokens),
                    score = score,
                    updatedAt = c.updatedAt,
                    groupId = c.groupId
                ) to strongMatched
            )
        }
        return hits.sortedByDescending { it.first.score }
    }

    /** 纯词面检索：在 [searchLexicalScored] 之上应用绝对 / 相对置信门槛。 */
    private fun searchLexical(
        root: File,
        query: String,
        topK: Int = 6,
        scopes: Set<String> = ALL_SCOPES
    ): List<Hit> {
        val qTokens = tokenize(query).distinct()
        if (qTokens.isEmpty()) return emptyList()
        val sorted = searchLexicalScored(root, query, scopes)
        if (sorted.isEmpty()) return emptyList()

        // 绝对置信门槛：query 有多个 bigram/词时，最佳结果至少也要命中两个。
        // 实测「用户多大 昵称叫什么」在答案记忆被禁用后，所有结果都只蹭到一个
        // 「昵称」，却仍被硬塞成 3 条命中，AI 会拿这些噪声当依据编答案。
        // 现在这种情况直接返回空，让 kb_search 明确回「未命中」。
        val queryStrong = qTokens.count { it.length >= 2 }
        val minStrong = if (queryStrong >= 2) 2 else 1
        if (sorted.first().second < minStrong) return emptyList()

        // 相对阈值：只留与最佳结果同一量级的命中。
        // 候选池放大到 3 倍再交给 MMR —— 多样性重排需要有余量可挑，
        // 只拿 topK 个去重排等于没得选。
        val best = sorted.first().first.score
        val pool = sorted.take(topK.coerceIn(1, 30) * 3)
            .filter { it.first.score >= best * 0.35 }
            .map { it.first }
        return diversify(pool, topK.coerceIn(1, 30))
    }

    /**
     * 时间衰减：半衰期 90 天，下限 0.75。
     *
     * 不做硬淘汰——三个月前的技术决策依然有效，只是不该和昨天的记录同权。
     * 下限 0.75 保证「旧但强相关」的内容仍然能排上来，不会被新噪声彻底压死。
     */
    private fun recencyWeight(updatedAt: Long, nowMs: Long): Double {
        if (updatedAt <= 0L) return 1.0
        val days = ((nowMs - updatedAt).toDouble() / 86_400_000.0).coerceAtLeast(0.0)
        return 0.75 + 0.25 / (1.0 + days / 90.0)
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var inter = 0
        for (t in a) if (t in b) inter++
        return inter.toDouble() / (a.size + b.size - inter)
    }

    /**
     * MMR 多样性重排。
     *
     * 没有这一步时，一份被切成 60 块的长文档可以靠内部高度相似占满整个 topK，
     * 用户看到「6 条命中」其实只有 1 个信息源。这里用 token 集合的 Jaccard
     * 衡量冗余度，对「和已选结果太像」的候选按比例打折。
     *
     * lambda 取 0.75：相关性仍是主导，冗余只做 25% 以内的惩罚，
     * 不会为了多样性把明显更相关的条目挤掉。
     */
    private fun diversify(hits: List<Hit>, topK: Int, lambda: Double = 0.75): List<Hit> {
        if (hits.size <= 1) return hits.take(topK)
        val tokens = hits.map { tokenize(it.text).toSet() }
        val picked = mutableListOf<Int>()
        val rest = hits.indices.toMutableList()
        while (picked.size < topK && rest.isNotEmpty()) {
            var bestPos = 0
            var bestVal = Double.NEGATIVE_INFINITY
            for ((pos, idx) in rest.withIndex()) {
                var maxSim = 0.0
                for (p in picked) {
                    val s = jaccard(tokens[idx], tokens[p])
                    if (s > maxSim) maxSim = s
                }
                val v = lambda * hits[idx].score - (1.0 - lambda) * maxSim * hits[idx].score
                if (v > bestVal) {
                    bestVal = v
                    bestPos = pos
                }
            }
            picked.add(rest.removeAt(bestPos))
        }
        return picked.map { hits[it] }
    }

    // region 混合检索（词面 + 向量 + 融合 + 重排）

    private data class HybridKey(val root: String, val query: String, val scopes: String)
    private data class HybridEntry(val hits: List<Hit>, val at: Long, val mode: String)

    private const val HYBRID_TTL_MS = 5 * 60 * 1000L
    private const val HYBRID_CACHE_MAX = 24

    private val hybridCache =
        object : LinkedHashMap<HybridKey, HybridEntry>(HYBRID_CACHE_MAX, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<HybridKey, HybridEntry>?
            ): Boolean = size > HYBRID_CACHE_MAX
        }

    @Volatile
    private var lastMode: String = "bm25"

    /** 最近一次检索实际使用的模式：bm25 / hybrid。面板与统计用它说明现状。 */
    fun lastMode(): String = lastMode

    private fun hybridCached(root: File, query: String, scopes: Set<String>): List<Hit>? {
        val key = HybridKey(root.absolutePath, query.trim(), scopes.sorted().joinToString(","))
        synchronized(hybridCache) {
            val e = hybridCache[key] ?: return null
            if (System.currentTimeMillis() - e.at > HYBRID_TTL_MS) {
                hybridCache.remove(key)
                return null
            }
            lastMode = e.mode
            return e.hits
        }
    }

    /**
     * 预热混合检索：Agent 在每轮请求前调用一次（suspend 上下文）。
     *
     * 一次调用把几个常用 scope 组合都算好并缓存，这样 MemoryStore（只查 memory）
     * 与 renderForPrompt（只查 doc）这些同步调用点也能直接读到融合结果，
     * 不必为了向量检索把整条调用链改成 suspend。
     *
     * @return 是否真正启用了向量检索；false 表示已安静退回 BM25（不是错误）
     */
    suspend fun warmup(root: File, query: String, cfg: EmbeddingConfig?): Boolean {
        val q = query.trim()
        if (q.isBlank()) return false
        val clean = cfg?.sanitized()
        if (clean == null || !clean.usable) {
            lastMode = "bm25"
            return false
        }
        val qTokens = tokenize(q).distinct()
        if (qTokens.isEmpty()) return false

        val all = allChunks(root)
        if (all.isEmpty()) return false
        val store = VectorIndex.sync(root, clean, all) ?: run {
            lastMode = "bm25"
            return false
        }
        if (store.size == 0) {
            lastMode = "bm25"
            return false
        }
        val qvec = EmbeddingClient.embedOne(clean, q) ?: run {
            lastMode = "bm25"
            return false
        }
        if (store.dims > 0 && qvec.size != store.dims) {
            // 维度不一致说明索引是旧模型留下的，清掉重建，本轮先退回 BM25
            VectorIndex.clear(root)
            lastMode = "bm25"
            return false
        }

        val byId = all.associateBy { it.id }
        val vectorRanked = VectorIndex.cosineSearch(store, qvec, byId.keys, 60)
        if (vectorRanked.isEmpty()) {
            lastMode = "bm25"
            return false
        }

        val combos = listOf(
            ALL_SCOPES,
            setOf(SCOPE_MEMORY),
            setOf(SCOPE_DOC),
            setOf(SCOPE_DIARY),
            setOf(SCOPE_MEMORY, SCOPE_DOC)
        )
        var any = false
        for (scopes in combos) {
            val hits = fuse(root, q, qTokens, scopes, vectorRanked, byId)
            if (hits.isNotEmpty()) any = true
            val key = HybridKey(root.absolutePath, q, scopes.sorted().joinToString(","))
            synchronized(hybridCache) {
                hybridCache[key] = HybridEntry(hits, System.currentTimeMillis(), "hybrid")
            }
        }
        lastMode = if (any) "hybrid" else "bm25"
        return any
    }

    /**
     * 融合 + 重排。
     *
     * 为什么不是教科书式纯 RRF（1/(k+rank)）：
     *   纯 RRF 只看名次不看分数强弱，一个勉强蹭进来的第 1 名和真正强相关的第 1 名
     *   权重完全一样。实测里中文单字噪声就是靠名次混进前排的。
     * 这里三层叠加：
     *   1. BM25 分经 sigmoid 映射到 0..1（弱分自然压低）；
     *   2. 余弦相似度做下限拉伸（<0.20 视为不相关，0.90 视为完全相关）；
     *   3. 名次 RRF 只作为小幅加成，打破同分僵局。
     * 最后乘来源权重：用户明确记住的事实 > 导入资料 > 过程日记。
     */
    private fun fuse(
        root: File,
        query: String,
        qTokens: List<String>,
        scopes: Set<String>,
        vectorRanked: List<Pair<String, Double>>,
        byId: Map<String, Chunk>
    ): List<Hit> {
        val lex = searchLexicalScored(root, query, scopes)
        val lexRank = HashMap<String, Int>(lex.size * 2)
        val lexScore = HashMap<String, Double>(lex.size * 2)
        val lexStrong = HashMap<String, Int>(lex.size * 2)
        lex.forEachIndexed { idx, t ->
            lexRank[t.first.id] = idx
            lexScore[t.first.id] = t.first.score
            lexStrong[t.first.id] = t.second
        }
        val vecRank = HashMap<String, Int>(vectorRanked.size * 2)
        val vecSim = HashMap<String, Double>(vectorRanked.size * 2)
        vectorRanked.forEachIndexed { idx, p ->
            vecRank[p.first] = idx
            vecSim[p.first] = p.second
        }

        val ids = LinkedHashSet<String>()
        lex.forEach { ids.add(it.first.id) }
        vectorRanked.forEach { p ->
            val s = byId[p.first]?.scope
            if (s != null && s in scopes) ids.add(p.first)
        }

        val queryStrong = qTokens.count { it.length >= 2 }
        val minStrong = if (queryStrong >= 2) 2 else 1
        val nowMs = System.currentTimeMillis()
        val out = mutableListOf<Pair<Hit, Double>>()
        for (id in ids) {
            val c = byId[id] ?: continue
            if (c.scope !in scopes) continue
            val ls = lexScore[id] ?: 0.0
            // BM25 分经 sigmoid 映射：1 分 → 0.14，5 分 → 0.45，10 分 → 0.62。
            // 弱分不会被归一化成满分，这是压住单字噪声的关键。
            val lexNorm = if (ls > 0) ls / (ls + 6.0) else 0.0
            val cos = vecSim[id] ?: 0.0
            val vecNorm = ((cos - 0.20) / 0.70).coerceIn(0.0, 1.0)
            val lr = lexRank[id]
            val vr = vecRank[id]
            val rrf = (if (lr != null) 1.0 / (60 + lr) else 0.0) +
                    (if (vr != null) 1.0 / (60 + vr) else 0.0)
            val strong = lexStrong[id] ?: 0
            val coverage = if (queryStrong > 0) strong.toDouble() / queryStrong else 0.0
            var score = 0.42 * lexNorm + 0.45 * vecNorm + 0.08 * coverage + 3.0 * rrf
            score *= when (c.scope) {
                SCOPE_MEMORY -> 1.08   // 用户明确记住的事实优先
                SCOPE_DOC -> 1.04
                else -> 1.0
            }
            score *= recencyWeight(c.updatedAt, nowMs)
            if (score <= 0.0) continue
            // 与词面检索同一套判定：query 里有实词时，纯单字凑分不算命中；
            // 但语义相似度足够高时放行 —— 这正是向量检索要解决的场景。
            if (qTokens.any { it.length >= 2 } && strong == 0 && vecNorm < 0.45) continue
            val src = when {
                ls > 0 && vecNorm > 0.35 -> SOURCE_HYBRID
                vecNorm > 0.35 -> SOURCE_VECTOR
                else -> SOURCE_LEXICAL
            }
            out.add(
                Hit(
                    id = c.id,
                    scope = c.scope,
                    title = c.title,
                    text = c.text,
                    snippet = snippet(c.text, qTokens),
                    score = score,
                    updatedAt = c.updatedAt,
                    source = src,
                    groupId = c.groupId
                ) to score
            )
        }
        if (out.isEmpty()) return emptyList()
        val sorted = out.sortedByDescending { it.second }
        val best = sorted.first().second
        val bestLexStrong = lexStrong[sorted.first().first.id] ?: 0
        // 绝对置信门槛：词面强命中够数，或语义相似度确实高，才认为「命中了」。
        // 否则返回空，让 kb_search 明确回「未命中」，而不是塞噪声给模型编答案。
        if (best < 0.22 && bestLexStrong < minStrong) return emptyList()
        val pool = sorted.take(30)
            .filter { it.second >= best * 0.55 }
            .map { it.first }
        return diversify(pool, pool.size)
    }

    // endregion

    fun stats(root: File): Stats {
        val chunks = allChunks(root)
        val vec = try { VectorIndex.stats(root) } catch (_: Exception) { null }
        return Stats(
            docs = readDocs(root).size,
            chunks = chunks.size,
            memory = chunks.count { it.scope == SCOPE_MEMORY },
            diary = chunks.count { it.scope == SCOPE_DIARY },
            kb = chunks.count { it.scope == SCOPE_DOC },
            vectors = vec?.size ?: 0,
            dims = vec?.dims ?: 0,
            mode = lastMode()
        )
    }

    // endregion

    // region 资料增删

    private fun docsFile(root: File): File = File(root, "$KB_DIR/$DOCS_FILE")

    fun readDocs(root: File): List<Doc> {
        val f = docsFile(root)
        if (!f.isFile) return emptyList()
        return try {
            val raw = f.readText(Charsets.UTF_8).trim()
            if (raw.isBlank()) return emptyList()
            val arr = if (raw.startsWith("[")) JSONArray(raw)
            else JSONObject(raw).optJSONArray("docs") ?: JSONArray()
            val out = mutableListOf<Doc>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val text = o.optString("text", "")
                if (text.isBlank()) continue
                val tags = mutableListOf<String>()
                o.optJSONArray("tags")?.let { ta ->
                    for (j in 0 until ta.length()) {
                        val t = ta.optString(j, "").trim()
                        if (t.isNotBlank()) tags.add(t)
                    }
                }
                out.add(
                    Doc(
                        id = o.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                        title = o.optString("title", "").trim().ifBlank { "未命名资料" },
                        text = text,
                        tags = tags,
                        createdAt = o.optLong("createdAt", f.lastModified()),
                        updatedAt = o.optLong("updatedAt", o.optLong("createdAt", f.lastModified())),
                        origin = o.optString("origin", ""),
                        groupId = o.optString("groupId", "").trim()
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveDocs(root: File, docs: List<Doc>) {
        val arr = JSONArray()
        docs.forEach {
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("title", it.title)
                put("text", it.text)
                put("createdAt", it.createdAt)
                put("updatedAt", it.updatedAt)
                put("origin", it.origin)
                put("groupId", it.groupId)
                put("tags", JSONArray().apply { it.tags.forEach { t -> put(t) } })
            })
        }
        JsonFile.atomicWrite(docsFile(root), JSONObject().apply { put("docs", arr) }.toString())
        // 写入自愈：先失效缓存，再回读校验。
        // 之前「atomicWrite 静默失败 / 被外部改写」要等下次检索才表现为资料凭空消失，
        // 现在当场报错，AI 与用户都能立刻看到，不会假装导入成功。
        invalidate()
        val reread = readDocs(root)
        val matches = reread.size == docs.size &&
                reread.zip(docs).all { (a, b) -> a.id == b.id && a.text == b.text && a.title == b.title }
        if (!matches) {
            error("资料写入校验失败（期望 ${docs.size} 份，实读 ${reread.size} 份），本次修改可能未生效")
        }
    }

    fun addDoc(
        root: File,
        title: String,
        text: String,
        tags: List<String> = emptyList(),
        origin: String = "",
        groupId: String = ""
    ): Doc {
        val body = text.trim()
        require(body.isNotBlank()) { "资料正文不能为空" }
        val doc = Doc(
            id = UUID.randomUUID().toString(),
            title = title.trim().take(120).ifBlank { "未命名资料" },
            text = body.take(MAX_DOC_CHARS),
            tags = tags.map { it.trim() }.filter { it.isNotBlank() }.take(20),
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            origin = origin,
            groupId = groupId.trim()
        )
        // 幂等：同标题 + 同正文重复导入不产生第二条，避免 AI 重试把知识库灌爆。
        return synchronized(lock) {
            val docs = readDocs(root).toMutableList()
            val duplicate = docs.firstOrNull { it.title == doc.title && it.text == doc.text }
            if (duplicate != null) {
                duplicate
            } else {
                docs.add(doc)
                saveDocs(root, docs)
                doc
            }
        }
    }

    /**
     * 原地更新一份资料。
     *
     * 为什么必须保留 id：向量索引按「块 id + 内容哈希」增量更新。
     * 删掉重加会换 id，整份资料的所有块都要重新 embed；原地改则只重算变化的块。
     *
     * @param title 空串表示不改；content 空串表示不改；tags 传 null 表示不改
     */
    fun updateDoc(
        root: File,
        id: String,
        title: String = "",
        content: String = "",
        tags: List<String>? = null
    ): Doc? = synchronized(lock) {
        val docs = readDocs(root).toMutableList()
        val idx = docs.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val old = docs[idx]
        val newText = content.trim().ifBlank { old.text }.take(MAX_DOC_CHARS)
        val updated = old.copy(
            title = title.trim().take(120).ifBlank { old.title },
            text = newText,
            tags = tags?.map { it.trim() }?.filter { it.isNotBlank() }?.take(20) ?: old.tags,
            updatedAt = System.currentTimeMillis()
        )
        docs[idx] = updated
        saveDocs(root, docs)
        updated
    }

    /** 导入本地纯文本资料。超 2MB 直接拒绝，避免把大日志拖进索引。 */
    fun addFile(
        root: File, rawPath: String, title: String = "",
        tags: List<String> = emptyList(), groupId: String = ""
    ): Doc {
        val expanded = if (rawPath.startsWith("~")) {
            File(System.getProperty("user.home") ?: "", rawPath.removePrefix("~").trimStart('/', '\\'))
        } else File(rawPath)
        if (!expanded.isFile) error("文件不存在：${expanded.absolutePath}")
        if (expanded.length() > MAX_FILE_BYTES) {
            error("文件过大（${expanded.length()} 字节），上限 $MAX_FILE_BYTES 字节。请先拆分或只导入关键片段。")
        }
        val text = try { expanded.readText(Charsets.UTF_8) } catch (e: Exception) {
            error("读取失败（可能不是 UTF-8 文本）：${e.message}")
        }
        return addDoc(
            root,
            title.ifBlank { expanded.name },
            text,
            tags,
            origin = expanded.absolutePath,
            groupId = groupId
        )
    }

    /** 按 id 精确删；id 匹配不到时按标题模糊删（keyword）。返回被删资料标题列表。 */
    fun removeDoc(root: File, id: String, keyword: String = ""): List<String> = synchronized(lock) {
        val docs = readDocs(root)
        val removed = docs.filter {
            (id.isNotBlank() && it.id == id) ||
                    (keyword.isNotBlank() && it.title.contains(keyword, ignoreCase = true))
        }
        if (removed.isEmpty()) return@synchronized emptyList()
        val removedIds = removed.map { it.id }.toSet()
        saveDocs(root, docs.filterNot { it.id in removedIds })
        return@synchronized removed.map { it.title }
    }

    /**
     * 批量替换全部资料（供知识库语义整合使用：合并/重写后一次性写回）。
     * 复用 [saveDocs] 的原子写 + 回读校验，避免整合绕过既有的写入自愈。
     * @return 写入是否成功；抛错由调用方兜底。
     */
    fun replaceDocs(root: File, docs: List<Doc>): Boolean = synchronized(lock) {
        saveDocs(root, docs)
        true
    }

    /**
     * 把一份资料归入指定分组（groupId 空=全局）。供分组知识面板按条目勾选使用。
     */
    fun setDocGroup(root: File, id: String, groupId: String): Boolean = synchronized(lock) {
        val docs = readDocs(root).toMutableList()
        val idx = docs.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        docs[idx] = docs[idx].copy(groupId = groupId.trim(), updatedAt = System.currentTimeMillis())
        saveDocs(root, docs)
        true
    }


    // endregion
}
