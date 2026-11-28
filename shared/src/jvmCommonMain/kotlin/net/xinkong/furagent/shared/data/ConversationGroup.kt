package net.xinkong.furagent.shared.data

import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 会话分组（作用域边界）。
 *
 * 一个分组是一个隔离的上下文空间：归属本组的会话、记忆、资料只在本组内可见，
 * 不泄漏到其他分组。全局内容（groupId 为空串）在所有分组可见，作为跨组共享通道。
 *
 * 设计红线：
 * - 本类只描述「分组是什么」与 groups.json 的读写，不做任何注入/检索/判定；
 * - 分组删除不级联删除记忆/资料（避免误删），只把归属它们的条目降级为全局，
 *   由调用方决定是否进一步清理——语义由上层掌控。
 */
data class ConversationGroup(
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
) {
    companion object {
        /** 未分组/全局作用域的 groupId。所有分组可见。 */
        const val GLOBAL = ""
        const val FILE_NAME = "groups.json"
    }
}

/**
 * 分组列表的持久化：dataDir/groups.json。
 *
 * 与 MemoryRepository 同范式：org.json + 原子写 + 单条容错，
 * 坏数据跳过而不丢整个列表。无进程内缓存（分组数量少，读取开销可忽略），
 * 避免引入又一套需要失效的缓存状态。
 */
object GroupStore {
    fun file(root: File): File = File(root, ConversationGroup.FILE_NAME)

    fun readAll(root: File): List<ConversationGroup> {
        val f = file(root)
        if (!f.isFile) return emptyList()
        return try {
            val raw = f.readText(Charsets.UTF_8).trim()
            if (raw.isBlank()) return emptyList()
            val arr = if (raw.startsWith("[")) JSONArray(raw)
            else JSONObject(raw).optJSONArray("groups") ?: JSONArray()
            val out = mutableListOf<ConversationGroup>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                val name = o.optString("name", "").trim()
                if (name.isBlank()) continue
                val created = o.optLong("createdAt", System.currentTimeMillis())
                out += ConversationGroup(
                    id = id,
                    name = name,
                    createdAt = created,
                    updatedAt = o.optLong("updatedAt", created),
                )
            }
            out.sortedByDescending { it.updatedAt }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun writeAll(root: File, groups: List<ConversationGroup>) {
        val arr = JSONArray()
        groups.forEach { g ->
            arr.put(JSONObject().apply {
                put("id", g.id)
                put("name", g.name)
                put("createdAt", g.createdAt)
                put("updatedAt", g.updatedAt)
            })
        }
        JsonFile.atomicWrite(file(root), JSONObject().apply { put("groups", arr) }.toString())
    }

    fun find(root: File, id: String): ConversationGroup? =
        readAll(root).firstOrNull { it.id == id }

    fun upsert(root: File, group: ConversationGroup): List<ConversationGroup> {
        val groups = readAll(root).toMutableList()
        val idx = groups.indexOfFirst { it.id == group.id }
        if (idx >= 0) groups[idx] = group else groups += group
        writeAll(root, groups)
        return groups
    }

    fun remove(root: File, id: String): List<ConversationGroup> {
        val groups = readAll(root).filterNot { it.id == id }
        writeAll(root, groups)
        return groups
    }

    /**
     * 解散分组：把归属该组的记忆与资料降级为全局可见（groupId 清空），内容本身不删除。
     * 会话归属由调用方用 SessionStore.setGroup 逐个清空（平台层 I/O 不在此处）。
     * 这样组删除后，原本组私有的内容不会变成「谁都看不见」的孤儿。
     */
    fun dissolve(root: File, groupId: String) {
        if (groupId.isBlank()) return
        runCatching {
            val repo = net.xinkong.furagent.shared.memory.MemoryRepository
            val mems = repo.readAll(root).map { m ->
                if (m.groupId == groupId) m.copy(groupId = "") else m
            }
            repo.writeAll(root, mems)
        }
        runCatching {
            val ki = net.xinkong.furagent.shared.knowledge.KnowledgeIndex
            val docs = ki.readDocs(root).map { d ->
                if (d.groupId == groupId) d.copy(groupId = "") else d
            }
            ki.replaceDocs(root, docs)
        }
    }
}
