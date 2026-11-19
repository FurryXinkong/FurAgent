package net.xinkong.furagent.shared.sync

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
        deviceName: String = ""
    ): Bundle {
        val all = sections.isEmpty() || Section.ALL.all { it in sections }
        fun on(name: String) = all || name in sections
        val out = mutableListOf<Item>()

        fun addFile(rel: String, kind: String, f: File) {
            if (!f.isFile) return
            val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { return }
            if (text.isBlank()) return
            // 会话用内容里的 updatedAt（逻辑时钟，不受落盘时间影响）。
            // 其余数据没有内嵌时间戳，用文件 mtime——但 apply 写入后会把它还原成来源
            // 的 updatedAt（见 apply 里的 setLastModified），所以两端 mtime 最终一致，
            // 不会因"谁接收谁就最新"而来回互相覆盖。
            val ts = if (kind == "session") {
                val contentTs = try { JSONObject(text).optLong("updatedAt", 0L) } catch (_: Exception) { 0L }
                if (contentTs > 0) contentTs else f.lastModified()
            } else f.lastModified()
            out.add(Item(rel, kind, text, ts))
        }

        if (on(Section.SESSIONS) && paths.sessionsDir.isDirectory) {
            (paths.sessionsDir.listFiles() ?: emptyArray())
                .filter { it.isFile && it.name.endsWith(".json") && it.name != "index.json" }
                .sortedBy { it.name }
                .forEach { addFile("sessions/${it.name}", "session", it) }
        }
        if (on(Section.MEMORY)) addFile("memory.json", "memory", File(paths.dataDir, "memory.json"))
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
        dryRun: Boolean = false
    ): ApplyReport {
        var added = 0
        var updated = 0
        var skipped = 0
        val details = mutableListOf<String>()
        val backupDir = File(paths.root, "config_backup/sync-${System.currentTimeMillis()}")

        for (item in bundle.items) {
            when (item.kind) {
                "session" -> {
                    if (sessionWriter == null) {
                        skipped++; continue
                    }
                    val fileName = item.path.removePrefix("sessions/")
                    if (!fileName.endsWith(".json") || fileName.contains('/')) {
                        skipped++; continue
                    }
                    val localFile = File(paths.sessionsDir, fileName)
                    val existedBefore = localFile.isFile
                    val wrote = if (dryRun) {
                        // 预演：本地不存在 或 对端较新 → 算作会写
                        !existedBefore || item.updatedAt > (try {
                            JSONObject(localFile.readText(Charsets.UTF_8)).optLong("updatedAt", 0L)
                        } catch (_: Exception) { 0L })
                    } else {
                        sessionWriter.write(item.path, item.content, item.updatedAt)
                    }
                    if (wrote) {
                        if (existedBefore) updated++ else added++
                        details.add("会话 ${fileName.removeSuffix(".json").take(8)}：${if (existedBefore) "按时间合并" else "新增"}")
                    } else {
                        skipped++
                    }
                }
                else -> {
                    val target = targetOf(paths, item.path) ?: run {
                        skipped++; details.add("跳过 ${item.path}（路径不在允许范围）"); continue
                    }
                    if (!target.isFile) {
                        if (!dryRun) {
                            target.parentFile?.mkdirs()
                            target.writeText(item.content, Charsets.UTF_8)
                            restoreMtime(target, item.updatedAt)
                        }
                        added++
                        details.add("新增 ${item.path}")
                        continue
                    }
                    val localText = try { target.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
                    val merged = when (item.kind) {
                        "memory", "kb", "mcp", "playbook" -> ConfigMerge.json(localText, item.content)
                        "diary" -> ConfigMerge.diary(localText, item.content)
                        "script" -> if (item.updatedAt > target.lastModified()) item.content else localText
                        else -> localText
                    }
                    if (merged == localText || merged.isBlank()) {
                        skipped++
                    } else {
                        if (!dryRun) {
                            backupDir.mkdirs()
                            val backup = File(backupDir, item.path)
                            backup.parentFile?.mkdirs()
                            try { target.copyTo(backup, overwrite = true) } catch (_: Exception) { }
                            target.writeText(merged, Charsets.UTF_8)
                            restoreMtime(target, item.updatedAt)
                        }
                        updated++
                        details.add("合并 ${item.path}")
                    }
                }
            }
        }
        return ApplyReport(added, updated, skipped, details)
    }

    // endregion
}
