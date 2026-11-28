package net.xinkong.furagent.desktop.data

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.SessionMeta
import net.xinkong.furagent.shared.data.SessionCodec
import net.xinkong.furagent.shared.sync.SessionTombstones
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.data.Session
import net.xinkong.furagent.shared.data.SessionSamplingCodec

import kotlinx.coroutines.*
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.SecretCodec
import net.xinkong.furagent.shared.ThinkingLevel
import net.xinkong.furagent.shared.backup.FullBackup
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.FileRecovery
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

object DesktopSessionStore {

    /**
     * 文件名非法字符。
     *
     * 旧正则 `[\\/:*?"<>|]` 只覆盖了 Windows 的保留符号，漏了控制字符：
     * 会话标题里带 Tab / 换行（从日志、代码块里截出来的标题很常见）时，
     * 生成的文件名含 \t，Windows 直接报「文件名、目录名或卷标语法不正确」。
     *
     * 这里把 0x00-0x1F 全部控制字符也纳入替换范围。
     */
    private val RE_ILLEGAL_FN = Regex("[\\/:*?\"<>|\\x00-\\x1F]")

    /** Windows 保留设备名，不能作为文件名（不区分大小写，带扩展名也不行）。 */
    private val WINDOWS_RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )

    /**
     * 把任意标题转成 Windows 下合法的文件名主干。
     *
     * 处理：非法字符/控制字符 → 下划线；去掉首尾空白和结尾的点；
     * 保留设备名加前缀；超长截断（给时间戳和扩展名留余量）。
     */
    private fun sanitizeFileName(raw: String, maxLen: Int = 80): String {
        var s = raw.replace(RE_ILLEGAL_FN, "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            // Windows 不允许文件名以点或空格结尾
            .trimEnd('.', ' ')
        if (s.isBlank()) s = "未命名会话"
        if (s.length > maxLen) s = s.take(maxLen).trimEnd('.', ' ')
        if (s.isBlank()) s = "未命名会话"
        // CON.md 这类也是非法的，加下划线前缀避开
        if (s.substringBefore('.').uppercase() in WINDOWS_RESERVED) s = "_$s"
        return s
    }

    private const val MAX_EXPORT_IMAGE_BYTES = 5L * 1024 * 1024

    data class ImportResult(
        val sessionCount: Int,
        val settingsRestored: Boolean,
        val restoredSettings: DesktopSettings?,
        val error: String? = null
    )

    data class ImportSingleResult(
        val success: Boolean,
        val sessionId: String? = null,
        val sessionTitle: String? = null,
        val messageCount: Int = 0,
        val error: String? = null
    )

    // 索引内存缓存
    private val indexLock = Any()

    @Volatile private var cachedIndex: LinkedHashMap<String, JSONObject>? = null
    @Volatile private var cachedIndexMtime: Long = -1L

    // 索引写盘节流（500ms）
    @Volatile private var lastIndexWriteAt: Long = 0L
    @Volatile private var indexDirty: Boolean = false
    private val indexWritePending = AtomicBoolean(false)
    private val indexWriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val INDEX_WRITE_THROTTLE_MS = 500L

    private fun sessionFile(id: String): File = File(DesktopPaths.sessionDir(), "$id.json")
    private fun indexFile(): File = File(DesktopPaths.sessionDir(), "index.json")
    private fun exportsDir(): File = DesktopPaths.exportsDir()

    private fun atomicWrite(target: File, content: String) {
        net.xinkong.furagent.shared.util.JsonFile.atomicWrite(target, content)
    }

    private fun loadIndexIntoMemory(): LinkedHashMap<String, JSONObject> {
        val f = indexFile()
        val fileExists = f.exists()
        val currentMtime = if (fileExists) f.lastModified() else 0L

        val cached = cachedIndex
        if (cached != null && cachedIndexMtime == currentMtime && cachedIndexMtime >= 0) {
            return cached
        }

        val map = LinkedHashMap<String, JSONObject>()
        if (fileExists) {
            try {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    // 单个索引项容错，避免一条脏数据使整个会话列表消失
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "")
                    if (id.isNotBlank()) map[id] = o
                }
                cachedIndexMtime = currentMtime
            } catch (e: Exception) {
                DesktopLogger.error(
                    "Session",
                    "读取 index.json 失败，已备份损坏文件：${e.describe}"
                )
                FileRecovery.backupCorrupted(f)
                cachedIndexMtime = -1L
            }
        } else {
            cachedIndexMtime = 0L
        }

        cachedIndex = map
        return map
    }

    private fun flushIndex(map: LinkedHashMap<String, JSONObject>) {
        cachedIndex = map
        indexDirty = true

        val now = System.currentTimeMillis()
        val sinceLast = now - lastIndexWriteAt

        if (sinceLast >= INDEX_WRITE_THROTTLE_MS) {
            doWriteIndexNow()
        } else {
            scheduleDelayedIndexWrite(INDEX_WRITE_THROTTLE_MS - sinceLast)
        }
    }

    private fun scheduleDelayedIndexWrite(delayMs: Long) {
        if (!indexWritePending.compareAndSet(false, true)) return
        indexWriteScope.launch {
            delay(delayMs.coerceAtLeast(50L).milliseconds)
            indexWritePending.set(false)
            if (indexDirty) {
                synchronized(indexLock) {
                    if (indexDirty) {
                        doWriteIndexNow()
                    }
                }
            }
        }
    }

    private fun doWriteIndexNow() {
        try {
            val map = cachedIndex ?: run {
                indexDirty = false
                return
            }
            val out = JSONArray()
            map.values.sortedByDescending { it.optLong("updatedAt") }.forEach { out.put(it) }
            val f = indexFile()
            atomicWrite(f, out.toString())
            cachedIndexMtime = f.lastModified()
            lastIndexWriteAt = System.currentTimeMillis()
            indexDirty = false
        } catch (e: Exception) {
            DesktopLogger.error(
                "Session",
                "写入 index.json 失败：${e.describe}"
            )
            cachedIndexMtime = -1L
        }
    }

    fun list(): List<SessionMeta> {
        synchronized(indexLock) {
            val map = loadIndexIntoMemory()
            if (map.isEmpty()) return emptyList()
            val out = ArrayList<SessionMeta>(map.size)
            for (o in map.values) {
                try {
                    out.add(SessionMeta(
                        id = o.getString("id"),
                        title = o.optString("title", net.xinkong.furagent.shared.i18n.Localization.t("session.new_chat")),
                        createdAt = o.optLong("createdAt"),
                        updatedAt = o.optLong("updatedAt"),
                        messageCount = o.optInt("messageCount", 0),
                        parentId = o.optString("parentId", "").takeIf { it.isNotBlank() },
                        pinned = o.optBoolean("pinned", false),
                        groupId = o.optString("groupId", "")
                    ))
                } catch (e: Exception) {
                    DesktopLogger.error(
                        "Session",
                        "解析索引条目失败：${e.describe}"
                    )
                }
            }
            return out.sortedByDescending { it.updatedAt }
        }
    }

    /** 历史列表专用：过滤掉空会话（无消息）与子会话。 */
    fun listHistory(): List<SessionMeta> = list().filter {
        net.xinkong.furagent.shared.util.SessionHygiene.isMainHistoryVisible(it.messageCount, it.parentId)
    }

    fun load(id: String): Session? {
        return try {
            val f = sessionFile(id)
            if (!f.exists()) return null
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val msgs = parseMessages(o.optJSONArray("messages"))
            Session(
                id = o.getString("id"),
                title = o.optString("title", net.xinkong.furagent.shared.i18n.Localization.t("session.new_chat")),
                createdAt = o.optLong("createdAt"),
                updatedAt = o.optLong("updatedAt"),
                parentId = o.optString("parentId", "").takeIf { it.isNotBlank() },
                systemPrompt = if (o.has("systemPrompt")) o.getString("systemPrompt") else null,
                // 三态：null 表示磁盘上还没有此字段（旧数据）
                titleLocked = if (o.has("titleLocked")) o.optBoolean("titleLocked", false) else null,
                pinned = o.optBoolean("pinned", false),
                groupId = o.optString("groupId", ""),
                sampling = SessionSamplingCodec.parse(o),
                toolsDisabled = if (o.has("toolsDisabled")) o.optBoolean("toolsDisabled", false) else null,
                memoryDisabled = if (o.has("memoryDisabled")) o.optBoolean("memoryDisabled", false) else null,
                messages = msgs
            )
        } catch (e: Exception) {
            DesktopLogger.error(
                "Session",
                "读取会话 $id 失败，已备份损坏文件：${e.describe}"
            )
            FileRecovery.backupCorrupted(sessionFile(id))
            null
        }
    }

    fun save(session: Session) {
        try {
            // parentId 兜底：persist/重命名会重造 Session 对象（不带 parentId），保留磁盘原值
            val parentId = session.parentId ?: synchronized(indexLock) {
                runCatching { loadIndexIntoMemory()[session.id]?.optString("parentId", "") }
                    .getOrNull()?.takeIf { it.isNotBlank() }
            }
            // 三态字段统一走 shared 兜底：一次读盘、读失败跳过整个保存，
            // 避免磁盘瞬时不可读时静默清空用户的提示词/标题锁/分组。
            val disk = if (net.xinkong.furagent.shared.data.SessionDiskFallback.needsRead(session)) {
                try {
                    net.xinkong.furagent.shared.data.SessionDiskFallback.read(sessionFile(session.id))
                } catch (e: net.xinkong.furagent.shared.data.SessionDiskFallback.DiskUnreadable) {
                    DesktopLogger.error(
                        "Session",
                        "读取会话 ${session.id} 元数据失败，跳过保存以避免覆盖：${e.describe}"
                    )
                    return
                }
            } else null
            val resolved = net.xinkong.furagent.shared.data.SessionDiskFallback.resolve(session, disk)
            val o = JSONObject().apply {
                put("id", session.id)
                put("title", session.title)
                put("createdAt", session.createdAt)
                put("updatedAt", session.updatedAt)
                if (parentId != null) put("parentId", parentId)
                put("titleLocked", resolved.titleLocked)
                put("pinned", resolved.pinned)
                put("groupId", resolved.groupId)
                put("systemPrompt", resolved.systemPrompt)
                put("toolsDisabled", resolved.toolsDisabled)
                put("memoryDisabled", resolved.memoryDisabled)
                SessionSamplingCodec.put(this, resolved.sampling)
                put("messages", JSONArray().apply {
                    session.messages.forEach { m ->
                        put(SessionCodec.messageToJson(m))
                    }
                })
            }
            atomicWrite(sessionFile(session.id), o.toString())
            upsertIndex(session)
        } catch (e: Exception) {
            DesktopLogger.error(
                "Session",
                "保存会话 ${session.id} 失败：${e.describe}"
            )
        }
    }

    private fun upsertIndex(session: Session) {
        synchronized(indexLock) {
            try {
                val map = loadIndexIntoMemory()
                // parentId 兜底：调用方未带时保留旧索引值
                val parentId = session.parentId
                    ?: map[session.id]?.optString("parentId", "")?.takeIf { it.isNotBlank() }
                val pinned = session.pinned ?: map[session.id]?.optBoolean("pinned", false) ?: false
                val groupId = session.groupId ?: map[session.id]?.optString("groupId", "") ?: ""
                map[session.id] = JSONObject().apply {
                    put("id", session.id)
                    put("title", session.title)
                    put("createdAt", session.createdAt)
                    put("updatedAt", session.updatedAt)
                    put("messageCount", session.messages.size)
                    if (parentId != null) put("parentId", parentId)
                    put("pinned", pinned)
                    put("groupId", groupId)
                }
                flushIndex(map)
            } catch (e: Exception) {
                DesktopLogger.error(
                    "Session",
                    "更新索引 ${session.id} 失败：${e.describe}"
                )
            }
        }
    }

    /** 置顶/取消置顶：写会话文件与索引。 */
    /** 会话级能力开关：禁用工具 / 禁用记忆。null 表示不修改，传 true/false 即覆盖。 */
    fun setCapabilities(id: String, toolsDisabled: Boolean?, memoryDisabled: Boolean?) {
        val s = load(id) ?: return
        save(
            s.copy(
                toolsDisabled = toolsDisabled ?: s.toolsDisabled,
                memoryDisabled = memoryDisabled ?: s.memoryDisabled
            )
        )
    }

    fun setPinned(id: String, pinned: Boolean) {
        val s = load(id) ?: return
        save(s.copy(pinned = pinned))
    }

    /** 把会话移入/移出分组。groupId 空串=移出到全局。 */
    fun setGroup(id: String, groupId: String) {
        val s = load(id) ?: return
        save(s.copy(groupId = groupId))
    }

    fun delete(id: String) {
        // 级联：母会话删除时，名下子会话（parentId == id）一并删除
        try {
            for (c in list()) {
                if (c.parentId == id) delete(c.id)
            }
        } catch (_: Exception) { }
        try {
            sessionFile(id).delete()
            removeIndexEntry(id)
            // 会话删了，它的长期记忆摘要也必须一起删，否则记忆里留着已删除会话的摘要
            MemoryStore.removeBySessionId(id)
            // 打会话删除墓碑：否则对端旧副本会在下一次同步把它当新增写回来。
            SessionTombstones.mark(DesktopPaths.dataDir(), listOf(id))
        } catch (e: Exception) {
            DesktopLogger.error(
                "Session",
                "删除会话 $id 失败：${e.describe}"
            )
        }
    }

    private fun removeIndexEntry(id: String) {
        synchronized(indexLock) {
            try {
                val map = loadIndexIntoMemory()
                if (map.remove(id) == null) return
                flushIndex(map)
            } catch (e: Exception) {
                DesktopLogger.error(
                    "Session",
                    "从索引移除会话 $id 失败：${e.describe}"
                )
            }
        }
    }

    fun newSession(): Session {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val s = Session(id, net.xinkong.furagent.shared.i18n.Localization.t("session.new_chat"), now, now, emptyList())
        save(s)
        return s
    }

    /**
     * duplicate 的 Session 构造抽到 shared/data/SessionCodec。
     * 本端只负责 load + save。
     */
    fun duplicate(id: String): Session? {
        val src = load(id) ?: return null
        val copy = SessionCodec.duplicateSession(src)
        save(copy)
        return copy
    }

    /**
     * generateTitle 抽到 shared/data/SessionCodec。
     */
    fun generateTitle(messages: List<ChatMessage>): String =
        SessionCodec.generateTitle(messages)

        /**
     * parseDesktopMessageFromJson 抽到 shared/data/SessionCodec。
     * 桌面传严格版 java.util.Base64 解码器。
     */
    private fun parseDesktopMessageFromJson(
        m: JSONObject,
        importedImagesDir: File?
    ): ChatMessage? = SessionCodec.parseMessageFromJson(
        m = m,
        importedImagesDir = importedImagesDir,
        decodeBase64 = { Base64.getDecoder().decode(it) }
    )

    private fun parseMessages(arr: JSONArray?): List<ChatMessage> {
        if (arr == null) return emptyList()
        val msgs = mutableListOf<ChatMessage>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            parseDesktopMessageFromJson(m, null)?.let { msgs.add(it) }
        }
        return msgs
    }

    fun exportMarkdown(session: Session, hideToolMessages: Boolean = false): File? {
        return try {
            val safeTitle = sanitizeFileName(session.title)
            val ts = DateFormats.formatFileTs()
            val file = File(exportsDir(), "${safeTitle}_$ts.md")
            val content = SessionCodec.sessionToMarkdown(
                session = session,
                hideToolMessages = hideToolMessages,
                maxImageBytes = MAX_EXPORT_IMAGE_BYTES,
                encodeBase64 = { Base64.getEncoder().encodeToString(it) },
                showDuration = true
            )
            file.writeText(content, Charsets.UTF_8)
            file
        } catch (e: Exception) {
            DesktopLogger.error("Session", "导出 Markdown 失败：${e.describe}")
            null
        }
    }


    /**
     * 全量备份 v3：包含任何数据。
     *
     * 与 [exportAll]（旧 v2，仅部分设置）的区别：
     * - settings 直接取 config/settings.json 原文 —— 全字段，不再手抄；
     * - files 递归收集数据根目录下所有文本文件（配置/日记/知识库/脚本/MCP/定时任务/…），
     *   新增文件只要落在根目录就自动进包，从机制上杜绝遗漏；
     * - sessions / memory 沿用结构化序列化（含图片 base64、记忆全字段）。
     *
     * 排除：sessions/（走结构化）、memory.json（走结构化）、config/settings.json（走 settings）、
     * exports/ config_backup/ temp/ logs/ screenshots/（运行产物）、history.db（二进制，体积大）。
     */
    fun exportFull(): File? {
        return try {
            val ts = DateFormats.formatFileTsNoMs()
            val file = File(DesktopPaths.exportsDir(), "full_backup_$ts.json")
            val root = DesktopPaths.rootDir()

            // 1) settings 原文（完整真相源）
            val settingsObj = try {
                val f = File(DesktopPaths.configDir(), "settings.json")
                if (f.exists()) JSONObject(f.readText(Charsets.UTF_8)) else null
            } catch (e: Exception) {
                DesktopLogger.warn("Backup", "读取 settings.json 失败：${e.message}")
                null
            }

            // 2) 递归收集全部配置/数据文本文件
            val files = mutableMapOf<String, String>()
            // 顶层排除：运行产物/派生物不进文本备份。
            // data/ state/ config/ scripts/ 必须保留——KB、日记、playbook、定时任务、脚本都在这些域下，
            // 之前误把整个 data/ state/ 排除，导致全量备份静默丢失这些数据。
            val excludeTopDirs = setOf("exports", "assets", "history", "temp", "logs", "config_backup")
            val textExt = setOf("json", "md", "txt", "py", "yaml", "yml", "config")
            fun walk(dir: File, relPrefix: String) {
                val children = dir.listFiles() ?: return
                for (f in children) {
                    val rel = if (relPrefix.isEmpty()) f.name else "$relPrefix/${f.name}"
                    if (f.isDirectory) {
                        if (relPrefix.isEmpty() && f.name in excludeTopDirs) continue
                        // sessions 已单独结构化导出，不重复塞进 files；其图片是二进制也不是文本
                        if (rel == "data/sessions" || rel == "sessions") continue
                        walk(f, rel)
                    } else {
                        val ext = f.name.substringAfterLast('.', "").lowercase()
                        if (ext !in textExt) continue
                        // 这些已单独导出/处理，避免重复；config/settings.json 走 settings 段
                        if (rel == "data/memory.json" || rel == "memory.json" ||
                            rel == "config/settings.json" || rel == "settings.json") continue
                        try {
                            files[rel] = f.readText(Charsets.UTF_8)
                        } catch (e: Exception) {
                            DesktopLogger.warn("Backup", "跳过不可读文件 $rel：${e.message}")
                        }
                    }
                }
            }
            walk(root, "")

            // 3) sessions 结构化（含图片 base64）
            val sessionsArr = JSONArray()
            list().forEach { meta ->
                val s = load(meta.id) ?: return@forEach
                sessionsArr.put(JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("createdAt", s.createdAt)
                    put("updatedAt", s.updatedAt)
                    put("parentId", s.parentId ?: "")
                    put("systemPrompt", s.systemPrompt ?: "")
                    SessionSamplingCodec.put(this, s.sampling)
                    put("titleLocked", s.titleLocked ?: false)
                    put("groupId", s.groupId ?: "")
                    put("pinned", s.pinned ?: false)
                    put("messages", JSONArray().apply {
                        s.messages.forEach { m ->
                            put(SessionCodec.messageToJsonWithImages(
                                m = m,
                                maxImageBytes = MAX_EXPORT_IMAGE_BYTES,
                                encodeBase64 = { Base64.getEncoder().encodeToString(it) }
                            ))
                        }
                    })
                })
            }

            // 4) memory 全字段
            val memoryArr = net.xinkong.furagent.shared.memory.MemoryBackup
                .toJsonArray(MemoryStore.backupEntries())

            val text = FullBackup.serialize(
                device = "desktop",
                settings = settingsObj,
                files = files,
                sessions = sessionsArr,
                memory = memoryArr
            )
            file.writeText(text, Charsets.UTF_8)
            DesktopLogger.info("Backup", "全量备份导出：${file.absolutePath}（${files.size} 个配置文件）")
            file
        } catch (e: Exception) {
            DesktopLogger.error("Backup", "全量导出失败：${e.describe}")
            null
        }
    }

    data class FullImportResult(
        val ok: Boolean,
        val sessions: Int = 0,
        val memory: Int = 0,
        val files: Int = 0,
        val settingsRestored: Boolean = false,
        val backupDir: String = "",
        val error: String? = null
    )

    /**
     * 全量备份 v3 导入。自动在 full_backup/<ts>/ 备份将被改写的原文件，失败整体回滚。
     * @param strategy OVERWRITE=100% 还原备份；MERGE=按 id/key 合并、不覆盖较新的本地数据。
     */
    /**
     * 旧备份包用的是扁平逻辑名，规范化后要映射到新布局域。
     * 新备份包的 rel 已带域前缀（data/ state/ config/ scripts/），原样返回。
     * 只映射明确的旧名，未知 rel 原样（保持向后与向前兼容）。
     */
    private fun mapFullBackupRel(rel: String): String {
        // 已带域前缀 → 新包格式，原样
        if (rel.startsWith("data/") || rel.startsWith("state/") ||
            rel.startsWith("config/") || rel.startsWith("scripts/")) return rel
        return when {
            rel == "mcp.json" -> "config/$rel"
            rel.startsWith("kb/") || rel.startsWith("diary/") ||
                rel.startsWith("drafts/") || rel == "playbook.json" ||
                rel == "memory-digest.json" || rel == "memory-digest.meta.json" ||
                rel == "profile.json" || rel == "profile.md" || rel == "profile.meta.json" ||
                rel == "project-profile.md" || rel == "project-profile.meta.json" ||
                rel == "verification.json" -> "data/$rel"
            rel == "workflows.json" || rel == "schedules.json" ||
                rel == "sub_sessions.json" || rel == "session_summary_state.json" -> "state/$rel"
            else -> rel
        }
    }

    fun importFull(file: File, strategy: FullBackup.Strategy): FullImportResult {
        val root = DesktopPaths.rootDir()
        val ts = DateFormats.formatFileTsNoMs()
        val backupDir = File(root, "full_backup/$ts")
        val backedUp = mutableListOf<Pair<File, File>>() // 备份副本 → 原位置

        fun backupFile(target: File) {
            if (!target.exists()) return
            val copy = File(backupDir, target.relativeTo(root).toString())
            try {
                copy.parentFile?.mkdirs()
                target.copyTo(copy, overwrite = true)
                backedUp += copy to target
            } catch (e: Exception) {
                DesktopLogger.warn("Backup", "备份失败 ${target.name}：${e.message}")
            }
        }
        fun rollback() {
            backedUp.forEach { (copy, target) ->
                try { copy.copyTo(target, overwrite = true) } catch (e: Exception) {
                    DesktopLogger.error("Backup", "回滚失败 ${target.name}：${e.message}")
                }
            }
        }

        return try {
            val text = file.readText(Charsets.UTF_8)
            val parsed = FullBackup.parse(text)
            val overwrite = strategy == FullBackup.Strategy.OVERWRITE

            // 1) 预备份所有将被改写的文件：settings 原文 + 每个 files 目标
            backupFile(File(DesktopPaths.configDir(), "settings.json"))
            parsed.files.keys.forEach { rel ->
                if (FullBackup.isSafeLogicalName(rel)) backupFile(File(root, mapFullBackupRel(rel)))
            }

            // 2) 写回 files
            var filesWritten = 0
            parsed.files.forEach { (rel, content) ->
                if (!FullBackup.isSafeLogicalName(rel)) return@forEach
                val target = File(root, mapFullBackupRel(rel))
                if (!overwrite && target.exists()) return@forEach // MERGE：只补缺失
                target.parentFile?.mkdirs()
                target.writeText(content, Charsets.UTF_8)
                filesWritten++
            }

            // 3) settings：把备份里的 settings.json 原文写回（OVERWRITE），
            //    MERGE 则逐 key 合并进本地，保留本地独有字段。
            var settingsRestored = false
            parsed.settings?.let { incoming ->
                val localFile = File(DesktopPaths.configDir(), "settings.json")
                val merged = if (overwrite) incoming else run {
                    val local = try { JSONObject(localFile.readText(Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                    incoming.keys().forEach { k ->
                        val v = incoming.opt(k)
                        // profiles 整体用 incoming（模型列表以备份为准，避免半新半旧）
                        // 标量：MERGE 时本地已有则保留本地，缺失才补
                        if (local.has(k) && k != "profiles") { /* 保留本地 */ }
                        else local.put(k, v)
                    }
                    local
                }
                localFile.parentFile?.mkdirs()
                localFile.writeText(merged.toString(2), Charsets.UTF_8)
                settingsRestored = true
                DesktopSettingsHolder.current = DesktopSettings.load()
            }

            // 4) 会话：OVERWRITE 先清空目录；按 id 重建，保留 parentId/systemPrompt/titleLocked
            val importedImagesDir = DesktopPaths.importedImagesDir()
            if (overwrite) {
                val sessionDir = DesktopPaths.sessionDir()
                sessionDir.listFiles()?.forEach { f -> if (f.isFile) f.delete() }
            }
            val sessionCount = parseV3Sessions(parsed.sessions, importedImagesDir, overwrite)
            synchronized(indexLock) { cachedIndex = null; cachedIndexMtime = -1L }

            // 5) 记忆：OVERWRITE 整体恢复；MERGE 按 id 合并
            val memoryCount = parsed.memory?.let { arr ->
                val entries = net.xinkong.furagent.shared.memory.MemoryBackup.parseArray(arr)
                MemoryStore.restoreAll(entries, replaceExisting = overwrite)
            } ?: 0

            FullImportResult(
                ok = true, sessions = sessionCount, memory = memoryCount,
                files = filesWritten, settingsRestored = settingsRestored, backupDir = backupDir.absolutePath
            )
        } catch (e: Exception) {
            rollback()
            DesktopLogger.error("Backup", "全量导入失败：${e.describe}")
            FullImportResult(ok = false, backupDir = backupDir.absolutePath, error = "导入失败：${e.message}")
        }
    }

    /** 从 v3 sessions 数组重建会话。返回写入条数。 */
    private fun parseV3Sessions(
        arr: JSONArray?,
        importedImagesDir: File,
        overwrite: Boolean
    ): Int {
        if (arr == null) return 0
        if (!importedImagesDir.exists()) importedImagesDir.mkdirs()
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").ifBlank { UUID.randomUUID().toString() }
            if (!overwrite && File(DesktopPaths.sessionDir(), "$id.json").exists()) continue // MERGE 跳过已存在
            val msgs = mutableListOf<ChatMessage>()
            o.optJSONArray("messages")?.let { mArr ->
                for (j in 0 until mArr.length()) {
                    val m = mArr.optJSONObject(j) ?: continue
                    parseDesktopMessageFromJson(m, importedImagesDir)?.let { msgs.add(it) }
                }
            }
            save(Session(
                id = id, // 保留原 id，parentId 引用才有效
                title = o.optString("title", "导入会话"),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                messages = msgs,
                parentId = o.optString("parentId", "").ifBlank { null },
                systemPrompt = o.optString("systemPrompt", "").ifBlank { null },
                sampling = SessionSamplingCodec.parse(o),
                titleLocked = o.optBoolean("titleLocked", false),
                groupId = o.optString("groupId", ""),
                pinned = o.optBoolean("pinned", false)
            ))
            count++
        }
        return count
    }

    fun exportAll(settings: DesktopSettings): File? {
        return try {
            val ts = DateFormats.formatFileTsNoMs()
            val file = File(exportsDir(), "backup_$ts.json")
            val root = JSONObject()
            root.put("version", 2)

            val sessionsArr = JSONArray()
            list().forEach { meta ->
                val s = load(meta.id) ?: return@forEach
                sessionsArr.put(JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("createdAt", s.createdAt)
                    put("updatedAt", s.updatedAt)
                    put("parentId", s.parentId ?: "")
                    put("systemPrompt", s.systemPrompt ?: "")
                    SessionSamplingCodec.put(this, s.sampling)
                    put("titleLocked", s.titleLocked ?: false)
                    put("groupId", s.groupId ?: "")
                    put("pinned", s.pinned ?: false)
                    put("messages", JSONArray().apply {
                        s.messages.forEach { m ->
                            put(SessionCodec.messageToJsonWithImages(
                                m = m,
                                maxImageBytes = MAX_EXPORT_IMAGE_BYTES,
                                encodeBase64 = { Base64.getEncoder().encodeToString(it) }
                            ))
                        }
                    })
                })
            }
            root.put("sessions", sessionsArr)

            root.put("settings", JSONObject().apply {
                put("profiles", JSONArray().apply {
                    settings.profiles.forEach { p ->
                        put(JSONObject().apply {
                            put("id", p.id)
                            put("name", p.name)
                            put("baseUrl", p.baseUrl)
                            put("model", p.model)
                            put("apiKey", if (p.apiKey.isBlank()) "" else SecretCodec.obfuscate(p.apiKey))
                            put("isBuiltIn", p.isBuiltIn)
                            put("supportsDisableThinking", p.supportsDisableThinking)
                            put("supportsThinking", p.supportsThinking)
                            put("supportsVision", p.supportsVision)
                        })
                    }
                })
                put("currentProfileId", settings.currentProfileId)
                put("summaryProfileId", settings.summaryProfileId)
                put("imageProfileId", settings.imageProfileId)
                put("subAgentProfileId", settings.subAgentProfileId)
                put("apiKeySource", settings.apiKeySource)
                put("maxToolCallLoops", settings.maxToolCallLoops)
                put("maxTurns", settings.maxTurns)
                put("systemPromptMode", settings.systemPromptMode)
                put("systemPromptAddon", settings.systemPromptAddon)
                put("systemPromptFull", settings.systemPromptFull)
                put("autoSpeak", settings.autoSpeak)
                put("thinkingLevel", settings.thinkingLevel.id)
                put("port", settings.port)
                put("requireConfirmWrite", settings.requireConfirmWrite)
                put("requireConfirmDelete", settings.requireConfirmDelete)
                put("requireConfirmShell", settings.requireConfirmShell)
                put("requireConfirmPython", settings.requireConfirmPython)
                put("requireConfirmSkill", settings.requireConfirmSkill)
                put("showTokenBar", settings.showTokenBar)
                put("showModifiedFiles", settings.showModifiedFiles)
                put("enableNewSessionSuggest", settings.enableNewSessionSuggest)
                put("fileBackupEnabled", settings.fileBackupEnabled)
                put("customToolPaths", JSONObject().apply {
                    settings.customToolPaths.forEach { (k, v) -> put(k, v) }
                })
                put("receiveDir", settings.receiveDir)
                put("themeMode", settings.themeMode)
                put("imageCompress", settings.imageCompress)
                put("imageCompressQuality", settings.imageCompressQuality)
                put("imageCompressMaxDim", settings.imageCompressMaxDim)
                put("disabledTools", JSONArray().apply {
                    settings.disabledTools.forEach { put(it) }
                })
                put("hiddenSettings", JSONArray().apply {
                    settings.hiddenSettings.forEach { put(it) }
                })
            })

            // 阶段 0（BUG-1）：全字段序列化，与 Android 端共用同一套字段契约。
            val backup = net.xinkong.furagent.shared.memory.MemoryBackup
            root.put("memory", backup.toJsonArray(MemoryStore.backupEntries()))
            root.put(net.xinkong.furagent.shared.memory.MemoryFormat.VERSION_KEY, backup.FORMAT_VERSION)

            file.writeText(root.toString(2), Charsets.UTF_8)
            file
        } catch (e: Exception) {
            DesktopLogger.error("Session", "导出全部失败：${e.describe}")
            null
        }
    }

    fun importAll(file: File, replaceExisting: Boolean): ImportResult {
        // 阶段 0（BUG-1）：导入前快照，任何一步失败都回滚记忆。
        // null 表示快照读取失败——此时绝不回滚写空，否则反而破坏原数据。
        val memoryBefore: List<net.xinkong.furagent.shared.memory.MemoryBackup.Entry>? = try {
            MemoryStore.backupEntries()
        } catch (_: Exception) {
            null
        }
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (!root.has("sessions") && !root.has("settings")) {
                return ImportResult(-1, false, null, "文件格式不正确")
            }

            if (replaceExisting) {
                // 先删会话并检查结果，成功后再清记忆。
                // 旧实现先删会话（listFiles() 返回 null 时静默跳过）再清记忆，
                // 若删除失败会出现「记忆没了但会话还在」的不一致状态。
                val sessionDir = DesktopPaths.sessionDir()
                val files = sessionDir.listFiles()
                if (files == null) {
                    DesktopLogger.error("Session", "覆盖导入失败：无法列出会话目录 ${sessionDir.absolutePath}")
                    return ImportResult(-1, false, null, "无法读取会话目录，已中止导入（未改动任何数据）")
                }
                var deleteFailed = 0
                files.forEach { f ->
                    if (f.exists() && !f.delete()) {
                        deleteFailed++
                        DesktopLogger.warn("Session", "删除旧会话文件失败：${f.absolutePath}")
                    }
                }
                if (deleteFailed > 0) {
                    DesktopLogger.error("Session", "覆盖导入中止：$deleteFailed 个旧会话文件删除失败")
                    return ImportResult(
                        -1, false, null,
                        "有 $deleteFailed 个旧会话文件删除失败，已中止导入（记忆未清空，数据保持原样）"
                    )
                }
                // 会话已全部删除，再清记忆
                MemoryStore.clear()
                synchronized(indexLock) {
                    cachedIndex = null
                    cachedIndexMtime = -1L
                }
            }

            var sessionCount = 0

            val importedImagesDir = DesktopPaths.importedImagesDir()

            root.optJSONArray("sessions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val msgs = mutableListOf<ChatMessage>()
                    o.optJSONArray("messages")?.let { mArr ->
                        for (j in 0 until mArr.length()) {
                            val m = mArr.optJSONObject(j) ?: continue
                            parseDesktopMessageFromJson(m, importedImagesDir)?.let { msgs.add(it) }
                        }
                    }
                    val newId = UUID.randomUUID().toString()
                    save(Session(
                        id = newId,
                        title = o.optString("title", "导入会话"),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = System.currentTimeMillis(),
                        messages = msgs
                    ))
                    sessionCount++
                }
            }

            // 阶段 0（BUG-1）：共享字段契约解析并恢复，保留全部记忆元数据。
            // 旧版备份只含 content/createdAt，parse 按兼容规则补默认值。
            root.optJSONArray("memory")?.let { arr ->
                val entries = net.xinkong.furagent.shared.memory.MemoryBackup.parseArray(arr)
                MemoryStore.restoreAll(entries, replaceExisting)
            }

            var restored: DesktopSettings? = null
            root.optJSONObject("settings")?.let { s ->
                val current = DesktopSettingsHolder.current

                val importedProfiles = mutableListOf<DesktopModelProfile>()
                s.optJSONArray("profiles")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val p = arr.optJSONObject(i) ?: continue
                        val importedKey = p.optString("apiKey", "")
                        importedProfiles.add(DesktopModelProfile(
                            id = p.optString("id", "imported_$i"),
                            name = p.optString("name", "导入模型 $i"),
                            baseUrl = p.optString("baseUrl", ""),
                            model = p.optString("model", ""),
                            apiKey = SecretCodec.decryptOrNull(importedKey) ?: "",
                            isBuiltIn = p.optBoolean("isBuiltIn", false),
                            supportsDisableThinking = p.optBoolean("supportsDisableThinking", true),
                            supportsThinking = p.optBoolean("supportsThinking", true),
                            supportsVision = p.optBoolean("supportsVision", true)
                        ))
                    }
                }

                val localById = current.profiles.associateBy { it.id }
                val mergedProfiles = if (importedProfiles.isEmpty()) {
                    current.profiles
                } else {
                    importedProfiles.map { imp ->
                        val local = localById[imp.id]
                        if (local != null && local.apiKey.isNotBlank()) imp.copy(apiKey = local.apiKey) else imp
                    }.let { importedList ->
                        val importedIds = importedList.map { it.id }.toSet()
                        importedList + current.profiles.filter { it.id !in importedIds }
                    }
                }

                val currentId = s.optString("currentProfileId", current.currentProfileId)
                    .takeIf { it.isNotBlank() && mergedProfiles.any { p -> p.id == it } }
                    ?: mergedProfiles.firstOrNull()?.id
                    ?: current.currentProfileId

                val customPaths = mutableMapOf<String, String>()
                s.optJSONObject("customToolPaths")?.let { obj ->
                    obj.keys().forEach { k ->
                        val v = obj.optString(k, "").trim()
                        if (v.isNotBlank()) customPaths[k] = v
                    }
                }

                val disabled = mutableSetOf<String>()
                s.optJSONArray("disabledTools")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val n = arr.optString(i, "").trim()
                        if (n.isNotBlank()) disabled.add(n)
                    }
                }
                val hidden = mutableSetOf<String>()
                s.optJSONArray("hiddenSettings")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val n = arr.optString(i, "").trim()
                        if (n.isNotBlank()) hidden.add(n)
                    }
                }

                val new = current.copy(
                    profiles = mergedProfiles,
                    currentProfileId = currentId,
                    summaryProfileId = s.optString("summaryProfileId", current.summaryProfileId),
                    imageProfileId = s.optString("imageProfileId", current.imageProfileId),
                    subAgentProfileId = s.optString("subAgentProfileId", current.subAgentProfileId),
                    apiKeySource = s.optString("apiKeySource", current.apiKeySource)
                        .takeIf { it in listOf("profile", "env") } ?: current.apiKeySource,
                    maxToolCallLoops = s.optInt("maxToolCallLoops", current.maxToolCallLoops).coerceAtLeast(1),
                    maxTurns = s.optInt("maxTurns", current.maxTurns).coerceAtLeast(1),
                    systemPromptMode = s.optString("systemPromptMode", current.systemPromptMode)
                        .takeIf { it in listOf("append", "replace") } ?: current.systemPromptMode,
                    systemPromptAddon = s.optString("systemPromptAddon", current.systemPromptAddon),
                    systemPromptFull = s.optString("systemPromptFull", current.systemPromptFull),
                    autoSpeak = s.optBoolean("autoSpeak", current.autoSpeak),
                    thinkingLevel = if (s.has("thinkingLevel"))
                        ThinkingLevel.fromId(s.optString("thinkingLevel", null))
                    else ThinkingLevel.fromLegacyBoolean(s.optBoolean("enableThinking", current.thinkingLevel.enabled)),
                    port = s.optInt("port", current.port).coerceIn(1, 65535),
                    requireConfirmWrite = s.optBoolean("requireConfirmWrite", current.requireConfirmWrite),
                    requireConfirmDelete = s.optBoolean("requireConfirmDelete", current.requireConfirmDelete),
                    requireConfirmShell = s.optBoolean("requireConfirmShell", current.requireConfirmShell),
                    requireConfirmPython = s.optBoolean("requireConfirmPython", current.requireConfirmPython),
                    showTokenBar = s.optBoolean("showTokenBar", current.showTokenBar),
                    showModifiedFiles = s.optBoolean("showModifiedFiles", current.showModifiedFiles),
                    enableNewSessionSuggest = s.optBoolean("enableNewSessionSuggest", current.enableNewSessionSuggest),
                    fileBackupEnabled = s.optBoolean("fileBackupEnabled", current.fileBackupEnabled),
                    customToolPaths = customPaths.ifEmpty { current.customToolPaths },
                    receiveDir = s.optString("receiveDir", current.receiveDir),
                    themeMode = s.optString("themeMode", current.themeMode),
                    imageCompress = s.optBoolean("imageCompress", current.imageCompress),
                    imageCompressQuality = s.optInt("imageCompressQuality", current.imageCompressQuality).coerceIn(30, 100),
                    imageCompressMaxDim = s.optInt("imageCompressMaxDim", current.imageCompressMaxDim).coerceIn(320, 4096),
                    disabledTools = if (disabled.isEmpty()) current.disabledTools else disabled,
                    hiddenSettings = hidden
                )
                new.save()
                DesktopSettingsHolder.current = new
                restored = new
            }

            ImportResult(sessionCount, restored != null, restored)
        } catch (e: Exception) {
            DesktopLogger.error("Session", "导入失败：${e.describe}")
            // 失败回滚：把记忆恢复到导入前快照，避免「导入失败但记忆已被改坏」。
            // 快照读取失败（null）时不回滚，以免写空反而破坏原数据。
            if (memoryBefore != null) {
                try {
                    MemoryStore.restoreAll(memoryBefore, replaceExisting = true)
                } catch (rb: Exception) {
                    DesktopLogger.error(
                        "Session",
                        "导入失败后回滚记忆也失败：${rb.describe}"
                    )
                }
            }
            ImportResult(-1, false, null, "解析失败：${e.message}")
        }
    }

    fun importSingleSession(file: File): ImportSingleResult {
        // 与手机端统一：按内容嗅探格式（shared 唯一真相源）。
        // 以前只看扩展名，.md 内容是 JSON 时会走 Markdown 解析失败。
        val text = try { file.readText(Charsets.UTF_8) } catch (e: Exception) {
            return ImportSingleResult(false, error = "读取文件失败：${e.message}")
        }
        if (SessionCodec.detectImportFormat(text, file.extension)
            == SessionCodec.ImportFormat.MARKDOWN
        ) {
            return importMarkdown(file)
        }
        return try {
            val root = JSONObject(text)

            val sessionJson: JSONObject = when {
                root.has("sessions") -> {
                    val arr = root.optJSONArray("sessions")
                        ?: return ImportSingleResult(false, error = "sessions 字段不是数组")
                    if (arr.length() == 0) return ImportSingleResult(false, error = "备份里没有会话")
                    arr.optJSONObject(0)
                }
                root.has("messages") -> root
                else -> return ImportSingleResult(
                    false,
                    error = "文件格式不正确：既不是完整备份也不是单会话"
                )
            }

            val importedImagesDir = DesktopPaths.importedImagesDir()

            val mArr = sessionJson.optJSONArray("messages")
            val msgs = mutableListOf<ChatMessage>()
            if (mArr != null) {
                for (i in 0 until mArr.length()) {
                    val m = mArr.optJSONObject(i) ?: continue
                    parseDesktopMessageFromJson(m, importedImagesDir)?.let { msgs.add(it) }
                }
            }
            if (msgs.isEmpty()) return ImportSingleResult(false, error = "会话内容为空")

            val newId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val title = sessionJson.optString("title", "导入会话")

            save(Session(
                id = newId,
                title = title,
                createdAt = now,
                updatedAt = now,
                messages = msgs
            ))

            ImportSingleResult(
                success = true,
                sessionId = newId,
                sessionTitle = title,
                messageCount = msgs.size
            )
        } catch (e: Exception) {
            DesktopLogger.error(
                "Session",
                "导入单会话失败：${e.describe}"
            )
            ImportSingleResult(false, error = "解析失败：${e.message}")
        }
    }

    /**
     * 导入 Markdown 会话（与手机端 exportMarkdown 格式对齐）。
     *
     * 格式：
     *   # 标题
     *   导出时间：...
     *   ---
     *   **用户：** 内容
     *   **AI：** 内容
     *   > 工具调用：...
     *   > 工具返回：...
     *
     * 注意：md 是有损格式，id/timestamp/图片会丢失，导入时重新生成。
     */
    fun importMarkdown(file: File): ImportSingleResult {
        return try {
            val text = file.readText(Charsets.UTF_8)
            val parsed = SessionCodec.parseMarkdownSession(
                text = text,
                fallbackTitle = file.nameWithoutExtension
            ) ?: return ImportSingleResult(false, error = "Markdown 里没有解析到消息")

            val (title, msgs) = parsed
            val newId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            save(Session(
                id = newId,
                title = title,
                createdAt = now,
                updatedAt = now,
                messages = msgs
            ))

            ImportSingleResult(
                success = true,
                sessionId = newId,
                sessionTitle = title,
                messageCount = msgs.size
            )
        } catch (e: Exception) {
            DesktopLogger.error(
                "Session",
                "导入 Markdown 失败：${e.describe}"
            )
            ImportSingleResult(false, error = "Markdown 解析失败：${e.message}")
        }
    }
}
