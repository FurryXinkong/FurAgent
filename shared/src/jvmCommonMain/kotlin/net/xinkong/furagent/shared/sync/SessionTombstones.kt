package net.xinkong.furagent.shared.sync

import net.xinkong.furagent.shared.util.JsonFile
import net.xinkong.furagent.shared.util.TombstoneCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 会话删除墓碑表（跨端删除传播）。
 *
 * 背景：会话同步按「并集 + LWW」合并，没有删除语义。A 端删除会话 s1 后只删了本地
 * 文件，B 端仍持旧副本；下一次同步 collect 把 s1 打包，apply 发现 B→A 方向本地
 * 不存在就当「新增」写回，用户看到「删了又回来」。
 * 记忆已有 MemoryTombstones 解决同类问题，会话缺失对应机制。
 *
 * 方案：删除时把会话 id（文件名去 .json）写入独立的 session_deleted.json（id -> 时间），
 * 该文件随 sessions section 一起同步。apply 前合并两端墓碑，遇到墓碑中的会话即
 * 跳过写回并删除本地副本。墓碑只记 id 与时间，不带正文。
 *
 * 墓碑表独立成文件，不侵入会话 JSON 契约（updatedAt/字段演进/备份格式都不变）。
 */
object SessionTombstones {
    const val FILE_NAME = "session_deleted.json"
    const val KEY_ID = TombstoneCodec.KEY_ID
    const val KEY_DELETED_AT = TombstoneCodec.KEY_DELETED_AT

    fun file(root: File): File = File(root, FILE_NAME)

    data class Entry(val id: String, val deletedAt: Long)

    fun parse(text: String): List<Entry> = TombstoneCodec.parse(text, ::Entry)
    fun read(root: File): List<Entry> = TombstoneCodec.read(root, FILE_NAME, ::Entry)
    /** 按 id 去重取最大删除时间、按 id 排序，保证两端收敛到相同字节。 */
    fun serialize(entries: List<Entry>): String =
        TombstoneCodec.serialize(entries, { it.id }, { it.deletedAt })
    fun write(root: File, entries: List<Entry>): Boolean =
        TombstoneCodec.write(root, FILE_NAME, entries, { it.id }, { it.deletedAt })
    /** 标记删除：同 id 保留较新的删除时间。 */
    fun mark(root: File, ids: Collection<String>, now: Long = System.currentTimeMillis()): List<Entry> =
        TombstoneCodec.mark(root, FILE_NAME, ids, now, ::Entry, { it.id }, { it.deletedAt })
    /** 合并两端墓碑表：并集 + 每 id 取较新删除时间。 */
    fun merge(local: List<Entry>, incoming: List<Entry>): List<Entry> =
        TombstoneCodec.merge(local, incoming, ::Entry, { it.id }, { it.deletedAt })
}
