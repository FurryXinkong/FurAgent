package net.xinkong.furagent.shared.profile

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.util.JsonFile
import net.xinkong.furagent.shared.util.LlmOneShot
import net.xinkong.furagent.shared.util.OneShotConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 用户画像（稳定层）。
 *
 * 为什么在「记忆 + 日记 + 知识库」之外还要这一层：
 *   那三层解决的是「查得到」——用户问起时能翻出相关条目。
 *   但它们都是**碎片**，而且要靠检索命中才有用。用户说「你还记得我吗」时，
 *   检索可能一条都命中不了，因为这句话里没有任何可检索的实词。
 *   真正让人觉得「它懂我」的是一份常驻的、每轮都在场的「关于你」：
 *   怎么称呼、做什么的、习惯用什么工具、讨厌什么沟通方式。
 *
 * 做法：把长期记忆与近期日记蒸馏成一份 800 字以内的画像，存 profile.md，
 * 每轮注入 system prompt。蒸馏用压缩模型（便宜），并做节流：
 *   - 素材没变不重跑；
 *   - 距上次刷新不足 6 小时不重跑；
 *   - 失败保留旧画像（画像宁旧勿缺，缺了整层能力就没了）。
 *
 * 与 [net.xinkong.furagent.shared.util.DiaryStore] 的关系：日记是过程流水，
 * 画像只保留其中**跨天仍然成立**的部分，其余留在日记里按需检索。
 */
object UserProfile {

    private const val FILE = "profile.md"
    private const val STRUCT_FILE = "profile.json"
    private const val META_FILE = "profile.meta.json"
    private const val MAX_CHARS = 1400
    private const val MAX_SOURCE_CHARS = 18_000
    private const val MIN_SOURCE_CHARS = 200

    // 分层配额（按条数）。
    // 旧实现只取「最近 60 条记忆」，记忆一多，最早写入的姓名/职业反而被挤出素材——
    // 越稳定的信息越早写、越容易被丢，与「稳定画像」的目标正好相反。
    // 现在按类别分桶，用户事实有独立配额，不会被项目笔记挤占。
    private const val QUOTA_USER_FACT = 160
    private const val QUOTA_SESSION = 30
    private const val QUOTA_PROJECT = 40
    private const val QUOTA_LOG = 40
    private const val MAX_DIARY_DAYS = 7
    private const val MAX_KB_DOCS = 20
    private const val KB_DOC_HEAD = 200
    private const val MAX_SOURCE_REFS = 120

    /** 自动刷新最小间隔：6 小时。太频繁会把额度烧在没有意义的重复归纳上。 */
    const val MIN_INTERVAL_MS = 6 * 60 * 60 * 1000L

    const val HEADER = "[About the User · Stable Profile]"
    const val FOOTER =
        "(This profile is auto-derived from long-term memory and work diary to help understand the user's background; if it conflicts with what the user says now, the user's latest statement wins.)"

    const val SYSTEM_PROMPT = """You are a user-profile summarizer. Based on the "long-term memory", "recent work diary" and "imported documents" provided below, write a stable profile of this user so the AI assistant can quickly understand them at the start of each conversation.

Rules:
1 Only write facts that actually appear in the material; never speculate or add anything outside it.
2 Keep only long-term stable information: identity and how to address them, occupation and technical background, common tools and environment, clear preferences and habits, communication style, long-term goals, and explicit taboos or sensitivities.
3 Drop one-off task details, temporary conclusions, expired plans, and specific debugging sessions.
4 When the material has multiple versions of the same thing, keep the most recent; do not keep both.
5 Output exactly one JSON object — no code fence, no explanation, no extra text whatsoever:
{"name":"how to address the user (empty string if none)","role":"occupation or identity (empty if none)","identity":["identity and address"],"stack":["technical background and environment"],"preferences":["preferences and habits"],"style":["communication style"],"goals":["long-term goals"],"avoid":["explicit taboos and sensitivities"]}
6 At most 6 entries per array, each under 40 characters; use [] if there is nothing — never fabricate.
7 Output in the same language as the user's message."""

