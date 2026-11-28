package net.xinkong.furagent.shared.sync

import net.xinkong.furagent.shared.util.describe

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 双端数据同步包（去中心化 LWW）。
 *
 * 设计目标：手机和电脑互为对方的"服务器"，谁都不做主节点。
 * 断网时各自本地继续用；重连后按每条记录的最后修改时间合并——
 * 谁更新谁胜，旧的不覆盖新的。没有中心、没有账号、走已有局域网通道。
 *
 * 与 [ConfigBundle] 的区别：
 *  - ConfigBundle 是给人手动搬运的"配置包"（memory/kb/diary/mcp/scripts），
 *    格式 furagent-config-bundle，落在 exports/ 供人点选。
 *  - 这里是对端之间自动搬运的"同步包"，额外含**会话**（体量大、逐文件 LWW），
 *    格式 furagent-sync-bundle，只在 bridge 临时区落一份，用户不直接碰。
 *
 * 为什么会话不复用 FullBackup：那个会重新生成会话 id 且全量覆盖，
 * 适合"换机恢复"，不适合"两端天天互相同步还保留同一条会话"。
 *
 * 目录约定（rel 路径）：
 *  - sessions/<uuid>.json  每个会话一个文件，内部有 updatedAt；保留原 id 跨端一致。
 *  - memory.json / kb/docs.json / playbook.json / mcp.json
 *  - diary/<date>.md
 *  - scripts/<name>.py / <name>.config.json
 *
 * 写入策略：会话交给各端的 save 回调（它同时写 index.json），
 * 配置类由本层直接原子写（合并语义与 ConfigBundle 一致）。
 */
object SyncBundle {

    const val FORMAT = "furagent-sync-bundle"
    const val VERSION = 1

    /** 可同步的数据域。 */
    object Section {
        const val SESSIONS = "sessions"
        const val MEMORY = "memory"
        const val KB = "kb"
        const val PLAYBOOK = "playbook"
        const val MCP = "mcp"
        const val DIARY = "diary"
        const val SCRIPTS = "scripts"
        /** 记忆删除墓碑表，随 memory section 一起走，不单列开关。 */
        const val MEMORY_DELETED = "memory_deleted"
        /** 会话删除墓碑表，随 sessions section 一起走，不单列开关。 */
        const val SESSION_DELETED = "session_deleted"
        val ALL = setOf(SESSIONS, MEMORY, KB, PLAYBOOK, MCP, DIARY, SCRIPTS)
    }

    data class Paths(
        val root: File,
        val dataDir: File = root,
        val mcpFile: File,
        val scriptsDir: File,
        /** 会话目录（两端各自注入真实路径）。 */
        val sessionsDir: File,
        /** 同步包临时落点。 */
        val tempDir: File = File(root, "temp/sync")
    )

    data class Item(
        val path: String,
        val kind: String,
        val content: String,
        val updatedAt: Long
    )

    data class Bundle(
        /** 角色标签：pc / phone。仅用于区分两端，不是真实设备名。 */
        val device: String,
        val createdAt: Long,
        val items: List<Item>,
        /** 发送方真实设备名，用于日志里回答「这是哪台设备发来的」。 */
        val deviceName: String = ""
    ) {
        /** 日志展示用：真实设备名优先，回退到角色标签。 */
        fun displayName(): String = deviceName.ifBlank { device }

        /**
         * 数据指纹：**不含 device**，且每项用「稳定版本值」而非易变的 mtime。
         *
         * 会话：各端 save 会按自己的格式重新序列化，字节未必相同，但内容里的 updatedAt
         *       是共享逻辑时钟，用它比对才稳；
         * 配置/脚本：合并后字节已确定性（ConfigMerge 排序 + mtime 还原），直接取内容哈希，
         *       比 mtime 更可靠——mtime 会因同步写入被刷新，导致指纹反复不等、每轮空转。
         */
        fun fingerprint(): String = buildString {
            append(items.size)
            items.sortedBy { it.path }.forEach {
                val version = if (it.kind == "session") it.updatedAt.toString()
                              else it.content.hashCode().toString()
                append('|').append(it.path).append(':').append(version)
            }
        }
    }

