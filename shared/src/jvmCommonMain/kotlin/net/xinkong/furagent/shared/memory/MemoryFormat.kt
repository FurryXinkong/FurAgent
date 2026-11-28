package net.xinkong.furagent.shared.memory

import org.json.JSONObject

/**
 * memory.json 的格式版本与演进策略（阶段 1 · S1.5）。
 *
 * 职责边界：
 * - [MemoryRecord] 定义「一条记忆的字段语义」；
 * - 本对象定义「整份格式怎么演进、旧版怎么兼容、未知字段怎么办」；
 * - [MemoryBackup] 负责备份导出/导入的编解码。
 *
 * 三者共用同一份字段名常量，避免阶段 0 之后又出现第二套字段真相源。
 */
object MemoryFormat {

    // ---- 字段名：唯一真相源 ----
    const val FIELD_ID = "id"
    const val FIELD_CONTENT = "content"
    const val FIELD_CREATED_AT = "createdAt"
    /** 信息时点：这条信息反映的情况是何时；0 或缺失表示未标注，退化用 createdAt。 */
    const val FIELD_OBSERVED_AT = "observedAt"
    const val FIELD_ENABLED = "enabled"
    const val FIELD_INJECT_MODE = "injectMode"
    const val FIELD_SESSION_ID = "sessionId"
    /** 分组作用域。空串/缺失=全局（所有分组可见），非空=仅该分组可见。 */
    const val FIELD_GROUP_ID = "groupId"
    const val FIELD_SUMMARY_DETAIL = "summaryDetail"
    const val FIELD_LIFECYCLE = "lifecycle"
    const val FIELD_SUPERSEDED_BY = "supersededBy"
    /** MemoryHub 治理写入的兼容字段，不属于 MemoryRecord 核心契约，但必须保真。 */
    const val FIELD_SUPERSEDED_AT = "supersededAt"

    /** 契约字段全集（含治理兼容字段）。 */
    val ALL_FIELDS = setOf(
        FIELD_ID, FIELD_CONTENT, FIELD_CREATED_AT, FIELD_OBSERVED_AT, FIELD_ENABLED,
        FIELD_INJECT_MODE, FIELD_SESSION_ID, FIELD_GROUP_ID, FIELD_SUMMARY_DETAIL,
        FIELD_LIFECYCLE, FIELD_SUPERSEDED_BY, FIELD_SUPERSEDED_AT,
    )

    // ---- 版本 ----
    /** 当前格式版本。v3 起含 enabled/injectMode/sessionId/summaryDetail。 */
    const val CURRENT_VERSION = 4
    /** 最早可识别版本。v1 只有 id/content/createdAt。 */
    const val MIN_VERSION = 1
    /** 备份包里标记格式版本的键。 */
    const val VERSION_KEY = "memoryFormat"

    // ---- 版本演进规则 ----
    // v1: id / content / createdAt
    // v2: + enabled（用户许可）
    // v3: + injectMode / sessionId / summaryDetail（注入策略与来源关联）
    // v4: + groupId（分组作用域；缺失按全局处理，无需迁移旧数据）
    // 未来 v4 可能引入 lifecycle 显式落盘与替代关系表——但按阶段 1 授权，
    // lifecycle / supersededBy 目前只作为契约字段存在，不批量迁移既有文件。
    private val VERSION_FIELDS: Map<Int, Set<String>> = mapOf(
        1 to setOf(FIELD_ID, FIELD_CONTENT, FIELD_CREATED_AT),
        2 to setOf(FIELD_ID, FIELD_CONTENT, FIELD_CREATED_AT, FIELD_ENABLED),
        3 to setOf(
            FIELD_ID, FIELD_CONTENT, FIELD_CREATED_AT, FIELD_ENABLED,
            FIELD_INJECT_MODE, FIELD_SESSION_ID, FIELD_SUMMARY_DETAIL,
        ),
        4 to setOf(
            FIELD_ID, FIELD_CONTENT, FIELD_CREATED_AT, FIELD_ENABLED,
            FIELD_INJECT_MODE, FIELD_SESSION_ID, FIELD_GROUP_ID, FIELD_SUMMARY_DETAIL,
        ),
    )

    /** 某版本应当包含的字段集合。未知版本返回空集。 */
    fun fieldsFor(version: Int): Set<String> = VERSION_FIELDS[version] ?: emptySet()

    /**
     * 从备份包根对象读取格式版本。
     * 缺失版本键 → 按最早版本 1 处理（旧版兼容）；超出范围的值 → 归到当前版本，
     * 因为「未来版本」的字段只可能更多，按当前契约能解析的尽量解析。
     */
    fun versionOf(root: JSONObject): Int {
        if (!root.has(VERSION_KEY)) return MIN_VERSION
        val v = root.optInt(VERSION_KEY, MIN_VERSION)
        return v.coerceIn(MIN_VERSION, CURRENT_VERSION)
    }

    /**
     * 未知字段处理策略：**保留，不丢弃**。
     *
     * 依据 MemoryHub.readRaw 的既有注释：memory.json 里可能有前端自己加的字段，
     * 重建对象把它们全丢掉是数据损失。因此：
     * - 读取时，未知字段原样留在 JSONObject 中（调用方用 readRaw 保留原始 obj）；
     * - 写入时（治理操作）只改该改的字段，不整体重建；
     * - [MemoryRecord.toJson] 只写契约字段，用于**新建/恢复**场景，不用于治理回写。
     *
     * 本函数返回字段名集合，供守卫测试断言「未知字段未被契约吞掉」。
     */
    fun unknownFields(o: JSONObject): Set<String> = o.keys().asSequence().toSet() - ALL_FIELDS

    /**
     * 判断一份旧版记录是否缺少某字段。用于兼容测试：
     * 断言 v1 记录缺 enabled/injectMode，v2 缺 injectMode，v3 全有。
     */
    fun isMissingInVersion(version: Int, field: String): Boolean =
        field !in fieldsFor(version)
}
