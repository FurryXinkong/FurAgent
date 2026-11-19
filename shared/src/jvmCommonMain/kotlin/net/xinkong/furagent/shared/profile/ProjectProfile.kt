package net.xinkong.furagent.shared.profile

import net.xinkong.furagent.shared.PlanTasks
import net.xinkong.furagent.shared.profile.ProjectProfile.DIARY_DAYS
import net.xinkong.furagent.shared.util.DiaryStore
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONObject
import java.io.File

/**
 * 项目 / 任务画像（工作记忆层，临时）。
 *
 * 为什么与 [UserProfile] 分开：
 *   [UserProfile] 是**稳定层**——姓名、职业、长期偏好，几个月不变。
 *   但「当前在做什么项目、这个项目有什么约定、进行到哪一步」是**会过期**的。
 *   两者混在一起会有两个后果：项目细节挤占稳定画像的篇幅；
 *   项目换掉之后旧项目的上下文还赖在画像里，模型拿它当长期事实用。
 *
 * 所以这一层单独存、单独注入、带 TTL：**只描述此刻**，过期就自动消失。
 *
 * 刻意不调 LLM：
 *   素材本身就是结构化的（`[项目]` 记忆是用户显式要求记住的约定，
 *   日记标题是「刚做了什么」，任务清单是「还要做什么」）。
 *   归纳这一步用规则就能做准，而按小时调用模型只会把额度烧在重复劳动上。
 *   规则做不准的部分交给上层——它只是上下文，不是结论。
 *
 * 素材三路：
 *   1. `[项目]` 前缀的长期记忆 → 项目约定（用户显式沉淀的，最可信）
 *   2. 近 [DIARY_DAYS] 天日记的 `## 时间 · 标题` → 当前在做什么
 *   3. [PlanTasks] 的任务清单 → 进行到哪
 */
object ProjectProfile {

    private const val FILE = "project-profile.md"
    private const val META_FILE = "project-profile.meta.json"
    private const val MAX_CHARS = 900

    /** 缓存有效期：1 小时。超过就重建，避免把「上午在做的事」当成「现在在做的事」。 */
    const val TTL_MS = 60 * 60 * 1000L

    private const val DIARY_DAYS = 3
    private const val MAX_DOING = 6
    private const val MAX_CONVENTION = 8
    private const val MAX_PROGRESS = 10
    private const val CONVENTION_CHARS = 120
    private const val DOING_CHARS = 60

    const val HEADER = "【当前项目 · 工作记忆（临时）】"
    const val FOOTER =
        "（以上是近期工作上下文，不是长期事实，会随时间自动过期；与用户当前说法冲突时以用户当前说法为准。）"

    data class Meta(
        val builtAt: Long = 0L,
        val sourceHash: Int = 0,
        /** 构成说明，例：约定 3 条 · 日记 2 天 4 条 · 任务 5 项 */
        val summary: String = "",
    )

    data class Section(
        val doing: List<String> = emptyList(),
        val conventions: List<String> = emptyList(),
        val progress: List<String> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = doing.isEmpty() && conventions.isEmpty() && progress.isEmpty()
    }

    fun file(root: File): File = File(root, FILE)

    fun metaFile(root: File): File = File(root, META_FILE)

    fun read(root: File): String {
        val f = file(root)
        if (!f.isFile) return ""
        return try { f.readText(Charsets.UTF_8).trim() } catch (_: Exception) { "" }
    }

