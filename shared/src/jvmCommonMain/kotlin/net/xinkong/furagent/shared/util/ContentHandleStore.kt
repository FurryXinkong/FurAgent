package net.xinkong.furagent.shared.util

import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 内容句柄（$v1 / $v2 / ...）：让模型用短引用代替复述大段内容。
 *
 * 设计（与 v4 规格一致）：
 *  - **不裁**：工具返回值照原样给模型看，句柄只是额外附在末尾的一个「别名」。
 *  - **省输出**：模型复制/搬运时输出 `$v1`，由本类在参数解析层展开成原文。
 *  - **防遗忘**：句柄带描述，`handle(op=info)` 返回描述（几十 token），要全文才 `handle(op=read)`。
 *
 * 生命周期：
 *  - 调用 [init] 后每个句柄落盘为 `<dir>/<id>.json`，进程重启时 [loadAll] 自动恢复。
 *    未调用 [init] 时为纯内存（测试/无持久化环境）。
 *  - [TTL_MS] 内未被访问的句柄失效；[MAX_ENTRIES] 上限按最近访问时间 LRU 淘汰，淘汰同时删文件。
 *  - 可选 session 隔离：传非空 sessionId 时只能看到同会话句柄；
 *    空串表示不隔离（Android 端当前没有贯穿的会话 id，走此路径）。
 */
object ContentHandleStore {

    /** 一份被记住的内容。 */
    data class Entry(
        val id: String,
        /** 归属会话；空串表示不隔离。 */
        val sessionId: String,
        /** 原文。 */
        val content: String,
        val bytes: Int,
        val lines: Int,
        /** 首行非空内容的前 80 字符，供模型判断这是什么。 */
        val preview: String,
        val sourceTool: String,
        val sourceParam: String,
        val createdAt: Long,
        /** 最近一次被 resolve/describe 的时间，用于 LRU 与 TTL。 */
        @Volatile var lastAccessAt: Long
    )

    /** 参数展开结果：成功带展开后的 args，失败带可直接回给模型的英文错误。 */
    data class ExpandResult(val args: JSONObject, val error: String? = null) {
        val ok: Boolean get() = error == null
    }

    /** 低于该字节数的返回值不分配句柄：太小，省不了多少，还白占内存。 */
    const val MIN_BYTES_FOR_HANDLE = 4096

    /** 句柄表上限：超出后按最近访问时间淘汰最旧的。 */
    const val MAX_ENTRIES = 64

    /** 句柄闲置超过该时长即失效（30 分钟）。 */
    const val TTL_MS = 30L * 60 * 1000

    /**
     * 参数级白名单：只有列出的工具的指定参数允许传句柄。
     *
     * 粒度必须是参数而不是整个工具 —— 例如 write_file 只允许 content，
     * path 传 `$v1` 会被当成字面路径，绝不展开。
     */
    val HANDLE_PARAMS: Map<String, Set<String>> = mapOf(
        "write_file" to setOf("content"),
        "file_op" to setOf("content"),
    )

    private val counter = AtomicInteger(0)
    private val entries = ConcurrentHashMap<String, Entry>()

    /** 落盘目录；null 表示纯内存。 */
    @Volatile private var storeDir: File? = null

    /** 完整匹配 $v + 数字。用普通字符串拼接避免 raw string 的 $ 模板问题。 */
    private val HANDLE_RE = Regex("^\\\$v\\d+\$")

    /**
     * 初始化持久化目录并在进程启动时恢复已有句柄。
     *
     * @param baseDir 数据根目录（内部会建 content_handles 子目录）；传 null 退回纯内存。
     *                两端都应在启动时调用一次。
     */
    fun init(baseDir: File?) {
        storeDir = baseDir?.let { File(it, "content_handles").apply { mkdirs() } }
        entries.clear()
        // 让自增 id 从已有句柄之后继续，避免重启后与旧 id 撞车。
        counter.set(highestExistingIndex())
        loadAll()
    }

