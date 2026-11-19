package net.xinkong.furagent.shared.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置数据合并原语（从 ConfigBundle 提取，供同步复用）。
 *
 * 语义保持一致：按 id（退而用 name）去重，createdAt/updatedAt 较新者胜，
 * 本地独有的一律保留；没有时间戳的配置（mcp.json）只补缺失、不覆盖。
 */
object ConfigMerge {

    fun json(local: String, incoming: String): String {
        val localArr = extractArray(local) ?: return local
        val inArr = extractArray(incoming) ?: return local
        val map = LinkedHashMap<String, JSONObject>()
        fun feed(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").ifBlank { o.optString("name", "") }
                    .ifBlank { "idx_$i" }
                val ts = maxOf(o.optLong("createdAt", 0L), o.optLong("updatedAt", 0L))
                val prev = map[id]
                if (prev == null) {
                    map[id] = o
                } else {
                    val prevTs = maxOf(prev.optLong("createdAt", 0L), prev.optLong("updatedAt", 0L))
                    if ((ts > 0L || prevTs > 0L) && ts > prevTs) map[id] = o
                }
            }
        }
        feed(localArr.second)
        feed(inArr.second)
        // 关键：按 id 确定性排序输出。
        // 旧实现用 LinkedHashMap 的插入顺序（本地条目在前、对端在后），
        // 导致两端合并同一组数据却得到不同的 JSON 字节 → 每轮同步都判为"有更新"、
        // 反复写盘 → 时间戳变化 → 下一轮又不同，形成每 15 秒一次的空转。
        // 排序后两端收敛到完全相同的字节，第二轮即跳过。
        val merged = JSONArray()
        map.keys.sorted().forEach { merged.put(map[it]) }
        val key = localArr.first
        return if (key != null) {
            val base = try { JSONObject(local) } catch (_: Exception) { JSONObject() }
            base.put(key, merged).toString()
        } else merged.toString()
    }

    private fun extractArray(text: String): Pair<String?, JSONArray>? = try {
        val t = text.trim()
        if (t.startsWith("[")) {
            null to JSONArray(t)
        } else {
            val o = JSONObject(t)
            var found: Pair<String, JSONArray>? = null
            for (k in o.keys()) {
                val a = o.optJSONArray(k)
                if (a != null) { found = k to a; break }
            }
            found
        }
    } catch (_: Exception) {
        null
    }

    fun diary(local: String, incoming: String): String {
        fun sections(t: String): List<String> =
            t.split(Regex("(?m)^(?=## )"))
                .filter { it.trimStart().startsWith("## ") }
                .map { it.trim() }
        val merged = (sections(local) + sections(incoming)).distinct()
        // 按 section 标题确定性排序：两端合并同一组日记收敛到相同字节，避免同步空转。
        val sorted = merged.sortedBy { it.lineSequence().firstOrNull().orEmpty() }
        val result = sorted.joinToString("\n\n")
        return if (result == local.trim()) local else result + "\n"
    }
}
