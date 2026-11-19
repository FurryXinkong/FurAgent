package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 原始记忆的数据访问层（工程包 A · 数据访问收敛）。
 *
 * 职责严格限定为**数据**：读、写、删 memory.json。
 * 不做过滤（Policy）、不做状态判定（Governance）、不做检索（Search）、不做 prompt 组装（Assembly）。
 * 评审红线：「不能让 Repository 同时负责过滤、评分、生命周期治理和 Prompt 生成」。
 *
 * 为什么需要它：审计发现生产代码里有 8 处各自
 * `JSONArray(File(root, "memory.json").readText())` + 手写字段解析。
 * 同一份 memory.json 有 8 种解释，新增字段要改 8 处，漏一处就出不一致。
 * 本对象把「怎么解析、怎么序列化、怎么原子写」收敛成一处，
 * 双端 MemoryStore 仍保留各自的缓存 / 锁 / 平台路径（平台 I/O 不合并）。
 *
 * 两种视图：
 * - [readAll] → 结构化 [MemoryRecord]，供检索 / 画像 / 摘要等只读消费方；
 * - [readRaw] → 保留原始 JSONObject，供治理层「只改该改的字段」回写，不吞未知字段。
 */
object MemoryRepository {

    const val FILE_NAME = "memory.json"

    fun file(root: File): File = File(root, FILE_NAME)

    // ---------------- 结构化视图 ----------------

    /** 解析整份 memory.json。文件不存在或损坏返回空列表（损坏文件由调用方决定是否备份）。 */
    fun readAll(root: File, emptyIdPrefix: String = "idx"): List<MemoryRecord> {
        val f = file(root)
        if (!f.isFile) return emptyList()
        val text = tryRead(f) ?: return emptyList()
        return runCatching { parse(text, emptyIdPrefix) }.getOrDefault(emptyList())
    }

    /**
     * @param emptyIdPrefix 空 id 的兜底前缀。不同消费方历史口径不同：
     *   KnowledgeIndex 用 `m$i`，治理层用 `idx$i`。统一解析、保留各方的 id 契约。
     * @param emptyIdFactory 空 id 的自定义生成（如平台层需要 UUID）；优先于 [emptyIdPrefix]。
     */
    fun parse(
        arr: JSONArray,
        emptyIdPrefix: String = "idx",
        emptyIdFactory: ((index: Int) -> String)? = null,
    ): List<MemoryRecord> {
        val out = mutableListOf<MemoryRecord>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            runCatching { MemoryRecord.fromJson(o) }
                .onSuccess { rec ->
                    if (rec.content.isBlank()) return@onSuccess
                    val fixedId = when {
                        rec.id.isNotBlank() -> rec.id
                        emptyIdFactory != null -> emptyIdFactory(i)
                        else -> "$emptyIdPrefix$i"
                    }
                    out += rec.copy(id = fixedId)
                }
                .onFailure { /* 单条损坏跳过，不影响其余记忆——与既有 MemoryStore 行为一致 */ }
        }
        return out.sortedBy { it.createdAt }
    }

    /** 从文本解析，支持自定义空 id 生成。 */
    fun parse(
        text: String,
        emptyIdPrefix: String = "idx",
        emptyIdFactory: ((index: Int) -> String)? = null,
    ): List<MemoryRecord> = parse(JSONArray(text), emptyIdPrefix, emptyIdFactory)

    /** 序列化为 JSON 文本（只写契约字段）。用于新建 / 恢复，不用于治理回写。 */
    fun serialize(records: List<MemoryRecord>): String =
        JSONArray().apply { records.forEach { put(MemoryRecord.toJson(it)) } }.toString()

    /**
     * 原子写入结构化记录。返回是否成功。
     * 平台 MemoryStore 若持有缓存 / 锁，应在自己的锁内调用本方法并自行同步缓存。
     */
    fun writeAll(root: File, records: List<MemoryRecord>): Boolean = writeRawText(file(root), serialize(records))

    // ---------------- 原始视图（治理用） ----------------

    /** 保留未知字段的原始条目。治理操作必须走这里，否则会吞掉前端自定义字段。 */
    data class RawEntry(
        val obj: JSONObject,
        val id: String,
        val content: String,
        val createdAt: Long,
    ) {
        /** 按契约字段读回一条 MemoryRecord（不改变原 obj）。 */
        fun toRecord(): MemoryRecord = MemoryRecord.fromJson(obj)
    }

    /**
     * 读取原始视图。返回 null 表示文件不存在或整体损坏。
     * 与 MemoryHub.readRaw 语义一致：content 为空的条目跳过。
     */
    fun readRaw(root: File): List<RawEntry>? {
        val f = file(root)
        if (!f.isFile) return null
        val text = tryRead(f) ?: return null
        return runCatching { parseRaw(text) }.getOrNull()
    }

    fun parseRaw(text: String): List<RawEntry>? = runCatching {
        val arr = JSONArray(text)
        val out = mutableListOf<RawEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val content = o.optString(MemoryFormat.FIELD_CONTENT, "").trim()
            if (content.isBlank()) continue
            out += RawEntry(
                obj = o,
                id = o.optString(MemoryFormat.FIELD_ID, "").ifBlank { "idx$i" },
                content = content,
                createdAt = o.optLong(MemoryFormat.FIELD_CREATED_AT, 0L),
            )
        }
        out
    }.getOrNull()

    /** 原样写回 raw 条目（保留未知字段）。治理「只改该改的字段」后调用。 */
    fun writeRaw(root: File, entries: List<RawEntry>): Boolean =
        writeRawFile(file(root), entries)

    /**
     * 写回到指定的 memory.json 文件。
     * 与 [writeRaw] 的区别：本方法直接收文件对象，避免调用方传入 root 时被二次拼路径。
     */
    fun writeRawFile(f: File, entries: List<RawEntry>): Boolean {
        val arr = JSONArray().apply { entries.forEach { put(it.obj) } }
        return writeRawText(f, arr.toString())
    }

    /** 文件是否存在。供 ConfigBootstrap 等启动检查用，避免各处硬编码路径。 */
    fun exists(root: File): Boolean = file(root).isFile

    // ---------------- 内部 ----------------

    private fun tryRead(f: File): String? = runCatching { f.readText(Charsets.UTF_8) }.getOrNull()

    private fun writeRawText(f: File, text: String): Boolean = runCatching {
        JsonFile.atomicWrite(f, text)
        true
    }.getOrDefault(false)
}