    /**
     * 记住一段内容并返回句柄；内容太小时返回 null（调用方保持原输出）。
     */
    fun register(
        content: String,
        sourceTool: String,
        sourceParam: String = "",
        sessionId: String = ""
    ): Entry? {
        if (content.isBlank()) return null
        val bytes = content.toByteArray(Charsets.UTF_8).size
        if (bytes < MIN_BYTES_FOR_HANDLE) return null
        val now = System.currentTimeMillis()
        val entry = Entry(
            id = "\$v" + counter.incrementAndGet(),
            sessionId = sessionId,
            content = content,
            bytes = bytes,
            lines = content.count { it == '\n' } + if (content.endsWith("\n")) 0 else 1,
            preview = content.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(80) ?: "",
            sourceTool = sourceTool,
            sourceParam = sourceParam,
            createdAt = now,
            lastAccessAt = now
        )
        entries[entry.id] = entry
        persist(entry)
        trim()
        return entry
    }

    /**
     * 把一段较大的工具输出登记为句柄，并在末尾追加一行注解。
     * 内容本身原样返回 —— 不裁，模型仍能看全文。
     */
    fun annotateIfLarge(
        output: String,
        toolName: String,
        argsJson: String = "",
        sessionId: String = ""
    ): String {
        if (toolName == "handle") return output
        // 已经带注解（例如重复注入）就不再叠一层，保持输出干净。
        if (output.contains("[handle \$v")) return output
        val entry = register(output, toolName, sourceParamOf(argsJson), sessionId) ?: return output
        return output + "\n\n" + annotation(entry)
    }

    /** 句柄注解行（英文，随工具结果一起进上下文）。 */
    fun annotation(entry: Entry): String {
        val src = if (entry.sourceParam.isNotBlank()) "${entry.sourceTool}:${entry.sourceParam}" else entry.sourceTool
        return "[handle ${entry.id} · $src · ${entry.lines} lines · ${entry.bytes} bytes · ${entry.preview}]"
    }

    /** resolve 句柄原文；不存在、过期或不属于该会话时返回 null。 */
    fun resolve(id: String, sessionId: String = ""): String? {
        val key = id.trim()
        var e = entries[key]
        if (e == null) {
            e = loadFromDisk(key) ?: return null
            entries[key] = e
            trim()
        }
        if (isExpired(e)) {
            entries.remove(key)
            deleteFile(key)
            return null
        }
        if (sessionId.isNotBlank() && e.sessionId != sessionId) return null
        e.lastAccessAt = System.currentTimeMillis()
        return e.content
    }

    /** 句柄描述（不含全文），供 handle(op=info)。 */
    fun describe(id: String, sessionId: String = ""): String? {
        val e = visible(id, sessionId) ?: return null
        e.lastAccessAt = System.currentTimeMillis()
        return format(e)
    }

    /** 所有有效句柄的描述。 */
    fun list(sessionId: String = ""): List<Entry> {
        trim()
        return entries.values
            .filter { sessionId.isBlank() || it.sessionId == sessionId }
            .sortedBy { it.createdAt }
    }

    /** 清空整表；传非空 sessionId 时只清该会话。 */
    fun clear(sessionId: String = "") {
        if (sessionId.isBlank()) {
            val ids = entries.keys.toList()
            entries.clear()
            ids.forEach { deleteFile(it) }
            storeDir?.listFiles()?.forEach { it.delete() }
        } else {
            entries.values.filter { it.sessionId == sessionId }.forEach {
                entries.remove(it.id)
                deleteFile(it.id)
            }
        }
    }

    /**
     * 对工具参数做句柄展开。
     *
     * 规则：
     *  - 只处理 [HANDLE_PARAMS] 里该工具列出的参数；
     *  - 值 trim 后完整匹配 `$vN` 才展开，其余原样保留；
     *  - 句柄不存在/过期/跨会话时返回英文错误，不静默失败；
     *  - 不递归展开。
     */
    fun expandArgs(toolName: String, args: JSONObject, sessionId: String = ""): ExpandResult {
        val params = HANDLE_PARAMS[toolName] ?: return ExpandResult(args)
        var out: JSONObject = args
        var changed = false
        for (p in params) {
            if (!args.has(p)) continue
            val raw = args.opt(p)
            if (raw !is String) continue
            val key = raw.trim()
            if (!HANDLE_RE.matches(key)) continue
            val content = resolve(key, sessionId)
                ?: return ExpandResult(
                    args,
                    "Handle $key is not available (expired, or belongs to another session). " +
                        "Re-read the source content, then use the new handle."
                )
            if (!changed) {
                out = JSONObject(args.toString())
                changed = true
            }
            out.put(p, content)
        }
        return ExpandResult(out)
    }

