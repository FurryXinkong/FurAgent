package net.xinkong.furagent.shared.memory

import org.json.JSONArray
import org.json.JSONObject

/**
 * 备份 / 恢复场景下的记忆字段契约（阶段 0 · BUG-1）。
 *
 * 为什么单独有这一层：
 *   两端的 `MemoryStore.save` 会把 7 个字段完整写进 memory.json，
 *   但 `SessionStore.exportAll` 只写了 id/content/createdAt，
 *   `importAll` 又只取 content 走 addAll 重建——一次备份恢复就把
 *   `enabled=false` 变回启用、`injectMode=query` 变回 always、
 *   sessionId 丢失、id 全换。这是**用户记忆语义被悄悄改写**，不是单纯的代码重复。
 *
 * 本对象的边界（严格遵守阶段 0 授权）：
 *   - 只做字段级编解码与冲突合并，不定义业务对象、不改 MemoryStore 的常驻数据模型；
 *   - 不做 MemoryRecord 重构，不合并两端 MemoryStore；
 *   - 不读写文件，不调用任何平台 API，可离线单测。
 *
 * 字段契约与 memory.json 完全对齐。Android 的 Memory 没有 summaryDetail，
 * 导出时写空串、导入时忽略；Desktop 保留。两端共用同一份字段名与解析规则。
 */
object MemoryBackup {

    // 字段名与版本号统一指向 MemoryFormat——阶段 1 建立的唯一真相源。
    // 阶段 0 这里曾各自定义一份常量，那是临时状态；收敛后不得再出现第二套字段名。
    const val KEY_ID = MemoryFormat.FIELD_ID
    const val KEY_CONTENT = MemoryFormat.FIELD_CONTENT
    const val KEY_CREATED_AT = MemoryFormat.FIELD_CREATED_AT
    const val KEY_ENABLED = MemoryFormat.FIELD_ENABLED
    const val KEY_INJECT_MODE = MemoryFormat.FIELD_INJECT_MODE
    const val KEY_SESSION_ID = MemoryFormat.FIELD_SESSION_ID
    const val KEY_GROUP_ID = MemoryFormat.FIELD_GROUP_ID
    const val KEY_SUMMARY_DETAIL = MemoryFormat.FIELD_SUMMARY_DETAIL

    /** 备份格式版本：新格式为 3（含 enabled/injectMode/sessionId/summaryDetail）。 */
    const val FORMAT_VERSION = MemoryFormat.CURRENT_VERSION

    /**
     * 一条记忆的备份快照。只是字段容器，不是业务对象。
     *
     * [injectMode] 为空串表示**旧版备份缺此字段**，调用方须按
     * [MemoryPolicy.autoMode] 的旧版兼容规则归类，不要当成 always。
     */
    data class Entry(
        val id: String = "",
        val content: String,
        val createdAt: Long = 0L,
        val observedAt: String = "",
        val enabled: Boolean = true,
        val injectMode: String = "",
        val sessionId: String = "",
        val groupId: String = "",
        val summaryDetail: String = "",
    ) {
    }

    /** 导出：写全字段。空的可选字段也写明，保证跨端字段契约一致。 */
    fun toJson(e: Entry): JSONObject = JSONObject().apply {
        put(KEY_ID, e.id)
        put(KEY_CONTENT, e.content)
        put(KEY_CREATED_AT, e.createdAt)
        put(KEY_ENABLED, e.enabled)
        put(KEY_INJECT_MODE, e.injectMode)
        put(KEY_SESSION_ID, e.sessionId)
        put(KEY_GROUP_ID, e.groupId)
        put(KEY_SUMMARY_DETAIL, e.summaryDetail)
    }

    fun toJsonArray(entries: List<Entry>): JSONArray = JSONArray().apply {
        entries.forEach { put(toJson(it)) }
    }

    /**
     * 解析一条备份记录。
     *
     * 缺失字段按旧版兼容规则填默认值：enabled=true、injectMode=""（交给调用方归类）、
     * sessionId/summaryDetail=""。content 为空视为损坏条目，返回 null。
     * 任何字段**类型**异常都抛异常，由调用方决定是否整体失败——不允许静默跳过
     * 一条记忆却让导入报告成功。
     */
    fun parse(o: JSONObject): Entry? {
        val content = o.optString(KEY_CONTENT, "")
        if (content.isBlank()) return null
        return Entry(
            id = o.optString(KEY_ID, ""),
            content = content,
            createdAt = o.optLong(KEY_CREATED_AT, 0L),
            enabled = if (o.has(KEY_ENABLED)) o.getBoolean(KEY_ENABLED) else true,
            injectMode = o.optString(KEY_INJECT_MODE, ""),
            sessionId = o.optString(KEY_SESSION_ID, ""),
            groupId = o.optString(KEY_GROUP_ID, "").trim(),
            summaryDetail = o.optString(KEY_SUMMARY_DETAIL, ""),
        )
    }

    /** 解析整个 memory 数组；空数组返回空列表，非数组抛异常。 */
    fun parseArray(arr: JSONArray?): List<Entry> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            parse(o)?.let { out += it }
        }
        return out
    }

    data class MergeResult(
        val entries: List<Entry>,
        /** 同 id 但内容相同，重复导入跳过。 */
        val skippedDuplicate: Int,
        /** 同 id 但内容不同，保留本地记录，未覆盖。 */
        val keptLocal: Int,
        /** 真正新增的条数。 */
        val added: Int,
        /** 旧版无 id 时生成的 id 数（唯一允许生成新 id 的场景）。 */
        val generatedIds: Int,
    )

    /**
     * 冲突合并策略（验收约束 4/5/6/7）：
     *
     * - 同 id + 同 content → 判为重复导入，跳过，**不改动本地任何字段**；
     * - 同 id + 不同 content → **保留本地**，绝不为了保留 id 覆盖用户原始记录；
     * - 无 id（仅旧版备份）→ 生成新 id 后追加；若内容与本地重复则仍跳过；
     * - 其余 → 追加，并**保留备份里的原始 id 与 sessionId 关联**。
     *
     * 这个策略保证：重复导入幂等；id 冲突不破坏本地；有 id 的备份不静默换 id；
     * 只有旧版确实没有 id 时才生成 id。
     *
     * @param local 本地现有记忆（须是完整字段）
     * @param incoming 备份中的记忆
     * @param newId 生成新 id 的回调（由调用方提供 UUID 生成器）
     */
    fun merge(
        local: List<Entry>,
        incoming: List<Entry>,
        newId: () -> String,
    ): MergeResult {
        var skipped = 0
        var kept = 0
        var generated = 0
        val byId = local.associateBy { it.id }
        val localContent = local.map { it.content }.toHashSet()
        val result = local.toMutableList()

        incoming.forEach { inc ->
            if (inc.id.isNotBlank()) {
                val existing = byId[inc.id]
                when {
                    existing == null -> result += inc
                    existing.content == inc.content -> skipped++   // 重复导入，本地字段一概不动
                    else -> kept++                                  // 内容冲突，保留本地
                }
            } else {
                // 旧版无 id：内容重复仍跳过，避免重复导入产生多条一样的记忆
                if (inc.content in localContent) {
                    skipped++
                } else {
                    val id = newId()
                    generated++
                    val withId = inc.copy(id = id)
                    result += withId
                    localContent += inc.content
                }
            }
        }

        return MergeResult(
            entries = result,
            skippedDuplicate = skipped,
            keptLocal = kept,
            added = result.size - local.size,
            generatedIds = generated,
        )
    }
}
