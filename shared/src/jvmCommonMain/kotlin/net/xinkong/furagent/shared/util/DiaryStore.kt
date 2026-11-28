package net.xinkong.furagent.shared.util

import java.io.File

/**
 * 工作日记存储。
 *
 * 设计对齐 WorkBuddy 的分层记忆：**按天一篇**，一天内多次写入是追加，
 * 不做覆盖。这样既能「今天做了什么」一目了然，也不会因为 AI 一天写十次
 * 就把早期记录冲掉。
 *
 * 目录结构：
 * ```
 * {root}/diary/2026-11-15.md
 * {root}/diary/2026-11-14.md
 * ```
 *
 * 单篇格式：
 * ```
 * # 2026-11-15 星期日 工作日记
 *
 * ## 16:38 · 修复双端大文件传输
 * - 标签：传输、Android
 *
 * 正文……
 * ```
 *
 * 为什么单独存文件而不是塞进 memory.json：
 *  - 日记会持续增长，塞进记忆会污染 system prompt 且无限膨胀；
 *  - 按天分文件，AI 只读需要的日期，检索成本恒定；
 *  - 用户可以直接用文件管理器 / 编辑器打开查看。
 */
object DiaryStore {

    private const val DIR_NAME = "diary"
    private const val MAX_TITLE = 60
    private const val MAX_CONTENT = 8000

    private val writeLock = Any()

    // 正文缓存：日记页搜索每次按键都会对全部日期做 raw()/listDays()，
    // 逐文件 readText + 两条正则在 UI 线程上很慢。这里按 (mtime,size) 签名缓存，
    // 命中就不再读盘/解析；写操作同步更新，外部改动靠签名变化失效。
    private data class CachedText(val mtime: Long, val size: Long, val text: String)
    private val textCache = java.util.concurrent.ConcurrentHashMap<String, CachedText>()

    private fun readCached(f: File): String {
        if (!f.isFile) return ""
        val key = f.absolutePath
        val mtime = f.lastModified()
        val size = f.length()
        val hit = textCache[key]
        if (hit != null && hit.mtime == mtime && hit.size == size) return hit.text
        val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
        textCache[key] = CachedText(mtime, size, text)
        return text
    }

    private fun invalidate(f: File) { textCache.remove(f.absolutePath) }

    data class WriteResult(
        val date: String,
        val path: String,
        /** 本篇是今天第几条 */
        val indexInDay: Int,
        val totalChars: Int
    )

    data class DiaryDay(
        val date: String,
        val entries: Int,
        val preview: String
    )

    fun dir(root: File): File = File(root, DIR_NAME)

    fun fileOf(root: File, date: String): File = File(dir(root), "$date.md")

    /**
     * 追加一条日记。
     *
     * @param title 一句话标题（必填，过长的会截断）
     * @param content 正文（必填）
     * @param tags 标签，便于以后按主题检索
     * @param sessionId 来源会话 id（可选，便于回溯）
     */
    fun write(
        root: File,
        title: String,
        content: String,
        tags: List<String> = emptyList(),
        sessionId: String = "",
        timeMillis: Long = System.currentTimeMillis()
    ): WriteResult {
        val cleanTitle = title.trim().replace('\n', ' ').take(MAX_TITLE).ifBlank { "工作记录" }
        val body = content.trim().take(MAX_CONTENT)
        require(body.isNotBlank()) { "日记正文不能为空" }

        val date = DateFormats.formatDate(timeMillis)
        val d = dir(root)
        if (!d.isDirectory && !d.mkdirs()) {
            error("无法创建日记目录：${d.absolutePath}")
        }
        val f = fileOf(root, date)

        val entry = StringBuilder()
        entry.append("## ").append(DateFormats.formatTimeShort(timeMillis))
            .append(" · ").append(cleanTitle).append('\n')
        if (tags.isNotEmpty()) {
            entry.append("- 标签：").append(tags.joinToString("、")).append('\n')
        }
        if (sessionId.isNotBlank()) {
            entry.append("- 会话：").append(sessionId).append('\n')
        }
        entry.append('\n').append(body).append("\n\n")

        synchronized(writeLock) {
            try {
                if (!f.exists()) {
                    val header = "# $date ${weekdayCn(timeMillis)} 工作日记\n\n"
                    f.writeText(header, Charsets.UTF_8)
                }
                f.appendText(entry.toString(), Charsets.UTF_8)
            } catch (e: Exception) {
                error("写入日记失败：${e.message ?: e.javaClass.simpleName}")
            }
            val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
            textCache[f.absolutePath] = CachedText(f.lastModified(), f.length(), text)
            val count = Regex("(?m)^## ").findAll(text).count()
            return WriteResult(date, f.absolutePath, count, text.length)
        }
    }

