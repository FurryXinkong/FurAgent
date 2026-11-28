package net.xinkong.furagent.shared.knowledge

import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.*
import kotlin.math.sqrt

/**
 * 向量索引：把知识库检索块缓存成向量，支持余弦检索。
 *
 * 为什么持久化而不是每次重算：
 *   embedding 是按量计费 / 有速率限制的接口。一次对话可能触发多轮检索，
 *   如果每轮都把几十个块重新 embed 一遍，既慢又烧钱。这里按
 *   「块 id + 内容哈希」增量更新：只有新增或内容变化的块才发请求。
 *
 * 为什么向量用 Base64 存二进制而不是 JSON 数组：
 *   1536 维 float 用 JSON 数字数组大约 2 万字符，Base64 只要 8 千字符，
 *   解析也快一个量级。索引文件动辄几 MB，这个差别很实际。
 *
 * 与 [KnowledgeIndex] 的关系：这里只管「向量怎么存、怎么算相似度」，
 * 融合排序（RRF）与最终门槛在 KnowledgeIndex.searchHybrid 里做。
 */
object VectorIndex {

    private const val DIR = "kb"
    private const val NAME = "vectors.json"
    private const val VERSION = 1
    /** 单次 sync 最多请求多少条文本，避免一次网络请求过大。 */
    private const val SYNC_BATCH = 64
    /** 索引条数上限：超过后放弃新增，避免异常数据把文件撑爆。 */
    private const val MAX_ITEMS = 20_000

    data class Item(val id: String, val hash: Int, val vec: FloatArray)

    data class Store(
        val model: String = "",
        val dims: Int = 0,
        val items: Map<String, Item> = emptyMap()
    ) {
        val size: Int get() = items.size
    }

    private data class CacheKey(val root: String, val model: String, val stamp: Long)
    private var cache: Store? = null
    private var cacheKey: CacheKey? = null

    fun file(root: File): File = File(root, "$DIR/$NAME")

    /** 配置变更 / 手动重建时调用：丢掉内存缓存，下次检索重新读盘。 */
    fun invalidate(root: File) {
        synchronized(this) {
            cache = null
            cacheKey = null
        }
    }

    /** 清空并删除索引文件（换模型、维度冲突时用）。 */
    fun clear(root: File) {
        synchronized(this) {
            cache = null
            cacheKey = null
            val f = file(root)
            if (f.isFile) f.delete()
        }
    }

    fun stats(root: File): Store = load(root)

