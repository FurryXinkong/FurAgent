package net.xinkong.furagent.shared.memory

/**
 * 记忆的注入策略。
 *
 * 为什么要分两种模式：
 *   旧实现把**每一条** enabled 的记忆都拼进 system prompt（最多 20 条）。
 *   记忆一多，项目笔记、工作日志、会话摘要会把真正重要的身份与偏好挤到后面，
 *   而且每轮都要为这些「大概率用不上」的内容付费。
 *
 *   现在每条记忆有两种模式：
 *   - [MODE_ALWAYS] 常驻注入：每轮都在场，用于身份、偏好、禁忌这类个性化骨架。
 *   - [MODE_QUERY]  仅查询：不进 system prompt，但仍进检索索引，`kb_search` 能查到。
 *     项目笔记、工作日志、会话摘要默认走这一档。
 *
 * 注意「仅查询」不等于「禁用」：
 *   - `enabled=false` 是用户手动关掉，检索也不该看到；
 *   - `injectMode=query` 只是不常驻，检索必须能看到——这正是它存在的意义。
 *
 * 兼容：老数据没有这个字段时，读盘端会调 [autoMode] 按内容即时归类——
 * 身份/偏好仍常驻（不会突然「忘了用户是谁」），项目笔记/日志则立刻转为仅查询。
 * 这是不写盘的迁移，第一次保存时字段才会被补上。
 */
object MemoryPolicy {

    const val MODE_ALWAYS = "always"
    const val MODE_QUERY = "query"

    /** memory.json 里的字段名。 */
    const val FIELD = "injectMode"

    fun normalize(raw: String?): String =
        if (raw?.trim()?.lowercase() == MODE_QUERY) MODE_QUERY else MODE_ALWAYS

    fun shouldInject(raw: String?): Boolean = normalize(raw) == MODE_ALWAYS

    /**
     * 新记忆的默认模式。
     *
     * 判据是「这条信息是否属于跨场景恒定的个性化骨架」：
     *   - `[偏好]` 和普通用户事实（姓名、职业、习惯）→ 常驻，少了它们就不像「认识用户」；
     *   - `[项目]` / `[日志]` / 会话摘要 → 仅查询，它们是过程信息，需要时再捞。
     *
     * 这条规则只在保存时生效，之后用户可以随时用 `op=set_mode` 改。
     */
    fun autoMode(content: String, sessionId: String = ""): String = when {
        sessionId.isNotBlank() -> MODE_QUERY
        // 标签语言统一：工具描述让 AI 写英文 [project]/[log]，历史记忆里是中文。
        // 两边都认，避免 AI 省略 inject_mode 时把项目笔记误判成常驻。
        isQueryTagged(content) -> MODE_QUERY
        else -> MODE_ALWAYS
    }

    /** 内容是否带「过程类」标签（中英文都认，大小写不敏感）。 */
    fun isQueryTagged(content: String): Boolean {
        val head = content.trimStart().take(16).lowercase()
        return listOf("[项目]", "[日志]", "[project]", "[log]").any { head.startsWith(it) }
    }

    /**
     * 把英文标签归一化成中文规范形，供各处消费。
     * [project]→[项目]、[log]→[日志]、[preference]→[偏好]；已是中文或无标签则原样返回。
     * 这样注入分组、检索标题、画像归类只需认中文一种，AI 写哪种都能正确归类。
     */
    fun normalizeTag(content: String): String {
        val tags = listOf("[project]" to "[项目]", "[log]" to "[日志]", "[preference]" to "[偏好]")
        for ((en, zh) in tags) {
            if (content.startsWith(en, ignoreCase = true)) {
                // 用长度截断而非 removePrefix：后者大小写敏感，遇到 [PROJECT] 会留 residue。
                return zh + content.substring(en.length)
            }
        }
        return content
    }

    /** 供工具返回的中文说明。 */
    fun label(raw: String?): String =
        if (normalize(raw) == MODE_QUERY) "仅查询" else "完全注入"
}
