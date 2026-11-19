package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 记忆验证语义（R3）。
 *
 * 核心问题：「记住一件事」不等于「这件事永远正确」。脚本曾经可用、MCP 曾经连通、
 * 配置曾经有效——它们都有时间属性。若一直把过去的事实当现在的事实，
 * 就会出现「记忆越多、错误知识越多」。
 *
 * 设计原则（评审明确）：
 * - 验证失败 **不等于删除** 原始记忆；
 * - 必须区分：当前不可用 / 尚未验证 / 已被替代 / 历史上曾经可用；
 * - 本对象作为**附加元数据**按 memory id 关联，不修改 MemoryRecord 数据契约，
 *   不碰 enabled（用户许可）——避免与 Governance 语义冲突；
 * - 独立文件 verification.json，与 memory.json 解耦，损坏不影响原始记忆。
 */
object MemoryVerification {

    const val FILE_NAME = "verification.json"
    const val FIELD_ID = "memoryId"
    const val FIELD_LAST_VERIFIED_AT = "lastVerifiedAt"
    const val FIELD_STATUS = "status"
    const val FIELD_EVIDENCE = "evidenceRef"

    /** 验证状态。注意没有 removed/deleted——验证从不删除记忆。 */
    enum class Status {
        /** 从未验证（默认，存量记忆的初始状态）。 */
        UNVERIFIED,
        /** 最近一次验证通过，当前可用。 */
        VERIFIED,
        /** 最近一次验证失败——当前条件下不可用，但记忆保留。 */
        FAILED,
        /** 已被新事实替代——配合 supersededBy 使用。 */
        SUPERSEDED,
        /** 历史上曾验证可用，但时间久远需复核。 */
        STALE,
    }

    data class Record(
        val memoryId: String,
        val lastVerifiedAt: Long = 0L,
        val status: Status = Status.UNVERIFIED,
        val evidenceRef: String = "",
    ) {
        companion object {
            fun fromJson(o: JSONObject) = Record(
                memoryId = o.optString(FIELD_ID, ""),
                lastVerifiedAt = o.optLong(FIELD_LAST_VERIFIED_AT, 0L),
                status = runCatching { Status.valueOf(o.optString(FIELD_STATUS, "UNVERIFIED")) }
                    .getOrDefault(Status.UNVERIFIED),
                evidenceRef = o.optString(FIELD_EVIDENCE, ""),
            )
        }
        fun toJson() = JSONObject().apply {
            put(FIELD_ID, memoryId)
            put(FIELD_LAST_VERIFIED_AT, lastVerifiedAt)
            put(FIELD_STATUS, status.name)
            if (evidenceRef.isNotBlank()) put(FIELD_EVIDENCE, evidenceRef)
        }
    }

    fun file(root: File): File = File(root, FILE_NAME)

    fun read(root: File): Map<String, Record> {
        val f = file(root)
        if (!f.isFile) return emptyMap()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { Record.fromJson(it) }?.takeIf { it.memoryId.isNotBlank() }
            }.associateBy { it.memoryId }
        }.getOrDefault(emptyMap())
    }

    fun write(root: File, records: Map<String, Record>): Boolean = runCatching {
        val arr = JSONArray().apply { records.values.forEach { put(it.toJson()) } }
        JsonFile.atomicWrite(file(root), arr.toString())
        true
    }.getOrDefault(false)

    /**
     * 记录一次验证结果。验证失败只改状态、不删记忆、不碰 enabled。
     */
    fun verify(
        root: File,
        memoryId: String,
        ok: Boolean,
        evidenceRef: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val all = read(root).toMutableMap()
        val prev = all[memoryId]
        all[memoryId] = Record(
            memoryId = memoryId,
            lastVerifiedAt = now,
            status = if (ok) Status.VERIFIED else Status.FAILED,
            evidenceRef = evidenceRef.ifBlank { prev?.evidenceRef ?: "" },
        )
        return write(root, all)
    }

    /** 标记为已被替代（配合 lifecycle=superseded / supersededBy）。 */
    fun markSuperseded(root: File, memoryId: String, evidenceRef: String): Boolean {
        val all = read(root).toMutableMap()
        val prev = all[memoryId]
        all[memoryId] = Record(
            memoryId = memoryId,
            lastVerifiedAt = prev?.lastVerifiedAt ?: 0L,
            status = Status.SUPERSEDED,
            evidenceRef = evidenceRef.ifBlank { prev?.evidenceRef ?: "" },
        )
        return write(root, all)
    }

    /**
     * 一条记忆是否应作为「当前事实」注入。
     * FAILED / SUPERSEDED 不注入；UNVERIFIED / STALE / VERIFIED 可注入
     * （未验证不等于不可用——存量记忆不能因为缺字段就消失）。
     */
    fun isCurrentFact(rec: Record?): Boolean = when (rec?.status) {
        null, Status.UNVERIFIED, Status.VERIFIED, Status.STALE -> true
        Status.FAILED, Status.SUPERSEDED -> false
    }
}
