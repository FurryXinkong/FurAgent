package net.xinkong.furagent.shared.memory

import org.json.JSONObject

/**
 * 记忆数据的唯一语义契约（阶段 1 · S1.5）。
 *
 * 这份契约定义「一条记忆是什么」，不定义「谁来处理它」。
 * 它刻意不含任何业务逻辑：不检索、不写文件、不生成画像、不做时间衰减。
 * 共享的是**语义**，不是把所有逻辑塞进一个共享类——评审明确要求避免新的中心化复杂度。
 *
 * ## 三个必须区分、互不可推导的维度
 *
 * | 维度 | 含义 | 谁控制 | 取值 |
 * |---|---|---|---|
 * | [enabled] | 用户是否允许这条记忆参与使用 | 用户（手动开关） | true / false |
 * | [lifecycle] | 这条事实在时间与语义上的状态 | 系统治理（可撤销） | active / superseded / disputed / archived |
 * | [supersededBy] | 这条记忆被哪条替代（关系，非状态） | 合并/治理操作 | 目标 id 或空串 |
 *
 * 三者正交，**不能由其中一个推导另外两个**：
 * - `enabled=false` 只说明用户暂时停用，不等于事实被取代（lifecycle 仍是 active）；
 * - `lifecycle=superseded` 是系统判断事实过时，与用户是否许可无关；
 * - `supersededBy` 非空表示「有替代关系」，但按 Architecture 2.0 修订 1，
 *   它与 `lifecycle=superseded` **不做绝对双向等价**，允许不完全对应。
 *
 * ## 原始数据 vs 派生数据
 *
 * MemoryRecord 只描述**原始记忆证据**（memory.json 的条目）。
 * Profile / Digest / ProjectProfile 是从原始证据推导出的**投影**，可以重建，
 * 但绝不能反向改写原始记忆。契约只约束原始层，不替派生层定义字段。
 */