    private fun load(root: File): Store {
        val f = file(root)
        val stamp = if (f.isFile) f.lastModified() else 0L
        val key = CacheKey(root.absolutePath, "", stamp)
        synchronized(this) {
            val c = cache
            val k = cacheKey
            if (c != null && k != null && k.root == key.root && k.stamp == stamp) return c
        }
        val store = if (!f.isFile) Store() else try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            if (o.optInt("version", 0) != VERSION) {
                Store()
            } else {
                val arr = o.optJSONArray("items") ?: JSONArray()
                val map = HashMap<String, Item>(arr.length() * 2)
                for (i in 0 until arr.length()) {
                    val it = arr.optJSONObject(i) ?: continue
                    val id = it.optString("id", "")
                    val b64 = it.optString("v", "")
                    if (id.isBlank() || b64.isBlank()) continue
                    val vec = try { decode(b64) } catch (_: Exception) { continue }
                    if (vec.isEmpty()) continue
                    map[id] = Item(id, it.optInt("h", 0), vec)
                }
                Store(o.optString("model", ""), o.optInt("dims", 0), map)
            }
        } catch (_: Exception) {
            Store()
        }
        synchronized(this) {
            cache = store
            cacheKey = key.copy(model = store.model)
        }
        return store
    }

    private fun save(root: File, store: Store) {
        val arr = JSONArray()
        store.items.values.forEach {
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("h", it.hash)
                put("v", encode(it.vec))
            })
        }
        val json = JSONObject().apply {
            put("version", VERSION)
            put("model", store.model)
            put("dims", store.dims)
            put("items", arr)
        }
        JsonFile.atomicWrite(file(root), json.toString())
        synchronized(this) {
            cache = store
            cacheKey = CacheKey(root.absolutePath, store.model, file(root).lastModified())
        }
    }

    /**
     * 让索引与当前检索块对齐：补齐新增 / 变更的块，剔除已删除的块。
     *
     * @return 可用索引；embedding 不可用或请求失败时返回 null（调用方退回 BM25）。
     */
    suspend fun sync(
        root: File,
        cfg: EmbeddingConfig,
        chunks: List<KnowledgeIndex.Chunk>
    ): Store? {
        val clean = cfg.sanitized()
        if (!clean.usable) return null
        if (chunks.isEmpty()) return Store(clean.model, clean.dims, emptyMap())

        var store = load(root)
        // 换模型后旧向量完全不可比，直接重建。
        if (store.model.isNotBlank() && store.model != clean.model) {
            store = Store()
            clear(root)
        }

        val wanted = LinkedHashMap<String, Pair<Int, String>>(chunks.size * 2)
        for ((id, _, title, text) in chunks) {
            val body = (title + "\n" + text)
            wanted[id] = body.hashCode() to body
        }
        // 剔除源数据已消失的块（资料被删、日记被改短）
        val pruned = store.items.filterKeys { it in wanted }
        val missing = wanted.entries.filter { (id, hp) -> pruned[id]?.hash != hp.first }

        var items = pruned.toMutableMap()
        if (missing.isNotEmpty() && items.size < MAX_ITEMS) {
            val todo = missing.take(MAX_ITEMS - items.size)
            var dims = store.dims
            var i = 0
            while (i < todo.size) {
                val slice = todo.subList(i, (i + SYNC_BATCH).coerceAtMost(todo.size))
                val r = EmbeddingClient.embed(clean, slice.map { it.value.second }) ?: return null
                if (dims > 0 && r.dims != dims) {
                    // 同一模型返回不同维度说明端点换了底层模型，整库作废重建
                    items = mutableMapOf()
                    clear(root)
                    dims = r.dims
                } else if (dims == 0) {
                    dims = r.dims
                }
                slice.forEachIndexed { k, e ->
                    val v = r.vectors.getOrNull(k) ?: return null
                    items[e.key] = Item(e.key, e.value.first, v)
                }
                i += SYNC_BATCH
            }
            store = Store(clean.model, dims, items)
            save(root, store)
            return store
        }

        if (items.size != store.items.size) {
            store = store.copy(items = items)
            save(root, store)
        }
        return store
    }

    /**
     * 余弦检索。
     *
     * @param allowed 限定可命中的块 id；null 表示不限。
     */
    fun cosineSearch(
        store: Store,
        queryVec: FloatArray,
        allowed: Set<String>? = null,
        topK: Int = 20
    ): List<Pair<String, Double>> {
        if (store.items.isEmpty() || queryVec.isEmpty()) return emptyList()
        val qn = normalize(queryVec)
        val out = ArrayList<Pair<String, Double>>(store.items.size)
        for ((id, item) in store.items) {
            if (allowed != null && id !in allowed) continue
            if (item.vec.size != queryVec.size) continue
            out.add(id to dot(qn, normalize(item.vec)))
        }
        out.sortByDescending { it.second }
        return out.take(topK.coerceAtLeast(1))
    }

    // region 向量运算

    private fun normalize(v: FloatArray): FloatArray {
        var s = 0.0
        for (x in v) s += x.toDouble() * x
        val n = sqrt(s)
        if (n < 1e-9) return v
        val out = FloatArray(v.size)
        for (i in v.indices) out[i] = (v[i] / n).toFloat()
        return out
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var s = 0.0
        for (i in a.indices) s += a[i].toDouble() * b[i]
        return s
    }

    private fun encode(v: FloatArray): String {
        val buf = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (x in v) buf.putFloat(x)
        return Base64.getEncoder().encodeToString(buf.array())
    }

    private fun decode(s: String): FloatArray {
        val bytes = Base64.getDecoder().decode(s)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(bytes.size / 4)
        for (i in out.indices) out[i] = buf.float
        return out
    }

    // endregion
}