    data class ApplyReport(
        val added: Int = 0,
        val updated: Int = 0,
        val skipped: Int = 0,
        val details: List<String> = emptyList()
    ) {
        fun render(): String = buildString {
            append("同步完成：新增 $added · 更新 $updated · 跳过 $skipped")
            if (details.isNotEmpty()) {
                appendLine()
                details.take(20).forEach { appendLine("- $it") }
                if (details.size > 20) appendLine("- …（还有 ${details.size - 20} 条）")
            }
        }.trim()
    }

    /** 会话写入回调：path=sessions/<id>.json，content=会话 JSON。各端用自己的 save 保证索引同步。 */
    fun interface SessionWriter {
        /** 返回 true 表示已写入；false 表示本地较新、跳过。 */
        fun write(path: String, content: String, incomingUpdatedAt: Long): Boolean
    }

    private val DIARY_NAME = Regex("""^\d{4}-\d{2}-\d{2}\.md$""")

    /**
     * 会话语义签名：只比对真正影响会话内容的字段。
     *
     * 两端各自 save() 会补齐缺省字段（titleLocked/pinned/groupId/sampling）并重排键顺序，
     * 图片路径更是各机不同，直接比文本会让内容相同的会话每轮都判为「更新」。
     * 这里忽略字段顺序、缺省值与图片路径，只取正文关键字段拼签名。
     */
    internal fun sessionSemanticSignature(text: String): String? = try {
        val o = JSONObject(text)
        val sb = StringBuilder()
        fun append(s: Any?) { sb.append(s ?: "").append('\u001f') }
        append(o.optString("id"))
        append(o.optString("title"))
        append(o.optLong("createdAt"))
        append(o.optLong("updatedAt"))
        append(o.optString("parentId"))
        append(o.optString("systemPrompt"))
        append(o.optBoolean("titleLocked"))
        append(o.optBoolean("pinned"))
        append(o.optString("groupId"))
        val sampling = o.optJSONObject("sampling")
        append(sampling?.optDouble("temperature") ?: Double.NaN)
        append(sampling?.optDouble("presencePenalty") ?: Double.NaN)
        append(sampling?.optDouble("frequencyPenalty") ?: Double.NaN)
        o.optJSONArray("messages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                append(m.optString("id"))
                append(m.optString("role"))
                append(m.optString("content"))
                append(m.optString("type"))
                append(m.optLong("timestamp"))
                append(m.optString("toolCallId"))
                append(m.optBoolean("interrupted"))
                append(m.optLong("durationMs"))
                append(m.optString("reasoning"))
                append(m.optString("parallelGroup"))
                append(m.optString("branchKey"))
                append(m.optInt("branchIndex"))
                sb.append('\u001e')
            }
        }
        sb.toString()
    } catch (_: Exception) { null }

    // region 打包

    /**
     * 收集本机数据成同步包。sections 为空 = 全部。
     *
     * deviceName 是发送方真实设备名，仅写入包元信息用于日志溯源；
     * 不参与 fingerprint()，两端设备名不同也不影响收敛判断。
     */
    fun collect(
        paths: Paths,
        device: String,
        sections: Set<String> = emptySet(),
        deviceName: String = "",
        /** 端到端封装：打包时对每项内容加密；不传则保持明文（兼容旧调用）。 */
        seal: ((rel: String, text: String) -> String)? = null
    ): Bundle {
        val all = sections.isEmpty() || Section.ALL.all { it in sections }
        fun on(name: String) = all || name in sections
        val out = mutableListOf<Item>()

        fun addFile(rel: String, kind: String, f: File) {
            if (!f.isFile) return
            val text = try { f.readText(Charsets.UTF_8) } catch (e: Exception) {
                // 不抛错：同步循环会重试，单个坏文件不能永久卡住双端同步。
                // 但必须显式记日志——以前静默 return 让同步包缺数据却报成功，用户毫不知情。
                net.xinkong.furagent.shared.tools.ToolLogger.log(
                    "Sync",
                    "打包跳过 $rel：读取失败（${e.describe}）；该文件的变更不会同步到对端"
                )
                return
            }
            if (text.isBlank()) return
            // 会话用内容里的 updatedAt（逻辑时钟，不受落盘时间影响）。
            // 其余数据没有内嵌时间戳，用文件 mtime——但 apply 写入后会把它还原成来源
            // 的 updatedAt（见 apply 里的 setLastModified），所以两端 mtime 最终一致，
            // 不会因"谁接收谁就最新"而来回互相覆盖。
            val ts = if (kind == "session") {
                val contentTs = try { JSONObject(text).optLong("updatedAt", 0L) } catch (_: Exception) { 0L }
                if (contentTs > 0) contentTs else f.lastModified()
            } else f.lastModified()
            out.add(Item(rel, kind, seal?.invoke(rel, text) ?: text, ts))
        }

        if (on(Section.SESSIONS) && paths.sessionsDir.isDirectory) {
            (paths.sessionsDir.listFiles() ?: emptyArray())
                .filter { it.isFile && it.name.endsWith(".json") && it.name != "index.json" }
                .sortedBy { it.name }
                .forEach { addFile("sessions/${it.name}", "session", it) }
            // 会话墓碑随 sessions 一起走：A 端删除才能跨过 B 端旧副本传播。
            addFile(
                SessionTombstones.FILE_NAME,
                Section.SESSION_DELETED,
                SessionTombstones.file(paths.dataDir)
            )
        }
        if (on(Section.MEMORY)) {
            addFile("memory.json", "memory", File(paths.dataDir, "memory.json"))
            addFile(
                net.xinkong.furagent.shared.memory.MemoryTombstones.FILE_NAME,
                Section.MEMORY_DELETED,
                net.xinkong.furagent.shared.memory.MemoryTombstones.file(paths.dataDir)
            )
        }
        if (on(Section.KB)) addFile("kb/docs.json", "kb", File(paths.dataDir, "kb/docs.json"))
        if (on(Section.PLAYBOOK)) addFile("playbook.json", "playbook", File(paths.dataDir, "playbook.json"))
        if (on(Section.MCP)) addFile("mcp.json", "mcp", paths.mcpFile)
        if (on(Section.DIARY)) {
            val d = File(paths.dataDir, "diary")
            if (d.isDirectory) {
                (d.listFiles() ?: emptyArray())
                    .filter { it.isFile && DIARY_NAME.matches(it.name) }
                    .sortedBy { it.name }
                    .forEach { addFile("diary/${it.name}", "diary", it) }
            }
        }
        if (on(Section.SCRIPTS) && paths.scriptsDir.isDirectory) {
            (paths.scriptsDir.listFiles() ?: emptyArray())
                .filter { it.isFile && (it.name.endsWith(".py") || it.name.endsWith(".config.json")) }
                .sortedBy { it.name }
                .forEach { addFile("scripts/${it.name}", "script", it) }
        }
        return Bundle(device, System.currentTimeMillis(), out, deviceName)
    }

    fun serialize(bundle: Bundle): String = JSONObject().apply {
        put("format", FORMAT)
        put("version", VERSION)
        put("device", bundle.device)
        if (bundle.deviceName.isNotBlank()) put("deviceName", bundle.deviceName)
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

    fun deserialize(text: String): Bundle {
        val root = try { JSONObject(text) } catch (e: Exception) {
            error("同步包不是合法 JSON：${e.message}")
        }
        if (root.optString("format", "") != FORMAT) {
            error("不是 FurAgent 同步包（format=${root.optString("format", "空")}）")
        }
        if (root.optInt("version", 0) > VERSION) {
            error("同步包版本 ${root.optInt("version")} 高于当前支持的 $VERSION，请升级 FurAgent")
        }
        val arr = root.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path", "")
            val content = o.optString("content", "")
            if (path.isBlank() || content.isBlank()) continue
            // 目录穿越防护
            if (path.contains("..") || path.startsWith("/") || path.contains('\\')) continue
            items.add(Item(path, o.optString("kind", "script"), content, o.optLong("updatedAt", 0L)))
        }
        return Bundle(
            device = root.optString("device", "unknown"),
            createdAt = root.optLong("createdAt", 0L),
            items = items,
            deviceName = root.optString("deviceName", "")
        )
    }

    /** 写入临时文件，返回路径（供 HTTP 传输）。 */
    fun writeTemp(paths: Paths, bundle: Bundle): File {
        paths.tempDir.mkdirs()
        val f = File(paths.tempDir, "bundle-${System.currentTimeMillis()}-${bundle.device}.json")
        f.writeText(serialize(bundle), Charsets.UTF_8)
        return f
    }

    // endregion

    // region 应用（LWW 合并）

    /**
     * 把落盘文件的 mtime 还原成数据的逻辑时间（来源端 updatedAt）。
     *
     * 不这么做的话，writeText 会把 mtime 刷成"接收时刻"，导致接收端看起来永远比
     * 发送端新，下一轮反向同步时把对端覆盖，形成单向流动 + 来回震荡。
     * 注意不能用 max(target.lastModified())——writeText 刚把它刷成"现在"，
     * max 永远取现在，等于没还原。必须直接设成来源时间，两端才能真正收敛。
     */
    private fun restoreMtime(target: File, incomingUpdatedAt: Long) {
        if (incomingUpdatedAt <= 0) return
        try { target.setLastModified(incomingUpdatedAt) } catch (_: Exception) { }
    }

    private fun targetOf(paths: Paths, rel: String): File? = when {
        rel == "mcp.json" -> paths.mcpFile
        rel.startsWith("scripts/") -> File(paths.scriptsDir, rel.removePrefix("scripts/"))
        rel == "memory.json" || rel == "kb/docs.json" || rel == "playbook.json" ||
                rel == net.xinkong.furagent.shared.memory.MemoryTombstones.FILE_NAME ||
                rel == SessionTombstones.FILE_NAME ||
                rel.startsWith("diary/") -> File(paths.dataDir, rel)
        else -> null
    }

    /**
     * 把对端同步包合并进本机。
     *
     * @param sessionWriter 非零：会话交给它写（保证各端索引正确）；null 时跳过会话。
     * @param dryRun true 只算报告不落盘。
     */
    fun apply(
        paths: Paths,
        bundle: Bundle,
        sessionWriter: SessionWriter?,
        dryRun: Boolean = false,
        /** 按墓碑删除本地会话；各端传入自己的 delete（保证索引同步）。null 时不删本地文件。 */
        onDeleteSession: ((String) -> Unit)? = null,
        /** 端到端解封：写入前还原对端封装；不传则按明文处理。 */
        unseal: ((rel: String, text: String) -> String)? = null
    ): ApplyReport {
        var added = 0
        var updated = 0
        var skipped = 0
        val details = mutableListOf<String>()
        val backupDir = File(paths.root, "config_backup/sync-${System.currentTimeMillis()}")

        // 墓碑必须先于 memory.json 处理完：并集合并本身没有删除语义，
        // 只有先算出「已删 id 全集」，才能在合并 memory.json 时剔除这些条目。
        val tombstonesLocal = net.xinkong.furagent.shared.memory.MemoryTombstones.read(paths.dataDir)
        val tombstonesIncoming = bundle.items
            .filter { it.kind == Section.MEMORY_DELETED }
            .flatMap { net.xinkong.furagent.shared.memory.MemoryTombstones.parse(
                unseal?.invoke(it.path, it.content) ?: it.content
            ) }
        val tombstonesMerged = net.xinkong.furagent.shared.memory.MemoryTombstones.merge(
            tombstonesLocal, tombstonesIncoming
        )
        val deletedIds = tombstonesMerged.map { it.id }.toHashSet()

        // 会话墓碑：先合并两端，得到「已删除会话 id 全集」。
        val sessionTombstonesLocal = SessionTombstones.read(paths.dataDir)
        val sessionTombstonesIncoming = bundle.items
            .filter { it.kind == Section.SESSION_DELETED }
            .flatMap { SessionTombstones.parse(
                unseal?.invoke(it.path, it.content) ?: it.content
            ) }
        val sessionTombstonesMerged = SessionTombstones.merge(
            sessionTombstonesLocal, sessionTombstonesIncoming
        )
        // id -> 删除时间，用于与该会话的 updatedAt 比较：墓碑更新才视为已删。
        val sessionDeletedAt = sessionTombstonesMerged.associate { it.id to it.deletedAt }

        for ((path, kind, content, updatedAt) in bundle.items) {
            val plain = try {
                unseal?.invoke(path, content) ?: content
            } catch (e: Exception) {
                skipped++
                details.add("跳过 $path（解封失败：${e.message?.take(80)}）")
                continue
            }
            when (kind) {
                "session" -> {
                    if (sessionWriter == null) {
                        skipped++; continue
                    }
                    val fileName = path.removePrefix("sessions/")
                    if (!fileName.endsWith(".json") || fileName.contains('/')) {
                        skipped++; continue
                    }
                    val sessionId = fileName.removeSuffix(".json")
                    val deletedAt = sessionDeletedAt[sessionId] ?: 0L
                    // 墓碑时间 >= 对端会话时间：说明删除发生在该副本之后，不能写回。
                    if (deletedAt >= updatedAt) {
                        if (!dryRun) onDeleteSession?.invoke(sessionId)
                        skipped++
                        details.add("会话 ${sessionId.take(8)}：已删除（墓碑），跳过同步")
                        continue
                    }
                    val localFile = File(paths.sessionsDir, fileName)
                    val existedBefore = localFile.isFile
                    // 自动同步每 15 秒一轮。内容完全一致时直接跳过，避免反复写盘 +
                    // 「更新 44 项」刷屏（对端打包时间戳每次刷新会让 LWW 总判为更新）。
                    if (existedBefore) {
                        val localText = try { localFile.readText(Charsets.UTF_8) } catch (_: Exception) { null }
                        // 语义等价就跳过：两端各自 save() 会改字段顺序/补缺省值/改写图片路径，
                        // 纯文本比较会让内容相同的会话每 15 秒都误判为「更新 44 项」。
                        val localSig = localText?.let { sessionSemanticSignature(it) }
                        val plainSig = sessionSemanticSignature(plain)
                        if (localSig != null && plainSig != null && localSig == plainSig) {
                            skipped++
                            continue
                        }
                    }
                    // 预演也走 writer：两端 writer 的 lambda 已捕获 dryRun 并做解析校验，
                    // 这里自行按 updatedAt 判定会漏掉"正文解析失败则跳过"，预览与落盘不一致。
                    val wrote = sessionWriter.write(path, plain, updatedAt)
                    if (wrote) {
                        if (existedBefore) updated++ else added++
                        details.add("会话 ${fileName.removeSuffix(".json").take(8)}：${if (existedBefore) "按时间合并" else "新增"}")
                    } else {
                        skipped++
                    }
                }
                else -> {
                    val target = targetOf(paths, path) ?: run {
                        skipped++; details.add("跳过 ${path}（路径不在允许范围）"); continue
                    }
                    if (!target.isFile) {
                        if (!dryRun) {
                            target.parentFile?.mkdirs()
                            target.writeText(plain, Charsets.UTF_8)
                            restoreMtime(target, updatedAt)
                        }
                        added++
                        details.add("新增 $path")
                        continue
                    }
                    val localText = try { target.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
                    val merged = when (kind) {
                        // 先并集、再按墓碑剔除：A 端删除才能跨过 B 端旧副本传播。
                        "memory" -> net.xinkong.furagent.shared.memory.MemoryTombstones.filterMemoryJson(
                            ConfigMerge.json(localText, plain), deletedIds
                        )
                        Section.MEMORY_DELETED -> net.xinkong.furagent.shared.memory.MemoryTombstones.serialize(
                            tombstonesMerged
                        )
                        Section.SESSION_DELETED -> SessionTombstones.serialize(sessionTombstonesMerged)
                        "kb", "mcp", "playbook" -> ConfigMerge.json(localText, plain)
                        "diary" -> ConfigMerge.diary(localText, plain)
                        "script" -> if (updatedAt > target.lastModified()) plain else localText
                        else -> localText
                    }
                    if (merged == localText || merged.isBlank()) {
                        skipped++
                    } else {
                        if (!dryRun) {
                            backupDir.mkdirs()
                            val backup = File(backupDir, path)
                            backup.parentFile?.mkdirs()
                            try { target.copyTo(backup, overwrite = true) } catch (_: Exception) { }
                            target.writeText(merged, Charsets.UTF_8)
                            restoreMtime(target, updatedAt)
                        }
                        updated++
                        details.add("合并 $path")
                    }
                }
            }
        }
        return ApplyReport(added, updated, skipped, details)
    }

    // endregion
}