    /**
     * 读取日记。
     *
     * @param date 指定日期 yyyy-MM-dd；为空则读最近 [days] 天
     * @param keyword 只返回包含该关键词的条目（按 ## 分段过滤）
     */
    fun read(
        root: File,
        date: String? = null,
        keyword: String? = null,
        days: Int = 1,
        maxChars: Int = 20_000
    ): String {
        val files = if (!date.isNullOrBlank()) {
            listOf(fileOf(root, date.trim())).filter { it.isFile }
        } else {
            allDayFiles(root).take(days.coerceIn(1, 60))
        }
        if (files.isEmpty()) return ""

        val sb = StringBuilder()
        for (f in files) {
            var text = readCached(f)
            if (text.isBlank()) continue
            if (!keyword.isNullOrBlank()) text = filterSections(text, keyword)
            if (text.isBlank()) continue
            sb.append(text.trimEnd()).append("\n\n")
            if (sb.length >= maxChars) break
        }
        val out = sb.toString().trim()
        if (out.length <= maxChars) return out
        // 硬切会断在半句：回退到 maxChars 之前最后一个完整的 ## 条目边界。
        val window = out.take(maxChars)
        val cut = window.lastIndexOf("\n## ")
        val safe = if (cut > maxChars / 2) window.substring(0, cut) else window
        val kept = safe.substringBeforeLast("\n\n").trim()
        return (kept.ifBlank { safe.trim() }) + "\n（后续条目因篇幅省略，可按日期/关键词再读）"
    }

    /** 列出有日记的日期（新 → 旧）。 */
    fun listDays(root: File, limit: Int = 30): List<DiaryDay> {
        return allDayFiles(root).take(limit.coerceIn(1, 365)).mapNotNull { f ->
            val text = readCached(f)
            if (text.isBlank()) return@mapNotNull null
            val date = f.nameWithoutExtension
            val entries = Regex("(?m)^## ").findAll(text).count()
            val preview = Regex("(?m)^## (.+)$").find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            DiaryDay(date, entries, preview)
        }
    }

    /** 读某天日记的原始全文（编辑器用，不做 trim / 过滤 / 截断）。 */
    fun raw(root: File, date: String): String = readCached(fileOf(root, date))

    /** 整体覆盖某天日记（编辑器即时保存用）；目录不存在会自动建，写盘走临时文件。 */
    fun overwrite(root: File, date: String, content: String) {
        val d = dir(root)
        if (!d.isDirectory && !d.mkdirs()) error("无法创建日记目录：${d.absolutePath}")
        synchronized(writeLock) {
            val tmp = File(d, "$date.md.tmp")
            val target = fileOf(root, date)
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
            invalidate(target)
        }
    }

    /**
     * 取最近几天日记的摘要，注入 system prompt，让 AI 知道「昨天做到哪」。
     *
     * 按 `## ` 条目取舍（一条 = 一次完整的工作记录），从最新往前整段取：
     * 放不下就整条跳过，**绝不用 takeLast 从半句切开**——旧实现
     * `"…" + takeLast(900)` 会把第一条从中间截断，喂给模型一段残缺上下文。
     */
    fun recentForPrompt(root: File, days: Int = 2, maxCharsPerDay: Int = 900): String {
        val files = allDayFiles(root).take(days.coerceIn(1, 7))
        if (files.isEmpty()) return ""
        val sb = StringBuilder()
        for (f in files) {
            val text = readCached(f)
            if (text.isBlank()) continue
            // 按 ## 分段，每段是一条完整日记；日期标题行单独保留作为分隔。
            val parts = text.split(Regex("(?m)^(?=## )"))
            val dayTitle = parts.firstOrNull { !it.trimStart().startsWith("## ") }?.trim().orEmpty()
            val entries = parts.filter { it.trimStart().startsWith("## ") }
            var dayUsed = if (dayTitle.isNotBlank()) dayTitle.length + 2 else 0
            val keptEntries = mutableListOf<String>()
            // 从最新（末尾）往前取完整条目。
            for (entry in entries.asReversed()) {
                val e = entry.trim()
                if (dayUsed + e.length + 2 > maxCharsPerDay) continue
                keptEntries.add(0, e)
                dayUsed += e.length + 2
            }
            if (keptEntries.isEmpty()) continue
            val dayBlock = buildString {
                if (dayTitle.isNotBlank()) append(dayTitle).append("\n\n")
                append(keptEntries.joinToString("\n\n"))
            }
            if (sb.isNotBlank()) sb.append("\n\n")
            sb.append(dayBlock)
        }
        return sb.toString().trim()
    }

    // 内部

    private fun allDayFiles(root: File): List<File> {
        val d = dir(root)
        if (!d.isDirectory) return emptyList()
        val re = Regex("""^\d{4}-\d{2}-\d{2}\.md$""")
        return (d.listFiles() ?: emptyArray())
            .filter { it.isFile && re.matches(it.name) }
            .sortedByDescending { it.name }
    }

    /** 按 `## ` 分段，只保留含关键词的段（保留文件头）。 */
    private fun filterSections(text: String, keyword: String): String {
        val parts = text.split(Regex("(?m)^(?=## )"))
        if (parts.isEmpty()) return ""
        val head = parts.first().takeIf { !it.trimStart().startsWith("## ") }.orEmpty()
        val matched = parts.filter { it.trimStart().startsWith("## ") && it.contains(keyword, true) }
        if (matched.isEmpty()) return ""
        return (head.trimEnd() + "\n\n" + matched.joinToString("")).trim()
    }

    private fun weekdayCn(millis: Long): String =
        try { DateFormats.formatDateWeekday(millis).substringAfter(' ', "") } catch (_: Exception) { "" }
}
