package net.xinkong.furagent.shared.util

import java.io.File

/**
 * 从消息正文里提取图片路径（双端共用）。
 *
 * 几乎逐字相同的实现（共 2 处）。现统一到这里。
 *
 * 提取三类：
 *  1. Markdown 图片：`![alt](path)`
 *  2. 独立成行的绝对路径（Unix `/` 开头或 Windows 盘符）
 * 3. 行内嵌的绝对路径（如工具返回“已生成图片：D:\a.png（12KB）”）
 *
 * 只返回本地已存在的文件。
 */
object ImagePathExtractor {

    private val IMAGE_EXT_REGEX = Regex(
        """\.(png|jpe?g|gif|webp|bmp)$""",
        RegexOption.IGNORE_CASE
    )

    private val WINDOWS_ABS = Regex("""^[A-Za-z]:[\\/]""")

    /**
     * 行内绝对路径：Windows 盘符（C:\...）或 Unix（/...）。
     * 允许路径里含中文（如 D:\图片\a.png），只排除空白与明显分隔符
     * （中文/英文括号、引号、逗号、分号、尖括号、竖线），
     * 避免把“已生成图片：D:\a.png（12KB）”里的括号也吃进去。
     */
    private val INLINE_ABS = Regex(
        """(?:[A-Za-z]:[\\/]|/)[^\s（）()\[\]{}<>"'`,;|、。]+?""" +
                """\.(?:png|jpe?g|gif|webp|bmp)""",
        RegexOption.IGNORE_CASE
    )

    /** 单次最多探测多少个候选路径：工具输出里塞满路径时不至于把文件系统打爆。 */
    private const val MAX_CANDIDATES = 24

    /** 远程 URL 整体抹掉，避免 https://x.com/a.png 被当成 "/x.com/a.png" 去探测本地盘。 */
    private val REMOTE_URL = Regex(
        """(?i)(?:https?|ftp|ws|wss|sse)://[^\s)）"'`<>]+"""
    )

    private data class Exists(val value: Boolean, val at: Long)

    /**
     * File.exists() 结果缓存。
     * true 长期有效；false 只留 15s —— 图片常常是 AI 刚生成的，
     * 把「不存在」永久缓存会导致后来生成的图片永远不显示。
     */
    private val existsCache = java.util.concurrent.ConcurrentHashMap<String, Exists>()
    private const val MISS_TTL_MS = 15_000L

    /** 只允许本地绝对路径 + 图片后缀，URL / UNC / 网络盘一律不碰文件系统。 */
    private fun isSafeLocal(p: String): Boolean {
        if (p.isBlank() || p.length > 512) return false
        if (p.contains("://")) return false
        if (p.startsWith("//") || p.startsWith("\\\\")) return false
        if (!IMAGE_EXT_REGEX.containsMatchIn(p)) return false
        return p.startsWith("/") || WINDOWS_ABS.containsMatchIn(p)
    }

    private fun existsCached(p: String): Boolean {
        val now = System.currentTimeMillis()
        val hit = existsCache[p]
        if (hit != null && (hit.value || now - hit.at < MISS_TTL_MS)) return hit.value
        val v = try {
            val f = File(p)
            f.exists() && f.isFile
        } catch (_: Exception) {
            false
        }
        if (existsCache.size > 2048) existsCache.clear()
        existsCache[p] = Exists(v, now)
        return v
    }

    fun extract(content: String): List<String> {
        if (content.isBlank()) return emptyList()
        // 远程 URL 先整体替换成空格；Markdown ![](https://...) 也就不再命中。
        val scan = REMOTE_URL.replace(content, " ")
        val out = linkedSetOf<String>()
        var probed = 0

        fun take(raw: String) {
            if (probed >= MAX_CANDIDATES) return
            val p = raw.trim().trim('`', '*', '"', '\'').removePrefix("file://")
            if (!isSafeLocal(p)) return
            probed++
            if (existsCached(p)) out.add(p)
        }

        // Markdown ![alt](path)：允许一层嵌套括号
        val mdRegex = Regex("""!\[[^\]]*]\(((?:[^()\s]|\([^()\s]*\))+)\)""")
        mdRegex.findAll(scan).forEach { m -> take(m.groupValues[1]) }

        // 独立成行的绝对路径
        scan.lineSequence().forEach { line -> take(line) }

        // 行内嵌的绝对路径（如「已生成图片：D:\a.png（12KB）」）
        scan.lineSequence().forEach { rawLine ->
            if (rawLine.isBlank()) return@forEach
            INLINE_ABS.findAll(rawLine).forEach { m -> take(m.value) }
        }

        return out.toList()
    }
}
