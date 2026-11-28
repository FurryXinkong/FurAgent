package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.util.JsonFile
import net.xinkong.furagent.shared.util.TombstoneCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 记忆删除墓碑表（跨端删除传播）。
 *
 * 背景：[ConfigMerge.json] 按 id 做并集合并，没有删除语义。A 端删掉 m1 后，
 * B 端旧的 memory.json 仍含 m1，下一次同步并集把它加回来——用户看到「删了又回来」。
 * 根因不是文件 mtime，而是并集合并天然无法表达「这条曾经存在、现在没有了」。
 *
 * 方案：删除时把 id 写入独立的 memory_deleted.json（id -> 删除时间），
 * 该表随 memory section 一起同步；同步应用时先用墓碑表过滤 memory.json，
 * 再做并集合并。墓碑只记 id 与时间戳，不记正文，避免把已删内容继续带在同步包里。
 *
 * 设计取舍：墓碑表独立成文件而非塞进 MemoryRecord，是为了不侵入阶段 1 建立的
 * 数据契约（ALL_FIELDS / 版本演进 / 备份字段对齐），也不影响画像、摘要、检索
 * 等只读消费方对 memory.json 的既有解释。
 */
object MemoryTombstones {
    const val FILE_NAME = "memory_deleted.json"
    const val KEY_ID = TombstoneCodec.KEY_ID
    const val KEY_DELETED_AT = TombstoneCodec.KEY_DELETED_AT

    fun file(root: File): File = File(root, FILE_NAME)

    data class Entry(val id: String, val deletedAt: Long)

    /** 兼容两种写法：数组 [{"id":..,"deletedAt":..}] 与对象 {"id":deletedAt}。 */
    fun parse(text: String): List<Entry> = TombstoneCodec.parse(text, ::Entry)
    fun read(root: File): List<Entry> = TombstoneCodec.read(root, FILE_NAME, ::Entry)
    /** 按 id 去重取最大删除时间、按 id 排序，保证两端收敛到相同字节。 */
    fun serialize(entries: List<Entry>): String =
        TombstoneCodec.serialize(entries, { it.id }, { it.deletedAt })
    fun write(root: File, entries: List<Entry>): Boolean =
        TombstoneCodec.write(root, FILE_NAME, entries, { it.id }, { it.deletedAt })
    /** 标记删除：同 id 保留较新的删除时间，避免旧墓碑覆盖新墓碑。 */
    fun mark(root: File, ids: Collection<String>, now: Long = System.currentTimeMillis()): List<Entry> =
        TombstoneCodec.mark(root, FILE_NAME, ids, now, ::Entry, { it.id }, { it.deletedAt })

    /** 备份恢复时撤销墓碑：用户显式恢复的 id 必须重新可见。 */
    fun unmark(root: File, ids: Collection<String>): List<Entry> {
        val drop = ids.toHashSet()
        val out = read(root).filterNot { it.id in drop }
        write(root, out)
        return out
    }

    /** 合并两端墓碑表：并集 + 每 id 取较新删除时间。 */
    fun merge(local: List<Entry>, incoming: List<Entry>): List<Entry> =
        TombstoneCodec.merge(local, incoming, ::Entry, { it.id }, { it.deletedAt })

    /** 从 memory.json 文本中剔除墓碑 id，保留原容器形态（数组或对象包裹数组）。 */
    fun filterMemoryJson(text: String, deletedIds: Set<String>): String {
        if (deletedIds.isEmpty()) return text
        return try {
            val t = text.trim()
            if (t.startsWith("[")) {
                val arr = JSONArray(t)
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString(MemoryFormat.FIELD_ID, "") !in deletedIds) out.put(o)
                }
                out.toString()
            } else {
                val root = JSONObject(t)
                for (k in root.keys()) {
                    val arr = root.optJSONArray(k) ?: continue
                    val out = JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString(MemoryFormat.FIELD_ID, "") !in deletedIds) out.put(o)
                    }
                    root.put(k, out)
                }
                root.toString()
            }
        } catch (_: Exception) {
            text
        }
    }
}
