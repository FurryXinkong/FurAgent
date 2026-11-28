package net.xinkong.furagent.shared.context

import net.xinkong.furagent.shared.memory.MemoryPolicy
import net.xinkong.furagent.shared.memory.MemoryRecord
import net.xinkong.furagent.shared.util.TextClip

/**
 * 旧版 Prompt 渲染的共享实现（工程包 C · C6 双端统一）。
 *
 * 依据检查点 1 审计决定：旧 toPromptString 的语义（偏好置顶 / 四组分层 / fallback /
 * 字符预算）经年验证，S1 数据显示 Composer 无法在压力测试下保住这些语义，
 * 因此**保留旧实现为最终渲染责任方**，但把渲染逻辑从双端复制粘贴收敛到这里。
 *
 * 这不是「新 Composer 接管」，而是把旧的、已验证的行为变成 shared 单一实现，
 * 消除 Android/Desktop 两份渲染代码的分叉（符合评审「共享语义」要求）。
 *
 * 严格不改变输出格式与顺序——MemoryEval / CoreSelfTest 原有的字符预算行为保持不变。
 */
object LegacyPromptAdapter {

    const val MAX_ENTRY_CHARS = 180
    const val MAX_PROMPT_CHARS = 3600

    private const val GROUP_PREFERENCE = "偏好"
    private const val GROUP_USER_FACT = "用户事实"
    private const val GROUP_PROJECT = "项目"
    private const val GROUP_LOG = "日志"

    /** 信息时点前缀：按原始字符串精度显示，不做任何时区/精度转换。 */
    internal fun stampObserved(observedAt: String): String =
        if (observedAt.isBlank()) "" else "[信息时点 $observedAt] "

    /** 记录时间前缀：时间瞬间按固定 UTC 时区显示，保证双端跨时区一致。 */
    internal fun stampRecorded(ms: Long): String = try {
        val d = net.xinkong.furagent.shared.util.DateFormats.utcDate(ms)
        if (d.isEmpty()) "" else "[$d] "
    } catch (_: Exception) { "" }

    /**
     * 渲染记忆块。输入是已通过Governance 过滤+注入模式过滤的 always 记忆。
     *
     * @param maxEntries 最多注入条数（对应旧实现 maxEntries=20）
     * @param query 当前问题；非空时按相关度检索并补 fallback
     * @param hits 检索命中的记忆 id（源 id，不含 chunk 后缀）；由平台层用 MemorySearch 得到
     */
    data class RenderResult(
        val text: String,
        val retainedIds: List<String>,
    )

    fun render(
        allAlwaysRecords: List<MemoryRecord>,
        maxEntries: Int,
        query: String,
        hits: List<String>,
    ): RenderResult {
        if (allAlwaysRecords.isEmpty()) return RenderResult("", emptyList())

        val selected = if (query.isNotBlank()) {
            val byId = allAlwaysRecords.associateBy { it.id }
            val picked = hits.mapNotNull { byId[it] }
            val fallback = allAlwaysRecords.takeLast(minOf(8, maxEntries))
            (picked + fallback).distinctBy { it.id }.take(maxEntries)
        } else if (allAlwaysRecords.size > maxEntries) {
            allAlwaysRecords.takeLast(maxEntries)
        } else {
            allAlwaysRecords
        }

        // 三元组：id / 展示内容 / 时间前缀。时间随记忆一起进入渲染，
        // 让 AI 知道这条记忆是何时记下的，便于判断时效性（用户核心诉求）。
        val prefs = mutableListOf<Triple<String, String, String>>()
        val users = mutableListOf<Triple<String, String, String>>()
        val projects = mutableListOf<Triple<String, String, String>>()
        val logs = mutableListOf<Triple<String, String, String>>()

        selected.forEach { rec ->
            // 按完整句子裁剪，第一句就超长的整条跳过——不再用 take(N) 断半句。
            fun clip(s: String): String? {
                val r = TextClip.head(s, MAX_ENTRY_CHARS)
                return if (r.length > MAX_ENTRY_CHARS) null else r
            }
            val normalized = net.xinkong.furagent.shared.memory.MemoryPolicy.normalizeTag(rec.content)
            val rawGroup = when {
                normalized.startsWith("[偏好]") -> GROUP_PREFERENCE to normalized.removePrefix("[偏好]").trim()
                normalized.startsWith("[项目]") -> GROUP_PROJECT to normalized.removePrefix("[项目]").trim()
                normalized.startsWith("[日志]") -> GROUP_LOG to normalized.removePrefix("[日志]").trim()
                else -> GROUP_USER_FACT to normalized.trim()
            }
            val display = clip(rawGroup.second)
            if (display.isNullOrBlank()) return@forEach // 半句不注入，整条跳过
            val group = rawGroup.first
            // 信息时点非空（这条信息反映的是某时/过去的事）按原始精度标注；
            // 否则用记录时间 createdAt（固定 UTC 时区，双端一致）。
            val stamp = if (rec.observedAt.isNotBlank()) stampObserved(rec.observedAt)
                        else stampRecorded(rec.createdAt)
            when (group) {
                GROUP_PREFERENCE -> prefs += Triple(rec.id, display, stamp)
                GROUP_PROJECT -> projects += Triple(rec.id, display, stamp)
                GROUP_LOG -> logs += Triple(rec.id, display, stamp)
                else -> users += Triple(rec.id, display, stamp)
            }
        }

        val sb = StringBuilder()
        val retained = mutableListOf<String>()
        fun group(title: String, items: List<Triple<String, String, String>>): Boolean {
            if (items.isEmpty() || sb.length >= MAX_PROMPT_CHARS) return false
            sb.append(if (sb.isEmpty()) title else "\n" + title).append('\n')
            items.forEach { (id, item, stamp) ->
                val dated = stamp + item
                // 带稳定 id 注入：AI 才知道「这条依据哪条记忆」，执行期才能标记过时。
                // id 计入预算，避免额外字符撑破 3600 上限。
                val line = "- [$id] $dated\n"
                if (sb.length + line.length > MAX_PROMPT_CHARS) return@forEach
                sb.append(line)
                retained += id
            }
            return true
        }
        group("用户明确要求的长期做法（仅次于用户本轮明确改口）：", prefs)
        group("已知关于用户的信息：", users)
        group("项目 / 工作区笔记：", projects)
        group("近期工作日志：", logs)
        // group() 已逐条按 MAX_PROMPT_CHARS 预算累加，不会超；不再用 take() 硬切半句。
        val out = sb.toString().trim()
        return RenderResult(out, retained)
    }

    /** 平台层筛选 always 记忆的统一入口：enabled + lifecycle + superseded + injectMode。 */
    fun eligibleAlways(records: List<MemoryRecord>): List<MemoryRecord> = records.filter {
        it.enabled && it.lifecycle == MemoryRecord.LIFECYCLE_ACTIVE &&
                it.supersededBy.isBlank() && MemoryPolicy.shouldInject(it.injectMode)
    }
}
