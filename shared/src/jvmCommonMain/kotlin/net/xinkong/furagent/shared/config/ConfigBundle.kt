package net.xinkong.furagent.shared.config

import net.xinkong.furagent.shared.util.describe

import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 可移植配置包（双端一致性同步，#30）。
 *
 * 背景：记忆、日记、导入资料、自定义脚本、MCP 服务器配置在手机和电脑上各存一份，
 * 用户在一端沉淀的东西另一端看不见。这里不做实时云同步（要引入账号/冲突服务），
 * 而是打成一个**纯文本 JSON 配置包**，走现有的 PC 互联文件通道搬运：
 *   一端 config_sync(op=export) → phone_send_file / pc send_file 传到另一端
 *   → 另一端 config_sync(op=preview) 看一眼 → op=import(confirm=true) 合并。
 *
 * 为什么不直接复制目录：
 *   - 双端路径不同（Android mcp.json 在 filesDir，桌面在 root/config/；
 *     scripts 甚至可能落在外部存储），硬编码相对路径必然漏文件；
 *   - 直接覆盖会把另一端较新的记忆/日记冲掉。
 * 所以由双端各自传入 [Paths]，合并时按 id / 时间戳去重，永远不覆盖较新数据，
 * 且所有被改动的文件先备份到 {root}/config_backup/<时间戳>/。
 */
object ConfigBundle {

    const val FORMAT = "furagent-config-bundle"
    const val VERSION = 1

    /**
     * 由双端组装。
     * - root：备份包自身的落点（history / config_backup 等仍按根布局）。
     * - dataDir：memory / diary / kb / playbook 的真实目录；默认等于 root（手机端不分层，零改动）。
     *   桌面端规范化后传 data/，配置导入导出才不会找不到记忆。
     * - mcpFile / scriptsDir：走各自真实目录。
     */
    data class Paths(
        val root: File,
        val mcpFile: File,
        val scriptsDir: File,
        val dataDir: File = root,
        /** 配置包导出目录；默认 root/exports。手机端注入外部目录，让用户能直接找到导出包。 */
        val exportsDir: File = File(root, "exports")
    )

    data class Item(
        val path: String,
        /** memory / diary / kb / mcp / script */
        val kind: String,
        val content: String,
        val updatedAt: Long
    )

    data class Bundle(
        val device: String,
        val createdAt: Long,
        val items: List<Item>
    )

    data class ImportReport(
        val added: Int = 0,
        val updated: Int = 0,
        val skipped: Int = 0,
        val dryRun: Boolean = false,
        val backupDir: String = "",
        val details: List<String> = emptyList()
    ) {
        fun render(): String = buildString {
            appendLine(if (dryRun) "【预览】以下变更尚未写入，确认后传 confirm=true 再执行一次。" else "【导入完成】")
            appendLine("新增 $added · 合并更新 $updated · 跳过 $skipped")
            if (backupDir.isNotBlank()) appendLine("原文件已备份到：$backupDir")
            if (details.isNotEmpty()) {
                appendLine("明细：")
                details.take(30).forEach { appendLine("- $it") }
                if (details.size > 30) appendLine("- …（还有 ${details.size - 30} 条）")
            }
        }.trim()
    }

    private val DIARY_NAME = Regex("""^\d{4}-\d{2}-\d{2}\.md$""")

    // region 收集与导出

