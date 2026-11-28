package net.xinkong.furagent.shared.data

import org.json.JSONObject

/**
 * 一次会话（双端共用）。
 *
 * Android 的 Session 和桌面的 DesktopSession 字段完全一致，
 * 只是类名不同（Desktop 前缀没有信息量）。现合并到 shared。
 */
/**
 * 会话级采样参数覆盖。
 *
 * null 字段表示「继承当前模型档位的默认值」；非 null 只作用于本会话。
 * 放在 shared：两端存储、请求构造、会话设置弹窗必须用同一套口径。
 */
data class SessionSampling(
    val temperature: Double? = null,
    val presencePenalty: Double? = null,
    val frequencyPenalty: Double? = null
)

object SessionSamplingCodec {
    fun parse(o: JSONObject): SessionSampling? {
        val s = o.optJSONObject("sampling") ?: return null
        fun d(key: String): Double? = if (s.has(key)) s.optDouble(key) else null
        return SessionSampling(
            temperature = d("temperature"),
            presencePenalty = d("presencePenalty"),
            frequencyPenalty = d("frequencyPenalty")
        )
    }

    fun put(o: JSONObject, sampling: SessionSampling?) {
        if (sampling == null) return
        o.put("sampling", JSONObject().apply {
            sampling.temperature?.let { put("temperature", it) }
            sampling.presencePenalty?.let { put("presencePenalty", it) }
            sampling.frequencyPenalty?.let { put("frequencyPenalty", it) }
        })
    }
}

data class Session(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<ChatMessage>,
    /** 母会话 id：子会话派生时记录，删除母会话时级联删除子会话；null=非子会话 */
    val parentId: String? = null,
    /**
     * 会话专用提示词：非空时注入该会话的系统提示词（追加在全局指令之后）。
     * null=未携带（persist 等场景重造对象时保留磁盘原值）；""=显式清空。
     */
    val systemPrompt: String? = null,
    /** 会话级采样覆盖；null=整个字段未携带（保存时保留磁盘原值）。 */
    val sampling: SessionSampling? = null,
    /**
     * 标题是否被用户手动锁定（重命名后为 true）。
     *
     * persist 自动生成标题时会检查此字段：true 则保留用户设的标题，
     * 不再用 generateTitle 覆盖。三态语义与 systemPrompt 一致：
     *   - null  = 未携带（save 内部读磁盘原值兜底）
     *   - false = 明确未锁
     *   - true  = 已锁，persist 保留原标题
     */
    val titleLocked: Boolean? = null,
    /** 会话是否置顶。三态：null=未携带（save 时保留磁盘原值），true/false=明确值。 */
    val pinned: Boolean? = null,
    /**
     * 所属分组 id。三态语义与 systemPrompt 一致：
     *   - null  = 未携带（save 时保留磁盘原值；旧会话读出来即 null，视为未分组）
     *   - ""    = 显式未分组（全局作用域，所有分组可见）
     *   - 非空  = 归属该分组，记忆/资料按此隔离
     */
    val groupId: String? = null,
    /**
     * 本会话是否禁用工具调用。三态语义与 systemPrompt 一致：
     *   - null  = 未携带（沿用默认：允许工具）
     *   - true  = 明确禁用，本轮不给 tools 数组
     *   - false = 明确允许
     *
     * 用途：用户在「会话设置」里把某个会话设成纯聊天（比如一个不放心让 AI 动手的窗口），
     * 或外部通道（QQ 群）用一个固定会话接所有人、永远不给工具。
     */
    val toolsDisabled: Boolean? = null,
    /**
     * 本会话是否禁用记忆注入（长期记忆 / 画像 / 记忆地图 / 知识库 / 执行路径）。
     * 三态同上；null = 沿用默认（注入）。
     */
    val memoryDisabled: Boolean? = null
)

/**
 * 会话索引条目（不含 messages，用于列表页）。
 */
data class SessionMeta(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messageCount: Int,
    /** 母会话 id：删除级联用；null=非子会话 */
    val parentId: String? = null,
    /** 是否置顶（列表排序用，索引里持久化） */
    val pinned: Boolean = false,
    /** 所属分组 id；空串=未分组。列表按组筛选用。 */
    val groupId: String = ""
)