data class MemoryRecord(
    /** 记忆身份。一经生成不因投影、备份恢复、迁移而变化；空 id 只出现在旧版备份。 */
    val id: String,
    /** 原始记忆内容。唯一证据，派生层不得反向改写。 */
    val content: String,
    /** 原始创建时间（毫秒）。不等于更新时间，也不因恢复/导入而重置为当前时间。 */
    val createdAt: Long,
    /**
     * 信息时点（日期字符串）：这条信息所反映的情况对应的时间，区别于「记下来的时间」createdAt。
     * 保留原始精度：YYYY / YYYY-MM / YYYY-MM-DD；空串表示未标注，消费者退化用 createdAt。
     * 不表示事实有效期，也不自动代表当前状态——语义解释由注入层的时间说明约束。
     * 例：昨天记下「用户在 2024 年 3 月用过某版本」→ createdAt=昨天，observedAt="2024-03"。
     */
    val observedAt: String = "",
    /** 用户许可状态。默认 true。与 lifecycle 正交。 */
    val enabled: Boolean = true,
    /** 上下文参与策略：always=每轮常驻，query=仅检索不常驻。 */
    val injectMode: String = MemoryPolicy.MODE_ALWAYS,
    /** 来源会话关联。普通记忆为空串；会话摘要填对应 sessionId，用于幂等覆盖。 */
    val sessionId: String = "",
    /**
     * 分组作用域。空串=全局（所有分组可见）；非空=仅归属该分组的会话可见。
     * 与 enabled/lifecycle 正交：这是「在哪可见」，不是「是否可用」。
     * 旧记录缺字段时按空串处理，自动成为全局记忆——老数据零迁移。
     */
    val groupId: String = "",
    /** 摘要或详细程度信息（JSON 字符串）。普通记忆为空串。 */
    val summaryDetail: String = "",
    /** 事实生命周期状态。缺省 active。不设 disabled——用户停用由 enabled 表达。 */
    val lifecycle: String = LIFECYCLE_ACTIVE,
    /** 替代关系：指向取代本条的目标 id。空串表示无替代关系。 */
    val supersededBy: String = "",
) {

    companion object {
        const val LIFECYCLE_ACTIVE = "active"
        const val LIFECYCLE_SUPERSEDED = "superseded"
        const val LIFECYCLE_DISPUTED = "disputed"
        const val LIFECYCLE_ARCHIVED = "archived"

        /** lifecycle 的合法取值范围。disabled 不是合法值——它是 enabled 的职责。 */
        val VALID_LIFECYCLES = setOf(
            LIFECYCLE_ACTIVE, LIFECYCLE_SUPERSEDED, LIFECYCLE_DISPUTED, LIFECYCLE_ARCHIVED
        )

        /** injectMode 的合法取值范围，与 MemoryPolicy 保持一致。 */
        val VALID_INJECT_MODES = setOf(MemoryPolicy.MODE_ALWAYS, MemoryPolicy.MODE_QUERY)

        /**
         * 从 JSON 解析一条原始记忆。
         *
         * 默认值规则（跨端必须一致）：
         * - 缺 enabled → true（老数据不丢失）
         * - 缺 injectMode → 由 [MemoryPolicy.autoMode] 按内容即时归类（空串表示"缺失"）
         * - 缺 lifecycle → active
         * - 缺 sessionId / summaryDetail / supersededBy → 空串
         *
         * 未知 lifecycle / injectMode 枚举值：**归一化到安全默认**，不抛异常、
         * 不静默变成另一个合法语义——非法 lifecycle 归 active，非法 injectMode 归 always。
         * 这样未知值不会让记忆消失，也不会被误判成 query 而失去常驻。
         */
        fun fromJson(o: JSONObject): MemoryRecord {
            // 与既有各解析点行为一致：content 去首尾空白；空内容视为无效。
            val content = o.optString(MemoryFormat.FIELD_CONTENT, "").trim()
            val sid = o.optString(MemoryFormat.FIELD_SESSION_ID, "")
            val rawMode = o.optString(MemoryFormat.FIELD_INJECT_MODE, "")
            val rawLifecycle = o.optString(MemoryFormat.FIELD_LIFECYCLE, "")

            return MemoryRecord(
                id = o.optString(MemoryFormat.FIELD_ID, ""),
                content = content,
                createdAt = o.optLong(MemoryFormat.FIELD_CREATED_AT, 0L),
                observedAt = normalizeObservedField(o.opt(MemoryFormat.FIELD_OBSERVED_AT)),
                enabled = if (o.has(MemoryFormat.FIELD_ENABLED))
                    o.getBoolean(MemoryFormat.FIELD_ENABLED) else true,
                injectMode = normalizeInjectMode(rawMode, content, sid),
                sessionId = sid,
                groupId = o.optString(MemoryFormat.FIELD_GROUP_ID, "").trim(),
                summaryDetail = o.optString(MemoryFormat.FIELD_SUMMARY_DETAIL, ""),
                lifecycle = normalizeLifecycle(rawLifecycle),
                supersededBy = o.optString(MemoryFormat.FIELD_SUPERSEDED_BY, ""),
            )
        }

        /** 注入模式归一化：空或非法值走兼容归类，合法值原样保留。 */
        fun normalizeInjectMode(raw: String?, content: String, sessionId: String): String {
            return when (val value = raw?.trim()?.lowercase().orEmpty()) {
                MemoryPolicy.MODE_ALWAYS, MemoryPolicy.MODE_QUERY -> value
                "" -> MemoryPolicy.autoMode(content, sessionId)
                else -> MemoryPolicy.MODE_ALWAYS // 未知枚举值：安全默认，不丢失记忆
            }
        }

        /**
         * 信息时点字段归一化。
         * - 字符串：走严格日期校验，保留原始精度（YYYY / YYYY-MM / YYYY-MM-DD），非法则丢弃。
         * - 数字（旧版误存为毫秒时间戳）：按 UTC 转成 YYYY-MM-DD 迁移。精度已不可恢复，按日存储。
         * - 其它/缺失：空串（退化用 createdAt）。
         */
        private fun normalizeObservedField(raw: Any?): String = when (raw) {
            is String -> net.xinkong.furagent.shared.util.DateFormats.normalizeObservedAt(raw) ?: ""
            is Number -> net.xinkong.furagent.shared.util.DateFormats.legacyMillisToDate(raw.toLong())
            else -> ""
        }

        /** 生命周期归一化：空或非法值归 active。disabled 是非法值，不在此列。 */
        fun normalizeLifecycle(raw: String?): String {
            val value = raw?.trim()?.lowercase().orEmpty()
            return if (value in VALID_LIFECYCLES) value else LIFECYCLE_ACTIVE
        }

        /**
         * 序列化为原始记忆 JSON。
         * 只写契约字段，不写任何派生层内容；未知字段由调用方（治理层）另行保留。
         */
        fun toJson(r: MemoryRecord): JSONObject = JSONObject().apply {
            put(MemoryFormat.FIELD_ID, r.id)
            put(MemoryFormat.FIELD_CONTENT, r.content)
            put(MemoryFormat.FIELD_CREATED_AT, r.createdAt)
            // observedAt 空串时不写盘，保持与旧数据格式兼容
            if (r.observedAt.isNotBlank()) put(MemoryFormat.FIELD_OBSERVED_AT, r.observedAt)
            put(MemoryFormat.FIELD_ENABLED, r.enabled)
            put(MemoryFormat.FIELD_INJECT_MODE, r.injectMode)
            if (r.sessionId.isNotBlank()) put(MemoryFormat.FIELD_SESSION_ID, r.sessionId)
            if (r.groupId.isNotBlank()) put(MemoryFormat.FIELD_GROUP_ID, r.groupId)
            if (r.summaryDetail.isNotBlank()) put(MemoryFormat.FIELD_SUMMARY_DETAIL, r.summaryDetail)
            // lifecycle 缺省 active 时不写盘，保持与旧数据格式兼容
            if (r.lifecycle != LIFECYCLE_ACTIVE) put(MemoryFormat.FIELD_LIFECYCLE, r.lifecycle)
            if (r.supersededBy.isNotBlank()) put(MemoryFormat.FIELD_SUPERSEDED_BY, r.supersededBy)
        }
    }
}