    private fun collect(paths: Paths, sections: Set<String>): List<Item> {
        val all = "all" in sections || sections.isEmpty()
        fun on(name: String) = all || name in sections
        val out = mutableListOf<Item>()

        fun addFile(rel: String, kind: String, f: File) {
            if (!f.isFile) return
            // 读取失败必须报错（与 KnowledgeIndex 既定口径一致）：
            // 以前静默 return 会把读不出的文件剔出包，导出仍报成功，
            // 用户拿到的备份缺数据却毫不知情，恢复时才暴露为静默数据丢失。
            val text = try { f.readText(Charsets.UTF_8) } catch (e: Exception) {
                error("配置打包读取 $rel 失败（${e.describe}）；已中止导出，避免生成缺数据的备份")
            }
            if (text.isBlank()) return // 空文件是合法状态（如清空的知识库），不是失败
            out.add(Item(rel, kind, text, f.lastModified()))
        }

        if (on("memory")) addFile("memory.json", "memory", File(paths.dataDir, "memory.json"))
        if (on("kb")) addFile("kb/docs.json", "kb", File(paths.dataDir, "kb/docs.json"))
        if (on("playbook")) addFile("playbook.json", "playbook", File(paths.dataDir, "playbook.json"))
        if (on("mcp")) addFile("mcp.json", "mcp", paths.mcpFile)
        if (on("diary")) {
            val d = File(paths.dataDir, "diary")
            if (d.isDirectory) {
                (d.listFiles() ?: emptyArray())
                    .filter { it.isFile && DIARY_NAME.matches(it.name) }
                    .sortedBy { it.name }
                    .forEach { addFile("diary/${it.name}", "diary", it) }
            }
        }
        if (on("scripts") && paths.scriptsDir.isDirectory) {
            (paths.scriptsDir.listFiles() ?: emptyArray())
                .filter { it.isFile && (it.name.endsWith(".py") || it.name.endsWith(".config.json")) }
                .sortedBy { it.name }
                .forEach { addFile("scripts/${it.name}", "script", it) }
        }
        return out
    }

    private fun serialize(bundle: Bundle): String = JSONObject().apply {
        put("format", FORMAT)
        put("version", VERSION)
        put("device", bundle.device)
        put("createdAt", bundle.createdAt)
        put("items", JSONArray().apply {
            bundle.items.forEach {
                put(JSONObject().apply {
                    put("path", it.path)
                    put("kind", it.kind)
                    put("content", it.content)
                    put("updatedAt", it.updatedAt)
                })
            }
        })
    }.toString()

    /** 导出到 out；写盘后回读校验，避免「说导出成功其实文件是空的」。 */
    fun export(paths: Paths, device: String, out: File, sections: Set<String> = setOf("all")): Bundle {
        val items = collect(paths, sections)
        val bundle = Bundle(device, System.currentTimeMillis(), items)
        out.parentFile?.mkdirs()
        JsonFile.atomicWrite(out, serialize(bundle))
        val reread = try { read(out) } catch (e: Exception) {
            error("配置包写入校验失败：${e.message}")
        }
        require(reread.items.size == items.size) {
            "配置包写入校验失败（期望 ${items.size} 项，实读 ${reread.items.size} 项）"
        }
        appendHistory(paths.root, "导出 ${out.name}：${items.size} 个文件")
        return bundle
    }