    // 内部实现

    private fun visible(id: String, sessionId: String): Entry? {
        val key = id.trim()
        var e = entries[key]
        if (e == null) {
            e = loadFromDisk(key) ?: return null
            entries[key] = e
        }
        if (isExpired(e)) {
            entries.remove(key)
            deleteFile(key)
            return null
        }
        if (sessionId.isNotBlank() && e.sessionId != sessionId) return null
        return e
    }

    private fun isExpired(e: Entry): Boolean =
        System.currentTimeMillis() - e.lastAccessAt > TTL_MS

    /** 先清过期，再按最近访问时间淘汰到上限以内；淘汰同时删文件。 */
    private fun trim() {
        val now = System.currentTimeMillis()
        entries.values
            .filter { now - it.lastAccessAt > TTL_MS }
            .map { it.id }
            .forEach {
                entries.remove(it)
                deleteFile(it)
            }
        if (entries.size <= MAX_ENTRIES) return
        synchronized(entries) {
            while (entries.size > MAX_ENTRIES) {
                val oldest = entries.values.minByOrNull { it.lastAccessAt } ?: break
                entries.remove(oldest.id)
                deleteFile(oldest.id)
            }
        }
    }

    private fun format(e: Entry): String {
        val src = if (e.sourceParam.isNotBlank()) "${e.sourceTool}:${e.sourceParam}" else e.sourceTool
        return "${e.id} · $src · ${e.lines} lines · ${e.bytes} bytes\npreview: ${e.preview}"
    }

    /** 从参数 JSON 里猜一个「来源标识」，用于句柄描述（path 优先，其次 url / op）。 */
    private fun sourceParamOf(argsJson: String): String {
        if (argsJson.isBlank()) return ""
        return try {
            val o = JSONObject(argsJson)
            o.optString("path").ifBlank { o.optString("url") }
                .ifBlank { o.optString("op") }
                .ifBlank { o.optString("file") }
        } catch (_: Exception) {
            ""
        }
    }

    // 持久化

    private fun fileFor(id: String): File? = storeDir?.let { File(it, "$id.json") }

    private fun persist(e: Entry) {
        if (storeDir == null) return
        runCatching {
            val o = JSONObject().apply {
                put("id", e.id)
                put("sessionId", e.sessionId)
                put("content", e.content)
                put("bytes", e.bytes)
                put("lines", e.lines)
                put("preview", e.preview)
                put("sourceTool", e.sourceTool)
                put("sourceParam", e.sourceParam)
                put("createdAt", e.createdAt)
                put("lastAccessAt", e.lastAccessAt)
            }
            fileFor(e.id)?.writeText(o.toString(), Charsets.UTF_8)
        }
    }

    private fun deleteFile(id: String) {
        runCatching { fileFor(id)?.delete() }
    }

    private fun loadFromDisk(id: String): Entry? {
        val f = fileFor(id) ?: return null
        if (!f.isFile) return null
        return runCatching { parseEntry(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun loadAll() {
        val dir = storeDir ?: return
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        for (f in files) {
            val e = runCatching { parseEntry(f.readText(Charsets.UTF_8)) }.getOrNull()
            if (e == null) {
                f.delete()
                continue
            }
            if (isExpired(e)) {
                f.delete()
                continue
            }
            entries[e.id] = e
        }
        trim()
    }

    private fun parseEntry(json: String): Entry {
        val o = JSONObject(json)
        return Entry(
            id = o.getString("id"),
            sessionId = o.optString("sessionId"),
            content = o.getString("content"),
            bytes = o.optInt("bytes"),
            lines = o.optInt("lines"),
            preview = o.optString("preview"),
            sourceTool = o.optString("sourceTool"),
            sourceParam = o.optString("sourceParam"),
            createdAt = o.optLong("createdAt"),
            lastAccessAt = o.optLong("lastAccessAt")
        )
    }

    /** 扫描现有文件名里的最大编号（$vN.json），让重启后的自增 id 不回退。 */
    private fun highestExistingIndex(): Int {
        val dir = storeDir ?: return 0
        return dir.listFiles { f -> f.isFile && HANDLE_RE.matches(f.name.removeSuffix(".json")) }
            ?.mapNotNull { it.name.removeSuffix(".json").removePrefix("\$v").toIntOrNull() }
            ?.maxOrNull()
            ?: 0
    }
}
