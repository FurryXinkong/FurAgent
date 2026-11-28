package net.xinkong.furagent.shared.util

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 删除墓碑表的公共编解码与合并逻辑。
 *
 * 会话墓碑与记忆墓碑的「并集 + LWW + 稳定排序」语义必须完全一致，
 * 否则一端修了「删了又回来」的 bug、另一端没有，会造成跨端删除传播失效。
 * 具体 Entry 类型与文件名留给调用方注入，保持各模块公开契约不变。
 */
object TombstoneCodec {
    const val KEY_ID = "id"
    const val KEY_DELETED_AT = "deletedAt"

    fun <E> parse(text: String, create: (String, Long) -> E): List<E> = try {
        val t = text.trim()
        when {
            t.startsWith("[") -> {
                val a = JSONArray(t)
                (0 until a.length()).mapNotNull { i ->
                    val o = a.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString(KEY_ID, "")
                    if (id.isBlank()) null else create(id, o.optLong(KEY_DELETED_AT, 0L))
                }
            }
            t.startsWith("{") -> {
                val o = JSONObject(t)
                o.keys().asSequence().mapNotNull { k ->
                    runCatching { create(k, o.optLong(k, 0L)) }.getOrNull()
                }.toList()
            }
            else -> emptyList()
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun <E> serialize(
        entries: List<E>, idOf: (E) -> String, timeOf: (E) -> Long
    ): String {
        val byId = LinkedHashMap<String, Long>()
        entries.forEach {
            val id = idOf(it)
            if (id.isNotBlank()) byId[id] = maxOf(byId[id] ?: 0L, timeOf(it))
        }
        val arr = JSONArray()
        byId.entries.sortedBy { it.key }.forEach {
            arr.put(JSONObject().put(KEY_ID, it.key).put(KEY_DELETED_AT, it.value))
        }
        return arr.toString()
    }

    fun <E> read(root: File, fileName: String, create: (String, Long) -> E): List<E> = try {
        val f = File(root, fileName)
        if (f.isFile) parse(f.readText(Charsets.UTF_8), create) else emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    fun <E> write(
        root: File, fileName: String, entries: List<E>,
        idOf: (E) -> String, timeOf: (E) -> Long
    ): Boolean = try {
        JsonFile.atomicWrite(File(root, fileName), serialize(entries, idOf, timeOf))
        true
    } catch (_: Exception) {
        false
    }

    fun <E> mark(
        root: File, fileName: String, ids: Collection<String>, now: Long,
        create: (String, Long) -> E, idOf: (E) -> String, timeOf: (E) -> Long
    ): List<E> {
        val cur = LinkedHashMap<String, Long>()
        read(root, fileName, create).forEach { cur[idOf(it)] = timeOf(it) }
        ids.filter { it.isNotBlank() }.forEach { cur[it] = maxOf(cur[it] ?: 0L, now) }
        val out = cur.map { create(it.key, it.value) }
        write(root, fileName, out, idOf, timeOf)
        return out
    }

    fun <E> merge(
        local: List<E>, incoming: List<E>,
        create: (String, Long) -> E, idOf: (E) -> String, timeOf: (E) -> Long
    ): List<E> = parse(serialize(local + incoming, idOf, timeOf), create)
}