    data class Meta(
        val updatedAt: Long = 0L,
        val sourceHash: Int = 0,
        val model: String = "",
        val sourceChars: Int = 0,
        /** 素材构成说明，例：记忆 24 条（用户 12 / 摘要 3 / 项目 8 / 日志 1）· 日记 5 天 · 资料 3 份 */
        val sourceSummary: String = "",
        /** 本次蒸馏实际引用的素材（m:<记忆id> / d:<日期> / k:<资料id>），供管理页追溯。 */
        val sourceRefs: List<String> = emptyList()
    )

    /**
     * 结构化画像。
     *
     * 为什么在 md 之外再存一份 JSON：md 是给人看、给模型注入的；但「怎么称呼用户」
     * 这类字段如果只存在于自由文本里，程序就没法用（悬浮窗问候、默认标题都需要它）。
     * 两份同时写，任一解析失败都不影响另一份可用。
     */
    data class Structured(
        val name: String = "",
        val role: String = "",
        val identity: List<String> = emptyList(),
        val stack: List<String> = emptyList(),
        val preferences: List<String> = emptyList(),
        val style: List<String> = emptyList(),
        val goals: List<String> = emptyList(),
        val avoid: List<String> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = identity.isEmpty() && stack.isEmpty() && preferences.isEmpty() &&
                    style.isEmpty() && goals.isEmpty() && avoid.isEmpty()

        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name)
            put("role", role)
            put("identity", JSONArray(identity))
            put("stack", JSONArray(stack))
            put("preferences", JSONArray(preferences))
            put("style", JSONArray(style))
            put("goals", JSONArray(goals))
            put("avoid", JSONArray(avoid))
        }
    }

    data class RefreshResult(
        val refreshed: Boolean,
        val reason: String,
        val chars: Int = 0
    )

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
            val refs = mutableListOf<String>()
            o.optJSONArray("sourceRefs")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i, "")
                    if (t.isNotBlank()) refs.add(t)
                }
            }
            Meta(
                updatedAt = o.optLong("updatedAt", 0L),
                sourceHash = o.optInt("sourceHash", 0),
                model = o.optString("model", ""),
                sourceChars = o.optInt("sourceChars", 0),
                sourceSummary = o.optString("sourceSummary", ""),
                sourceRefs = refs
            )
        } catch (_: Exception) {
            Meta()
        }
    }

    /**
     * 注入 system prompt 的紧凑版。
     *
     * 带一句「以用户最新说法为准」：画像毕竟是归纳产物，可能滞后于用户刚改的主意，
     * 没有这句约束，模型会拿旧画像反驳用户。
     */
    fun renderForPrompt(root: File): String {
        val body = read(root)
        if (body.isBlank()) return ""
        return "$HEADER\n$body\n$FOOTER"
    }

    /** 手动清空画像（用户不想让 AI 带着旧印象对话时）。 */
    fun clear(root: File) {
        try { file(root).delete() } catch (_: Exception) { }
        try { structFile(root).delete() } catch (_: Exception) { }
        try { metaFile(root).delete() } catch (_: Exception) { }
    }

    /**
     * 视情况刷新画像。
     *
     * @param cfg 压缩模型配置；为空表示当前不可用，直接保留旧画像
     * @param force true 时忽略节流（管理页「立即重新归纳」）
     */
    suspend fun maybeRefresh(
        root: File,
        cfg: OneShotConfig?,
        force: Boolean = false
    ): RefreshResult {
        val sources = collect(root)
        if (sources.text.length < MIN_SOURCE_CHARS) {
            return RefreshResult(false, "素材太少（${sources.text.length} 字），暂不生成画像")
        }
        val hash = sources.text.hashCode()
        val m = meta(root)
        val old = read(root)
        val now = System.currentTimeMillis()

        if (!force) {
            if (old.isNotBlank() && m.sourceHash == hash) {
                return RefreshResult(false, "素材无变化，沿用现有画像")
            }
            if (old.isNotBlank() && m.updatedAt > 0 && now - m.updatedAt < MIN_INTERVAL_MS) {
                val left = (MIN_INTERVAL_MS - (now - m.updatedAt)) / 60_000L
                return RefreshResult(false, "距上次归纳不足 6 小时（还有约 $left 分钟）")
            }
        }

        if (cfg == null || !cfg.usable) {
            return RefreshResult(false, "未配置可用的归纳模型，保留旧画像")
        }

        val user = buildString {
            appendLine("【已有画像（可参考，但必须按新材料修正，不要照抄过期内容）】")
            appendLine(old.ifBlank { "暂无" })
            appendLine()
            appendLine("【材料】")
            appendLine(sources.text)
        }

        val raw = LlmOneShot.complete(cfg.copy(maxTokens = 1600), SYSTEM_PROMPT, user)
        val structured = parseStructured(raw)
        val cleaned = when {
            structured != null && !structured.isEmpty -> renderStructured(structured)
            // 模型没按 JSON 输出时退回旧的纯文本路径，保证不会因为格式变化整层失效
            else -> normalize(raw)
        }
        if (cleaned.length < 40) {
            return RefreshResult(false, "模型未返回有效画像，保留旧画像")
        }

        // 写盘 + 回读校验：画像写失败而界面显示「已更新」是最坏的情况，
        // 用户会以为 AI 记住了，其实下一轮什么都没注入。
        JsonFile.atomicWrite(file(root), cleaned)
        if (structured != null) {
            JsonFile.atomicWrite(structFile(root), structured.toJson().toString())
        }
        JsonFile.atomicWrite(
            metaFile(root),
            JSONObject().apply {
                put("updatedAt", now)
                put("sourceHash", hash)
                put("model", cfg.model)
                put("sourceChars", sources.text.length)
                put("sourceSummary", sources.summary)
                put("sourceRefs", JSONArray().apply { sources.refs.forEach { put(it) } })
            }.toString()
        )
        val back = read(root)
        if (back.length != cleaned.length) {
            return RefreshResult(false, "画像写入校验失败，保留旧画像")
        }
        return RefreshResult(true, "已更新画像", cleaned.length)
    }

    // region 素材收集

    /** 素材本体 + 构成说明 + 引用列表。分开返回是为了让 meta 能记录「依据了什么」。 */
    data class Sources(
        val text: String,
        val summary: String,
        val refs: List<String>
    )

    private data class MemItem(val id: String, val content: String, val createdAt: Long)

    private data class Layered(
        val userFacts: List<MemItem>,
        val sessions: List<MemItem>,
        val projects: List<MemItem>,
        val logs: List<MemItem>,
    ) {
        val total: Int get() = userFacts.size + sessions.size + projects.size + logs.size
    }

    /**
     * 收集素材：长期记忆优先，日记补充，导入资料兜底。
     *
     * 预算 55% / 25% / 20%：记忆是用户主动确认过的事实，密度最高；
     * 资料只是「关注领域」的旁证，给多了会把画像写成项目文档摘要。
     */
    fun collectSources(root: File): String = collect(root).text

    fun collect(root: File): Sources {
        val sb = StringBuilder()
        val refs = mutableListOf<String>()
        val memBudget = MAX_SOURCE_CHARS * 55 / 100
        val diaryBudget = MAX_SOURCE_CHARS * 25 / 100
        val kbBudget = MAX_SOURCE_CHARS * 20 / 100

        val layered = readMemoryLayered(root)
        var nUser = 0
        var nSession = 0
        var nProject = 0
        var nLog = 0
        if (layered.total > 0) {
            sb.appendLine("【长期记忆】")
            var used = 0
            // 顺序即优先级：用户事实 > 会话摘要 > 项目笔记 > 工作日志。
            // 预算耗尽时，先保住的永远是最稳定的那一类。
            fun emit(items: List<MemItem>): Int {
                var n = 0
                for (item in items) {
                    if (used >= memBudget) break
                    val line = "- " + item.content.replace(Regex("\\s+"), " ").take(220)
                    if (used + line.length > memBudget) break
                    sb.appendLine(line)
                    used += line.length + 1
                    if (refs.size < MAX_SOURCE_REFS) refs.add("m:" + item.id)
                    n++
                }
                return n
            }
            nUser = emit(layered.userFacts)
            nSession = emit(layered.sessions)
            nProject = emit(layered.projects)
            nLog = emit(layered.logs)
            sb.appendLine()
        }

        var diaryDays = 0
        val diary = readDiary(root)
        if (diary.isNotEmpty()) {
            sb.appendLine("【近期工作日记】")
            var used = 0
            for ((day, text) in diary) {
                if (used >= diaryBudget) break
                val body = text.take(800)
                sb.appendLine("## " + day)
                sb.appendLine(body)
                used += body.length
                diaryDays++
                if (refs.size < MAX_SOURCE_REFS) refs.add("d:" + day)
            }
            sb.appendLine()
        }

        var docCount = 0
        val docs = readKbDocs(root)
        if (docs.isNotEmpty()) {
            sb.appendLine("【已导入的资料（仅标题与摘要，用于判断用户关注的领域）】")
            var used = 0
            for (d in docs) {
                if (used >= kbBudget) break
                val head = d.text.replace(Regex("\\s+"), " ").take(KB_DOC_HEAD)
                val tagPart = if (d.tags.isEmpty()) "" else "（标签：" + d.tags.joinToString("、") + "）"
                val line = "- " + d.title + tagPart + "：" + head
                if (used + line.length > kbBudget) break
                sb.appendLine(line)
                used += line.length + 1
                docCount++
                if (refs.size < MAX_SOURCE_REFS) refs.add("k:" + d.id)
            }
            sb.appendLine()
        }

        val all = sb.toString().trim()
        val text = if (all.length > MAX_SOURCE_CHARS) all.take(MAX_SOURCE_CHARS) else all
        val summary = "记忆 " + (nUser + nSession + nProject + nLog) + " 条" +
                "（用户 " + nUser + " / 摘要 " + nSession + " / 项目 " + nProject + " / 日志 " + nLog + "）" +
                " · 日记 " + diaryDays + " 天 · 资料 " + docCount + " 份"
        return Sources(text, summary, refs)
    }

    /**
     * 记忆分桶。
     *
     * 旧实现按 createdAt 倒序取最近 60 条，等于「越早写的信息越容易被丢」，
     * 而姓名、职业、长期偏好恰恰是最早写的那批。现在按类别给独立配额。
     */
    private fun readMemoryLayered(root: File): Layered {
        val repo = net.xinkong.furagent.shared.memory.MemoryRepository
        val gov = net.xinkong.furagent.shared.memory.MemoryGovernance
        if (!repo.exists(root)) return Layered(emptyList(), emptyList(), emptyList(), emptyList())
        return try {
            val facts = mutableListOf<MemItem>()
            val sessions = mutableListOf<MemItem>()
            val projects = mutableListOf<MemItem>()
            val logs = mutableListOf<MemItem>()
            // 工程包 A：解析统一走 Repository，这里只做画像素材的分桶。
            repo.readAll(root)
                .filter { gov.isAllowed(it) }
                .forEach { rec ->
                    val item = MemItem(rec.id, rec.content, rec.createdAt)
                    when {
                        rec.sessionId.isNotBlank() -> sessions.add(item)
                        rec.content.startsWith("[项目]") -> projects.add(item)
                        rec.content.startsWith("[日志]") -> logs.add(item)
                        else -> facts.add(item)
                    }
                }
            Layered(
                // 用户事实按时间正序：前后矛盾时越晚的越靠后，材料里「后者为准」更容易被遵循
                userFacts = facts.sortedBy { it.createdAt }.take(QUOTA_USER_FACT),
                sessions = sessions.sortedByDescending { it.createdAt }.take(QUOTA_SESSION),
                projects = projects.sortedByDescending { it.createdAt }.take(QUOTA_PROJECT),
                logs = logs.sortedByDescending { it.createdAt }.take(QUOTA_LOG),
            )
        } catch (_: Exception) {
            Layered(emptyList(), emptyList(), emptyList(), emptyList())
        }
    }

    private fun readKbDocs(root: File): List<KnowledgeIndex.Doc> = try {
        KnowledgeIndex.readDocs(root).take(MAX_KB_DOCS)
    } catch (_: Exception) {
        emptyList()
    }

    private fun readDiary(root: File): List<Pair<String, String>> {
        val d = File(root, "diary")
        if (!d.isDirectory) return emptyList()
        val re = Regex("""^(\d{4}-\d{2}-\d{2})\.md$""")
        return (d.listFiles() ?: emptyArray())
            .filter { it.isFile && re.matches(it.name) }
            .sortedByDescending { it.name }
            .take(MAX_DIARY_DAYS)
            .mapNotNull { f ->
                val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { return@mapNotNull null }
                if (text.isBlank()) null else f.nameWithoutExtension to text
            }
    }

    // endregion

    // region 结构化画像与依据追溯

    fun structFile(root: File): File = File(root, STRUCT_FILE)

    /** 读取结构化画像。旧版本只有 md 时返回 null。 */
    fun readStructured(root: File): Structured? {
        val f = structFile(root)
        if (!f.isFile) return null
        return try {
            parseStructured(f.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 解析模型返回的 JSON 画像。
     *
     * 容忍代码块包裹与前后废话（模型经常不听「只输出 JSON」）；
     * 解析不出来返回 null，调用方退回纯文本路径，不会因为格式变化整层失效。
     */
    internal fun parseStructured(raw: String?): Structured? {
        if (raw.isNullOrBlank()) return null
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.removePrefix("```")
            s = s.substringAfter('\n', s)
            s = s.removeSuffix("```").trim()
        }
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val o = JSONObject(s.substring(start, end + 1))
            fun list(key: String): List<String> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i, "").trim().replace(Regex("\\s+"), " ")
                    if (t.isNotBlank()) out.add(t.take(120))
                }
                return out.take(8)
            }
            Structured(
                name = o.optString("name", "").trim().take(40),
                role = o.optString("role", "").trim().take(60),
                identity = list("identity"),
                stack = list("stack"),
                preferences = list("preferences"),
                style = list("style"),
                goals = list("goals"),
                avoid = list("avoid"),
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 把结构化画像渲染成与旧版一致的五段式 md（注入与展示都用它）。 */
    internal fun renderStructured(s: Structured): String {
        fun section(title: String, items: List<String>): String {
            val body = if (items.isEmpty()) "- 暂无" else items.joinToString("\n") { "- " + it }
            return title + "\n" + body
        }
        val identity = mutableListOf<String>()
        if (s.name.isNotBlank()) identity.add("称呼：" + s.name)
        if (s.role.isNotBlank()) identity.add("职业：" + s.role)
        identity.addAll(s.identity)
        val sb = StringBuilder()
        sb.appendLine(section("身份与称呼：", identity))
        sb.appendLine(section("技术背景与常用环境：", s.stack))
        sb.appendLine(section("偏好与习惯：", s.preferences))
        sb.appendLine(section("沟通风格：", s.style))
        sb.appendLine(section("长期目标与禁忌：", s.goals + s.avoid))
        val text = sb.toString().trim()
        return if (text.length > MAX_CHARS) text.take(MAX_CHARS) + "\n…（画像已截断）" else text
    }

    /**
     * 把 meta 里的 sourceRefs 还原成可读的「依据」列表。
     *
     * 记忆被删掉后对应项自动消失——画像里残留的结论会因此暴露出来，便于用户发现并纠正。
     */
    fun sourceDetail(root: File): List<String> {
        val refs = meta(root).sourceRefs
        if (refs.isEmpty()) return emptyList()
        val memories = try {
            // 工程包 A：统一走 Repository 解析，按 id 建索引。
            val repo = net.xinkong.furagent.shared.memory.MemoryRepository
            if (!repo.exists(root)) emptyMap() else
                repo.readAll(root).associate { it.id to it.content }
        } catch (_: Exception) {
            emptyMap()
        }
        val docs = try {
            KnowledgeIndex.readDocs(root).associate { it.id to it.title }
        } catch (_: Exception) {
            emptyMap()
        }
        return refs.mapNotNull { ref ->
            val kind = ref.substringBefore(':', "")
            val key = ref.substringAfter(':', "")
            when (kind) {
                "m" -> memories[key]?.let { "记忆 · " + it.replace(Regex("\\s+"), " ").take(160) }
                "d" -> "日记 · " + key
                "k" -> docs[key]?.let { "资料 · " + it }
                else -> null
            }
        }
    }

    // endregion

    private fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.removePrefix("```").substringAfter('\n', s).removeSuffix("```").trim()
        }
        val first = s.lineSequence().firstOrNull()?.trim().orEmpty()
        if (first.length < 24 &&
            (first.startsWith("好的") || first.startsWith("以下") || first.endsWith("：") ||
                first.startsWith("Sure", ignoreCase = true) || first.startsWith("Here is", ignoreCase = true) ||
                first.startsWith("Okay", ignoreCase = true) || first.endsWith(":"))
        ) {
            s = s.lineSequence().drop(1).joinToString("\n").trim()
        }
        s = s.replace(Regex("\n{3,}"), "\n\n").trim()
        return if (s.length > MAX_CHARS) s.take(MAX_CHARS) + "\n…（画像已截断）" else s
    }
}