    fun meta(root: File): Meta {
        val f = metaFile(root)
        if (!f.isFile) return Meta()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            Meta(
                builtAt = o.optLong("builtAt", 0L),
                sourceHash = o.optInt("sourceHash", 0),
                summary = o.optString("summary", ""),
            )
        } catch (_: Exception) {
            Meta()
        }
    }

    /** 进程内缓存：同一轮里 system prompt 可能被拼多次，避免重复读盘。 */
    private var cache: Section? = null
    private var cacheKey: Int = 0
    private var cacheAt: Long = 0L

    /**
     * 注入 system prompt。
     *
     * @param tasks 当前会话的任务清单（由调用方从历史里解析后传入）。
     *   传空列表也可以，此时只用记忆与日记。
     * @return 无任何素材时返回空串，不占上下文。
     */
    fun renderForPrompt(root: File, tasks: List<PlanTasks.Task> = emptyList()): String {
        val section = collect(root, tasks)
        if (section.isEmpty) return ""
        val body = render(section)
        if (body.isBlank()) return ""
        // 落盘一份供管理页查看；内容没变就不重写，避免每轮都动磁盘。
        persist(root, body, section)
        return "$HEADER\n$body\n$FOOTER"
    }

    /**
     * 收集素材并组装三段。
     *
     * @return 空 Section 表示这一层当前没有可用上下文（新装、没写过日记、也没沉淀约定）。
     */
    fun collect(root: File, tasks: List<PlanTasks.Task> = emptyList()): Section {
        val taskKey = tasks.joinToString("|") { it.status.name + it.title }
        val key = (root.absolutePath + "#" + taskKey).hashCode()
        val now = System.currentTimeMillis()
        cache?.let { v ->
            if (cacheKey == key && now - cacheAt < TTL_MS) return v
        }

        val conventions = readConventions(root)
        val doing = readDoing(root)
        val progress = tasks.take(MAX_PROGRESS).map { t ->
            val mark = when (t.status) {
                PlanTasks.Status.DONE -> "[x]"
                PlanTasks.Status.DOING -> "[-]"
                PlanTasks.Status.PENDING -> "[ ]"
            }
            mark + " " + t.title.replace(Regex("\\s+"), " ").take(DOING_CHARS)
        }
        val section = Section(doing, conventions, progress)
        cache = section
        cacheKey = key
        cacheAt = now
        return section
    }

    /** `[项目]` 记忆即「用户显式要求记住的项目约定」，优先级最高，按时间倒序取最近的。 */
    private fun readConventions(root: File): List<String> {
        val repo = net.xinkong.furagent.shared.memory.MemoryRepository
        val gov = net.xinkong.furagent.shared.memory.MemoryGovernance
        if (!repo.exists(root)) return emptyList()
        return try {
            // 工程包 A：解析统一走 Repository，这里只做 [项目] 约定筛选。
            val out = repo.readAll(root)
                .filter { gov.isAllowed(it) && it.content.startsWith("[项目]") }
                .mapNotNull { rec ->
                    val body = rec.content.removePrefix("[项目]").trim()
                    if (body.isBlank()) null
                    else rec.createdAt to body.replace(Regex("\\s+"), " ").take(CONVENTION_CHARS)
                }
            out.sortedByDescending { it.first }.map { it.second }.distinct().take(MAX_CONVENTION)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 从近几天日记的 `## 时间 · 标题` 取「当前在做什么」。
     *
     * 只取标题不取正文：标题是 AI 自己写的一句话概括，信息密度最高；
     * 正文里多是调试细节，塞进来会把上下文撑满又帮不上判断。
     */
    private fun readDoing(root: File): List<String> {
        val heads = try {
            DiaryStore.listDays(root, DIARY_DAYS)
        } catch (_: Exception) {
            emptyList()
        }
        if (heads.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        val re = Regex("""^##\s*(.+)$""")
        for (day in heads) {
            val text = try { DiaryStore.raw(root, day.date) } catch (_: Exception) { "" }
            if (text.isBlank()) continue
            // 一天内倒序：最后写的一条最接近「现在」
            val lines = text.lineSequence()
                .mapNotNull { re.find(it.trim())?.groupValues?.getOrNull(1)?.trim() }
                .filter { it.isNotBlank() }
                .toList()
                .asReversed()
            for (line in lines) {
                if (out.size >= MAX_DOING) break
                val label = line.replace(Regex("\\s+"), " ").take(DOING_CHARS)
                // 去掉「16:38 · 」这类时间前缀，日期另标
                val body = label.substringAfter(" · ", label).trim().ifBlank { label }
                val item = body + "（" + day.date + "）"
                if (out.none { it.startsWith(body) }) out.add(item)
            }
            if (out.size >= MAX_DOING) break
        }
        return out
    }

    private fun render(s: Section): String {
        val sb = StringBuilder()
        fun section(title: String, items: List<String>) {
            if (items.isEmpty()) return
            sb.appendLine("▍" + title)
            items.forEach { sb.appendLine("- " + it) }
        }
        section("当前在做什么", s.doing)
        section("项目约定", s.conventions)
        section("进行到哪", s.progress)
        var text = sb.toString().trim()
        if (text.length > MAX_CHARS) text = text.take(MAX_CHARS) + "\n…（已截断）"
        return text
    }

    private fun persist(root: File, body: String, s: Section) {
        try {
            if (read(root) == body) return
            JsonFile.atomicWrite(file(root), body)
            val summary = "约定 " + s.conventions.size + " 条 · 日记线索 " + s.doing.size +
                    " 条 · 任务 " + s.progress.size + " 项"
            JsonFile.atomicWrite(
                metaFile(root),
                JSONObject().apply {
                    put("builtAt", System.currentTimeMillis())
                    put("sourceHash", body.hashCode())
                    put("summary", summary)
                }.toString()
            )
        } catch (_: Exception) {
            // 缓存写失败不影响本轮注入（body 已经在内存里了）
        }
    }

    /** 手动清空（用户不想让 AI 带着旧项目上下文对话时）。 */
    fun clear(root: File) {
        cache = null
        try { file(root).delete() } catch (_: Exception) { }
        try { metaFile(root).delete() } catch (_: Exception) { }
    }
}