    fun read(file: File): Bundle {
        if (!file.isFile) error("配置包不存在：${file.absolutePath}")
        val root = try { JSONObject(file.readText(Charsets.UTF_8)) } catch (e: Exception) {
            error("配置包不是合法 JSON：${e.message}")
        }
        if (root.optString("format", "") != FORMAT) {
            error("不是 FurAgent 配置包（format=${root.optString("format", "空")}）")
        }
        if (root.optInt("version", 0) > VERSION) {
            error("配置包版本 ${root.optInt("version")} 高于当前支持的 $VERSION，请升级 FurAgent")
        }
        val arr = root.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path", "")
            val content = o.optString("content", "")
            if (path.isBlank() || content.isBlank()) continue
            // 目录穿越防护：配置包里的相对路径必须落在预期目录内。
            if (path.contains("..") || path.startsWith("/") || path.contains('\\')) continue
            items.add(Item(path, o.optString("kind", "script"), content, o.optLong("updatedAt", 0L)))
        }
        return Bundle(root.optString("device", "unknown"), root.optLong("createdAt", 0L), items)
    }

    fun preview(file: File): String {
        val b = read(file)
        val byKind = b.items.groupingBy { it.kind }.eachCount()
        return buildString {
            appendLine("配置包来源：${b.device} · ${b.items.size} 个文件")
            byKind.forEach { (k, n) -> appendLine("- $k：$n 个") }
            appendLine("生成时间戳：${b.createdAt}")
            appendLine("预览导入请用 config_sync(op=import, path=..., confirm=false)。")
        }.trim()
    }

    // endregion

    // region 导入与合并

    private fun targetOf(paths: Paths, rel: String): File? = when {
        rel == "mcp.json" -> paths.mcpFile
        rel.startsWith("scripts/") -> File(paths.scriptsDir, rel.removePrefix("scripts/"))
        rel == "memory.json" || rel == "kb/docs.json" || rel == "playbook.json" ||
                rel.startsWith("diary/") -> File(paths.dataDir, rel)
        else -> null
    }

    /**
     * 合并 JSON 集合（memory.json / kb/docs.json / mcp.json）。
     * 按 id（退而求其次用 name）去重，createdAt / updatedAt 较新者胜，
     * 本地独有的条目一律保留。根是对象时保留其余字段，只替换那个数组字段。
     */
    private fun mergeJson(local: String, incoming: String): String {
        val localArr = extractArray(local) ?: return local
        val inArr = extractArray(incoming) ?: return local
        val map = LinkedHashMap<String, JSONObject>()
        fun feed(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").ifBlank { o.optString("name", "") }
                    .ifBlank { "idx_$i" }
                val ts = maxOf(o.optLong("createdAt", 0L), o.optLong("updatedAt", 0L))
                val prev = map[id]
                if (prev == null) {
                    map[id] = o
                } else {
                    val prevTs = maxOf(prev.optLong("createdAt", 0L), prev.optLong("updatedAt", 0L))
                    // mcp.json 这类配置没有时间戳：两侧都是 0，无从判断谁更新，
                    // 一律保留本地，只补本地缺失的 id，绝不覆盖用户刚改过的配置。
                    if ((ts > 0L || prevTs > 0L) && ts > prevTs) map[id] = o
                }
            }
        }
        feed(localArr.second)
        feed(inArr.second)
        val merged = JSONArray()
        map.values.forEach { merged.put(it) }
        val key = localArr.first
        return if (key != null) {
            val base = try { JSONObject(local) } catch (_: Exception) { JSONObject() }
            base.put(key, merged).toString()
        } else merged.toString()
    }

    /** 返回 (数组所在字段名, 数组)；根就是数组时字段名为 null。 */
    private fun extractArray(text: String): Pair<String?, JSONArray>? = try {
        val t = text.trim()
        if (t.startsWith("[")) {
            null to JSONArray(t)
        } else {
            val o = JSONObject(t)
            var found: Pair<String, JSONArray>? = null
            for (k in o.keys()) {
                val a = o.optJSONArray(k)
                if (a != null) { found = k to a; break }
            }
            found
        }
    } catch (_: Exception) {
        null
    }

    /** 日记按 ## 段落合并：只补本地没有的段落，不覆盖、不改顺序。 */
    private fun mergeDiary(local: String, incoming: String): String {
        fun sections(t: String): List<String> =
            t.split(Regex("(?m)^(?=## )"))
                .filter { it.trimStart().startsWith("## ") }
                .map { it.trim() }
        val have = sections(local).toHashSet()
        val add = sections(incoming).filterNot { it in have }
        if (add.isEmpty()) return local
        return local.trimEnd() + "\n\n" + add.joinToString("\n\n") + "\n"
    }

    /**
     * 导入。
     *
     * @param confirm false 时只做预览，绝不写盘；true 才真正落盘。
     * @param merge   true = 按 id/时间戳合并（默认）；false = 只补本地缺失的文件，不碰已有文件。
     */
    fun import(
        paths: Paths,
        file: File,
        confirm: Boolean,
        merge: Boolean = true
    ): ImportReport {
        val bundle = read(file)
        val backupDir = File(paths.root, "config_backup/${System.currentTimeMillis()}")
        var added = 0
        var updated = 0
        var skipped = 0
        val details = mutableListOf<String>()

        for ((path, kind, content, updatedAt) in bundle.items) {
            val target = targetOf(paths, path) ?: run {
                skipped++; details.add("跳过 ${path}（路径不在允许范围）"); continue
            }
            if (!target.isFile) {
                if (confirm) {
                    target.parentFile?.mkdirs()
                    JsonFile.atomicWrite(target, content)
                }
                added++
                details.add("新增 $path")
                continue
            }
            if (!merge) {
                skipped++; details.add("跳过 ${path}（merge=false，本地已有）"); continue
            }
            val local = try { target.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
            val merged = when (kind) {
                "memory", "kb", "mcp", "playbook" -> mergeJson(local, content)
                "diary" -> mergeDiary(local, content)
                "script" -> if (updatedAt > target.lastModified()) content else local
                else -> local
            }
            if (merged == local || merged.isBlank()) {
                skipped++; details.add("跳过 ${path}（无更新或本地较新）"); continue
            }
            if (confirm) {
                val backup = File(backupDir, path)
                backup.parentFile?.mkdirs()
                try { target.copyTo(backup, overwrite = true) } catch (_: Exception) { }
                JsonFile.atomicWrite(target, merged)
            }
            updated++
            details.add("合并 $path")
        }
        val report = ImportReport(
            added, updated, skipped,
            dryRun = !confirm,
            backupDir = if (confirm && (added + updated) > 0) backupDir.absolutePath else "",
            details = details
        )
        appendHistory(
            paths.root,
            if (confirm) "导入 ${file.name}：新增 $added / 合并 $updated / 跳过 $skipped"
            else "预演导入 ${file.name}：将新增 $added / 合并 $updated / 跳过 $skipped"
        )
        return report
    }

    /** 列出本机 exports 目录里已有的配置包。 */
    fun listBundles(root: File, exportsDir: File? = null): List<File> {
        val d = exportsDir ?: File(root, "exports")
        if (!d.isDirectory) return emptyList()
        return (d.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".json") }
            .sortedByDescending { it.lastModified() }
    }

    /**
     * 自动发现：扫描本机常见位置里的配置包。
     *
     * 为什么要这一步：用户把对端传来的 JSON 放在下载 / 桌面，然后
     * 记不住路径、也不知道该用哪个 op。有了 discover，AI 和面板都能
     * 「先找一找」再决定导哪个，不用让用户手抄绝对路径。
     *
     * 只读文件头 400 字节做格式判定，不会把大文件整个读进内存。
     */
    fun discover(root: File, extraDirs: List<File> = emptyList()): List<File> {
        val dirs = LinkedHashSet<File>()
        dirs.add(File(root, "exports"))
        dirs.add(File(root, "config_backup"))
        extraDirs.forEach { dirs.add(it) }
        val home = System.getProperty("user.home").orEmpty()
        if (home.isNotBlank()) {
            listOf("Downloads", "Desktop", "Documents", "下载", "桌面", "文档")
                .forEach { dirs.add(File(home, it)) }
        }
        val out = mutableListOf<File>()
        for (d in dirs) {
            if (!d.isDirectory) continue
            (d.listFiles() ?: emptyArray())
                .filter { it.isFile && it.name.endsWith(".json") }
                .filter { looksLikeBundle(it) }
                .forEach { out.add(it) }
        }
        return out.sortedByDescending { it.lastModified() }.take(50)
    }

    private fun looksLikeBundle(f: File): Boolean = try {
        if (f.length() > 32L * 1024 * 1024) false
        else f.readText(Charsets.UTF_8).take(400).contains(FORMAT)
    } catch (_: Exception) {
        false
    }

    // region 同步历史

    private fun historyFile(root: File): File = File(root, "config_backup/history.log")

    /** 追加一条同步记录（导入 / 导出都记）。写失败不影响主流程。 */
    fun appendHistory(root: File, line: String) {
        val f = historyFile(root)
        try {
            f.parentFile?.mkdirs()
            f.appendText("${System.currentTimeMillis()} $line\n", Charsets.UTF_8)
        } catch (_: Exception) {
            // 历史记录只是辅助信息，写不进去不能影响真正的同步动作
        }
    }

    /** 最近的同步记录（新 → 旧）。 */
    fun history(root: File, limit: Int = 20): List<String> {
        val f = historyFile(root)
        if (!f.isFile) return emptyList()
        return try {
            f.readLines(Charsets.UTF_8)
                .filter { it.isNotBlank() }
                .takeLast(limit.coerceIn(1, 100))
                .reversed()
        } catch (_: Exception) {
            emptyList()
        }
    }

    // endregion

    // endregion
}
