package net.xinkong.furagent.data

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.SessionMeta
import net.xinkong.furagent.shared.data.SessionCodec
import net.xinkong.furagent.shared.sync.SessionTombstones
import net.xinkong.furagent.shared.data.Session
import net.xinkong.furagent.shared.data.SessionSamplingCodec
import net.xinkong.furagent.shared.data.ChatMessage

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.SecretCodec
import net.xinkong.furagent.shared.backup.FullBackup
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.tools.AndroidPaths
import net.xinkong.furagent.tools.SDCARD_PATH
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean


object SessionStore {

    /**
     * 文件名非法字符。
     *
     * 旧正则 `[\\/:*?"<>|]` 漏了控制字符：会话标题里带 Tab / 换行时，
     * 生成的文件名含 \t，写入直接失败。这里把 0x00-0x1F 也纳入替换。
     */
    private val RE_ILLEGAL_FN = Regex("[\\/:*?\"<>|\\x00-\\x1F]")

    /** Windows 保留设备名（导出到 SD 卡后拷到电脑上会踩）。 */
    private val WINDOWS_RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )

    /** 把任意标题转成合法文件名主干（与桌面端 DesktopSessionStore 同口径）。 */
    private fun sanitizeFileName(raw: String, maxLen: Int = 80): String {
        var s = raw.replace(RE_ILLEGAL_FN, "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.', ' ')
        if (s.isBlank()) s = "未命名会话"
        if (s.length > maxLen) s = s.take(maxLen).trimEnd('.', ' ')
        if (s.isBlank()) s = "未命名会话"
        if (s.substringBefore('.').uppercase() in WINDOWS_RESERVED) s = "_$s"
        return s
    }
    private const val DIR_NAME = "sessions"
    private const val INDEX_FILE = "index.json"

    private const val MAX_EXPORT_IMAGE_BYTES = 5L * 1024 * 1024

    data class ImportSingleResult(
        val success: Boolean,
        val sessionId: String? = null,
        val sessionTitle: String? = null,
        val messageCount: Int = 0,
        val error: String? = null
    )

    /**
     * importAll 的返回结果。
     *
     * 旧返回类型是 Triple<Int, Int, Boolean>，第三个布尔表示
     * "settings 是否恢复"。调用方拿到 true 之后还得自己再
     * SettingsStore.load(prefs) 一次才能更新内存态。契约隐晦，换调用点容易漏。
     *
     * 现在直接返回恢复后的 AppSettings（null 表示未恢复），
     * 调用方 `importResult.restoredSettings?.let { settings = it }` 即可，
     * 契约明确，不依赖调用方记着要刷内存。
     */
    data class ImportAllResult(
        val sessionCount: Int,
        val memoryCount: Int,
        val restoredSettings: AppSettings? = null
    ) {
        val success: Boolean get() = sessionCount > 0 || memoryCount > 0 || settingsRestored
        val settingsRestored: Boolean get() = restoredSettings != null
    }

    // 索引内存缓存
    private val indexLock = Any()

    @Volatile private var cachedIndex: LinkedHashMap<String, JSONObject>? = null

    @Volatile private var cachedIndexMtime: Long = -1L

    // 索引写盘节流（500ms）
    @Volatile private var lastIndexWriteAt: Long = 0L
    @Volatile private var indexDirty: Boolean = false
    private val indexWritePending = AtomicBoolean(false)
    private val indexWriteHandler = Handler(Looper.getMainLooper())
    private const val INDEX_WRITE_THROTTLE_MS = 500L

    // 会话文件写盘节流（500ms）

    // 每一轮 onHistoryChanged 都会调 SessionStore.save()，长会话每次写
    // 整个 session.json（几百条消息 = 上百 KB），浪费 IO 且可能卡顿。
    // 加节流：500ms 内只写一次，把最新内容缓存起来最后写。

    // 与 index 不同的是：会话内容不能丢——必须在进程退出前 flush。
    // 所以额外提供 flushPending() 供 MainActivity.onPause 或 critical section 调用。
    @Volatile private var lastSessionWriteAt: Long = 0L
    private val pendingSessionSaves = java.util.concurrent.ConcurrentHashMap<String, Session>()
    private val sessionWritePending = AtomicBoolean(false)
    // 写盘从主线程挪到独立 HandlerThread。
    // 长会话（几百条消息）每次序列化 + 原子写几百 KB JSON，主线程会明显卡顿，
    // 尤其每一轮 onHistoryChanged 都调 save 时。
    // HandlerThread 保证串行执行（不并发写同一个文件），且天然支持 postDelayed 节流。
    private val sessionWriteThread = android.os.HandlerThread("FurAgent-SessionWriter").apply {
        start()
    }
    private val sessionWriteHandler = Handler(sessionWriteThread.looper)
    private const val SESSION_WRITE_THROTTLE_MS = 500L

    private fun sessionsDir(context: Context): File {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun sessionFile(context: Context, id: String) = File(sessionsDir(context), "$id.json")
    private fun indexFile(context: Context) = File(sessionsDir(context), INDEX_FILE)

    private fun atomicWrite(target: File, content: String) {
        net.xinkong.furagent.shared.util.JsonFile.atomicWrite(target, content)
    }

    /**
     * 索引单条脏数据不再导致整个会话列表丢失：
     *   - 数组元素不是 object → 跳过
     *   - 单条缺 id → 跳过
     * 顶层反序列化失败 → 备份损坏文件（TOAI §14.2）
     */
    private fun loadIndexIntoMemory(context: Context): LinkedHashMap<String, JSONObject> {
        val f = indexFile(context)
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
                var skipped = 0
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i)
                    if (o == null) {
                        skipped++
                        continue
                    }
                    val id = o.optString("id", "")
                    if (id.isNotBlank()) {
                        map[id] = o
                    } else {
                        skipped++
                    }
                }
                if (skipped > 0) {
                    AgentLogger.log(
                        "Session",
                        "索引已跳过 $skipped 条异常条目，保留 ${map.size} 条"
                    )
                }
                cachedIndexMtime = currentMtime
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "读取会话索引失败，已备份损坏文件：${e.describe}"
                )
                net.xinkong.furagent.shared.util.FileRecovery.backupCorrupted(f)
                cachedIndexMtime = -1L
            }
        } else {
            cachedIndexMtime = 0L
        }

        cachedIndex = map
        return map
    }

    private fun flushIndex(context: Context, map: LinkedHashMap<String, JSONObject>) {
        cachedIndex = map
        indexDirty = true

        val now = System.currentTimeMillis()
        val sinceLast = now - lastIndexWriteAt

        if (sinceLast >= INDEX_WRITE_THROTTLE_MS) {
            doWriteIndexNow(context)
        } else {
            scheduleDelayedIndexWrite(context, INDEX_WRITE_THROTTLE_MS - sinceLast)
        }
    }

    private fun scheduleDelayedIndexWrite(context: Context, delayMs: Long) {
        if (!indexWritePending.compareAndSet(false, true)) return
        indexWriteHandler.postDelayed({
            indexWritePending.set(false)
            if (indexDirty) {
                synchronized(indexLock) {
                    if (indexDirty) {
                        doWriteIndexNow(context)
                    }
                }
            }
        }, delayMs.coerceAtLeast(50L))
    }

    private fun doWriteIndexNow(context: Context) {
        try {
            val map = cachedIndex
            if (map == null) {
                indexDirty = false
                return
            }
            val out = JSONArray()
            map.values.sortedByDescending { it.optLong("updatedAt") }.forEach { out.put(it) }
            val f = indexFile(context)
            atomicWrite(f, out.toString())
            cachedIndexMtime = f.lastModified()
            lastIndexWriteAt = System.currentTimeMillis()
            indexDirty = false
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "写入会话索引失败：${e.describe}"
            )
            cachedIndexMtime = -1L
        }
    }

    fun list(context: Context): List<SessionMeta> {
        synchronized(indexLock) {
            val map = loadIndexIntoMemory(context)
            if (map.isEmpty()) return emptyList()
            val out = ArrayList<SessionMeta>(map.size)
            for (o in map.values) {
                try {
                    out.add(
                        SessionMeta(
                            id = o.optString("id", ""),
                            title = o.optString("title", net.xinkong.furagent.shared.i18n.Localization.t("session.new_chat")),
                            createdAt = o.optLong("createdAt"),
                            updatedAt = o.optLong("updatedAt"),
                            messageCount = o.optInt("messageCount", 0),
                            parentId = o.optString("parentId", "").takeIf { it.isNotBlank() },
                            pinned = o.optBoolean("pinned", false),
                            groupId = o.optString("groupId", "")
                        )
                    )
                } catch (e: Exception) {
                    AgentLogger.log(
                        "ERR",
                        "解析索引条目失败：${e.describe}"
                    )
                }
            }
            return out.sortedByDescending { it.updatedAt }
        }
    }

    /**
     * 历史列表专用：过滤掉空会话（无消息）与子会话。
     * 空会话是旧版本"新建即落盘"留下的空壳，不该污染历史列表。
     */
    fun listHistory(context: Context): List<SessionMeta> = list(context).filter {
        net.xinkong.furagent.shared.util.SessionHygiene.isMainHistoryVisible(it.messageCount, it.parentId)
    }

    /**
     * 单条消息脏数据不再让整个会话读不出来：
     *   - 消息数组元素不是 object → 跳过
     *   - 单条 role/content 类型异常 → 单条 try-catch 跳过
     */
    fun load(context: Context, id: String): Session? {
        return try {
            val f = sessionFile(context, id)
            if (!f.exists()) return null
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val arr = o.optJSONArray("messages") ?: JSONArray()
            val msgs = mutableListOf<ChatMessage>()
            var skipped = 0
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i)
                if (m == null) {
                    skipped++
                    continue
                }
                val msg = parseChatMessageFromJson(m, null)
                if (msg != null) {
                    msgs.add(msg)
                } else {
                    skipped++
                }
            }
            if (skipped > 0) {
                AgentLogger.log(
                    "Session",
                    "会话 $id 已跳过 $skipped 条异常消息，保留 ${msgs.size} 条"
                )
            }
            Session(
                id = o.optString("id", id),
                title = o.optString("title", net.xinkong.furagent.shared.i18n.Localization.t("session.new_chat")),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                parentId = o.optString("parentId", "").takeIf { it.isNotBlank() },
                // 会话专用提示词：此前从未被反序列化，导致用户设置后重启丢失
                systemPrompt = if (o.has("systemPrompt")) o.optString("systemPrompt", "") else null,
                // 三态：null 表示磁盘上还没有此字段（旧数据）
                titleLocked = if (o.has("titleLocked")) o.optBoolean("titleLocked", false) else null,
                pinned = o.optBoolean("pinned", false),
                groupId = o.optString("groupId", ""),
                sampling = SessionSamplingCodec.parse(o),
                messages = msgs
            )
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "读取会话 $id 失败，已备份损坏文件：${e.describe}"
            )
            net.xinkong.furagent.shared.util.FileRecovery.backupCorrupted(sessionFile(context, id))
            null
        }
    }

    /**
     * 保存会话。
     *
     * 新增节流 500ms 内多次 save 只写一次。
     * 上下文：每一轮 onHistoryChanged 都调这里，长会话（几百条消息）
     * 每次都要序列化 + 写整个 JSON，既慢又浪费。
     *
     * 被节流掉的 save 会保存在 pendingSessionSaves 里，稍后批量写。
     * 进程退出前可调 flushPending(context) 强制落盘（不调也不影响正确性，
     * 因为 Handler 的 postDelayed 在进程活着时一定会执行；只有进程被强杀
     * 才会丢最多 500ms 的数据，比不节流时每次可能丢全部要好得多）。
     */
    fun save(context: Context, session: Session) {
        // 更新索引是轻量的，且索引本身已有节流，这里直接调
        upsertIndexEntry(context, session)

        // 会话内容按 500ms 节流
        pendingSessionSaves[session.id] = session
        val now = System.currentTimeMillis()
        val sinceLast = now - lastSessionWriteAt

        if (sinceLast >= SESSION_WRITE_THROTTLE_MS) {
            doWriteSessionsNow(context)
        } else {
            scheduleDelayedSessionWrite(context, SESSION_WRITE_THROTTLE_MS - sinceLast)
        }
    }

    /**
     * 立即把待写会话落盘。用于进程退出前 / 关键切换点。
     *
     * 写盘已移到后台 HandlerThread，这里投递任务后用 CountDownLatch 同步等完成，
     * 最多等 3 秒（超时放弃，避免 ANR；onPause 场景下下次启动能读回旧数据，最多丢最后 500ms）。
     */
    fun flushPending(context: Context) {
        if (pendingSessionSaves.isEmpty()) return
        val latch = java.util.concurrent.CountDownLatch(1)
        sessionWriteHandler.post {
            try {
                doWriteSessionsNow(context)
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
    }

    /**
     * 请求把待写会话落盘，不阻塞调用方。
     *
     * 用于 `onPause` 这类不能阻塞的场景：只投递任务到后台 HandlerThread，
     * 不等待完成。进程被杀时最多丢 500ms 内的修改，比 ANR 风险更好。
     *
     * 进程即将退出（onDestroy）时仍应用 `flushPending` 阻塞等待完成。
     */
    fun requestFlush(context: Context) {
        if (pendingSessionSaves.isEmpty()) return
        sessionWriteHandler.post {
            try {
                doWriteSessionsNow(context)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 关闭后台写盘线程。MainActivity.onDestroy 调用。
     *
     * quitSafely 会等队列里已入队的消息执行完再退出，pending 的写盘不会丢。
     */
    fun shutdownWriter() {
        try {
            sessionWriteThread.quitSafely()
        } catch (_: Throwable) {
        }
    }

    private fun scheduleDelayedSessionWrite(context: Context, delayMs: Long) {
        if (!sessionWritePending.compareAndSet(false, true)) return
        sessionWriteHandler.postDelayed({
            sessionWritePending.set(false)
            if (pendingSessionSaves.isNotEmpty()) {
                doWriteSessionsNow(context)
            }
        }, delayMs.coerceAtLeast(50L))
    }

    private fun doWriteSessionsNow(context: Context) {
        // 取出并清空（先清空再写，避免写完又被新 save 覆盖）
        val toWrite = HashMap<String, Session>()
        synchronized(pendingSessionSaves) {
            toWrite.putAll(pendingSessionSaves)
            pendingSessionSaves.clear()
        }
        if (toWrite.isEmpty()) return

        val appContext = context.applicationContext
        // parentId 兜底：索引为准（upsertIndexEntry 已在 save 时合并），persist 重造对象不带 parentId
        val indexParents = synchronized(indexLock) {
            runCatching {
                loadIndexIntoMemory(appContext)
                    .mapValues { (_, v) -> v.optString("parentId", "") }
            }.getOrNull().orEmpty()
        }
        for ((_, session) in toWrite) {
            val parentId = session.parentId ?: indexParents[session.id]?.takeIf { it.isNotBlank() }
            try {
                // 三态字段统一走 shared 兜底：一次读盘、读失败跳过整个保存，
                // 避免磁盘瞬时不可读时静默清空用户的提示词/标题锁/分组。
                val disk = if (net.xinkong.furagent.shared.data.SessionDiskFallback.needsRead(session)) {
                    try {
                        net.xinkong.furagent.shared.data.SessionDiskFallback.read(
                            sessionFile(appContext, session.id)
                        )
                    } catch (e: net.xinkong.furagent.shared.data.SessionDiskFallback.DiskUnreadable) {
                        AgentLogger.log(
                            "ERR",
                            "读取会话 ${session.id} 元数据失败，跳过保存以避免覆盖：${e.describe}"
                        )
                        continue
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
                    SessionSamplingCodec.put(this, resolved.sampling)
                    put("messages", JSONArray().apply {
                        session.messages.forEach { m ->
                            put(SessionCodec.messageToJson(m))
                        }
                    })
                }
                atomicWrite(sessionFile(appContext, session.id), o.toString())
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "保存会话 ${session.id}（${session.messages.size} 条）失败：${e.describe}"
                )
            }
        }
        lastSessionWriteAt = System.currentTimeMillis()
    }

    private fun upsertIndexEntry(context: Context, session: Session) {
        synchronized(indexLock) {
            try {
                val map = loadIndexIntoMemory(context)
                // parentId 兜底：调用方未带时保留旧索引值（persist/重命名会重造 Session 对象）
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
                flushIndex(context, map)
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "更新会话索引 ${session.id} 失败：${e.describe}"
                )
            }
        }
    }

    fun delete(context: Context, id: String) {
        // 级联：母会话删除时，名下子会话（parentId == id）一并删除
        try {
            for (c in list(context)) {
                if (c.parentId == id) delete(context, c.id)
            }
        } catch (_: Exception) { }
        try {
            // 从待写队列里也移除
            pendingSessionSaves.remove(id)
            sessionFile(context, id).delete()
            removeIndexEntry(context, id)
            // 会话删了，它的摘要记忆也必须一起删，否则 memory.json 里
            // 会永久留着一段已经没有来源会话的「用户偏好/结论」。
            // 桌面端一直有这一步，移动端漏了——这是两端行为不一致的真实 bug。
            MemoryStore.removeBySessionId(context, id)
            // 打会话删除墓碑：否则电脑端旧副本会在下一次同步把它当新增写回来。
            SessionTombstones.mark(AndroidPaths.dataDir(context), listOf(id))
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "删除会话 $id 失败：${e.describe}"
            )
        }
    }

    private fun removeIndexEntry(context: Context, id: String) {
        synchronized(indexLock) {
            try {
                val map = loadIndexIntoMemory(context)
                if (map.remove(id) == null) return
                flushIndex(context, map)
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "从索引移除会话 $id 失败：${e.describe}"
                )
            }
        }
    }

    /** 置顶/取消置顶：写会话文件与索引，立即落盘。 */
    fun setPinned(context: Context, id: String, pinned: Boolean) {
        val s = load(context, id) ?: return
        save(context, s.copy(pinned = pinned))
        flushPending(context)
    }

    /** 把会话移入/移出分组。groupId 空串=移出到全局。 */
    fun setGroup(context: Context, id: String, groupId: String) {
        val s = load(context, id) ?: return
        save(context, s.copy(groupId = groupId))
        flushPending(context)
    }

    fun rename(context: Context, id: String, newTitle: String) {
        val s = load(context, id) ?: return
        // 手动重命名置 titleLocked = true，persist 不再用 generateTitle 覆盖
        save(context, s.copy(title = newTitle, titleLocked = true, updatedAt = System.currentTimeMillis()))
    }

    /**
     * generateTitle 抽到 shared/data/SessionCodec。
     */
    fun generateTitle(messages: List<ChatMessage>): String =
        SessionCodec.generateTitle(messages)

        /**
     * parseChatMessageFromJson 抽到 shared/data/SessionCodec。
     * Android 传 DEFAULT 宽松版 Base64 解码器。
     */
    private fun parseChatMessageFromJson(
        m: JSONObject,
        importedImagesDir: File?
    ): ChatMessage? = SessionCodec.parseMessageFromJson(
        m = m,
        importedImagesDir = importedImagesDir,
        decodeBase64 = { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
    )

    /**
     * duplicate 的 Session 构造抽到 shared/data/SessionCodec。
     * 本端只负责 load + save。
     */
    fun duplicate(context: Context, id: String): Session? {
        val src = load(context, id) ?: return null
        val copy = SessionCodec.duplicateSession(src)
        save(context, copy)
        return copy
    }

    /**
     * 单条消息脏数据不再让整个单会话导入失败。
     */
    fun importSingleSession(context: Context, file: File): ImportSingleResult {
        // 扩展名 + 内容双重判断：SAF/content:// 下扩展名经常丢失或错误，
        // 此时按首字符判断（非 JSON 一律当 Markdown），避免导入文件被判「格式不正确」。
        // readText 必须在 try 内：文件不可读/损坏时返回导入失败，不把异常抛给调用方。
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return ImportSingleResult(false, error = "读取文件失败：${e.message}")
        }
        // 与桌面端统一用 shared 判定（避免两端行为分叉）
        if (SessionCodec.detectImportFormat(text, file.extension)
            == SessionCodec.ImportFormat.MARKDOWN
        ) {
            return importMarkdown(context, file)
        }
        return try {
            val root = JSONObject(text)

            val sessionJson: JSONObject = when {
                root.has("sessions") -> {
                    val arr = root.optJSONArray("sessions")
                        ?: return ImportSingleResult(false, error = "sessions 字段不是数组")
                    if (arr.length() == 0) {
                        return ImportSingleResult(false, error = "备份里没有会话")
                    }
                    arr.optJSONObject(0)
                        ?: return ImportSingleResult(false, error = "备份里第一个会话格式错误")
                }
                root.has("messages") -> root
                else -> return ImportSingleResult(
                    false,
                    error = "文件格式不正确：既不是完整备份也不是单会话"
                )
            }

            val importedImagesDir = File(context.filesDir, "imported_images")
            if (!importedImagesDir.exists()) importedImagesDir.mkdirs()

            val msgs = mutableListOf<ChatMessage>()
            var skipped = 0
            sessionJson.optJSONArray("messages")?.let { mArr ->
                for (i in 0 until mArr.length()) {
                    val m = mArr.optJSONObject(i)
                    if (m == null) {
                        skipped++
                        continue
                    }
                    val msg = parseChatMessageFromJson(m, importedImagesDir)
                    if (msg != null) {
                        msgs.add(msg)
                    } else {
                        skipped++
                    }
                }
            }
            if (skipped > 0) {
                AgentLogger.log("Session", "导入已跳过 $skipped 条异常消息")
            }

            if (msgs.isEmpty()) return ImportSingleResult(false, error = "会话内容为空")

            val newId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val title = sessionJson.optString("title", "导入会话")

            save(
                context,
                Session(
                    id = newId,
                    title = title,
                    createdAt = now,
                    updatedAt = now,
                    messages = msgs
                )
            )

            ImportSingleResult(
                success = true,
                sessionId = newId,
                sessionTitle = title,
                messageCount = msgs.size
            )
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "导入单会话失败：${e.describe}"
            )
            ImportSingleResult(false, error = "解析失败：${e.message}")
        }
    }

    /**
     * 导入 Markdown 会话（与 exportMarkdown 格式对齐）。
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
    fun importMarkdown(context: Context, file: File): ImportSingleResult {
        return try {
            val text = file.readText(Charsets.UTF_8)
            val parsed = SessionCodec.parseMarkdownSession(
                text = text,
                fallbackTitle = file.nameWithoutExtension
            ) ?: return ImportSingleResult(false, error = "Markdown 里没有解析到消息")

            val (title, msgs) = parsed
            val newId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            save(
                context,
                Session(
                    id = newId,
                    title = title,
                    createdAt = now,
                    updatedAt = now,
                    messages = msgs
                )
            )

            ImportSingleResult(
                success = true,
                sessionId = newId,
                sessionTitle = title,
                messageCount = msgs.size
            )
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "导入 Markdown 失败：${e.describe}"
            )
            ImportSingleResult(false, error = "Markdown 解析失败：${e.message}")
        }
    }

    fun rebuildIndex(context: Context) {
        synchronized(indexLock) {
            try {
                val dir = sessionsDir(context)
                val files = dir.listFiles { f ->
                    f.extension == "json" && f.name != INDEX_FILE
                } ?: return
                val map = LinkedHashMap<String, JSONObject>()
                for (f in files) {
                    try {
                        val o = JSONObject(f.readText(Charsets.UTF_8))
                        val id = o.optString("id", "")
                        if (id.isBlank()) continue
                        map[id] = JSONObject().apply {
                            put("id", id)
                            put("title", o.optString("title", net.xinkong.furagent.shared.i18n.Localization.t("session.new_chat")))
                            put("createdAt", o.optLong("createdAt"))
                            put("updatedAt", o.optLong("updatedAt"))
                            put("messageCount", o.optJSONArray("messages")?.length() ?: 0)
                            put("parentId", o.optString("parentId", ""))
                            put("groupId", o.optString("groupId", ""))
                            put("pinned", o.optBoolean("pinned", false))
                        }
                    } catch (e: Exception) {
                        AgentLogger.log(
                            "ERR",
                            "重建索引跳过损坏文件 ${f.name}：${e.describe}"
                        )
                    }
                }
                flushIndex(context, map)
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "重建索引失败：${e.describe}"
                )
            }
        }
    }

    fun exportMarkdown(
        context: Context,
        session: Session,
        hideToolMessages: Boolean = false
    ): File? {
        return try {
            val exportDir = File(SDCARD_PATH, "FurAgent/exports")
            if (!exportDir.exists()) exportDir.mkdirs()
            val safeTitle = sanitizeFileName(session.title)
            val ts = DateFormats.formatFileTs()
            val file = File(exportDir, "${safeTitle}_$ts.md")
            val content = SessionCodec.sessionToMarkdown(
                session = session,
                hideToolMessages = hideToolMessages,
                maxImageBytes = MAX_EXPORT_IMAGE_BYTES,
                encodeBase64 = { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) },
                showDuration = false
            )
            file.writeText(content, Charsets.UTF_8)
            file
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "导出 Markdown 失败（${session.title}）：${e.describe}"
            )
            null
        }
    }


    /** 需要纳入全量备份的所有 SharedPreferences 名字。新增 SP 时在这里加一行即可。 */
    private val BACKUP_PREFS = listOf("FurAgentPrefs", "FurAgentEnv", "session_drafts", "notification_sync")

    /**
     * 手机端全量备份 v3：包含任何数据。
     * - settings：用 prefs.all 通用遍历每个 SP 的全部键值 —— 新增设置项自动进包，不再手抄字段；
     * - files：递归收集 filesDir 下所有文本文件（配置/日记/知识库/脚本/MCP/定时任务/…）；
     * - sessions / memory：沿用结构化序列化。
     */
    fun exportFull(context: Context): File? {
        return try {
            val exportDir = File(SDCARD_PATH, "FurAgent/backup")
            if (!exportDir.exists()) exportDir.mkdirs()
            val ts = DateFormats.formatFileTsNoMs()
            val file = File(exportDir, "full_backup_$ts.json")

            // 1) 全部 SP 键值对（值类型原样保留：String/Boolean/Int/Long/Float/Set）
            val settingsObj = JSONObject()
            BACKUP_PREFS.forEach { name ->
                val p = context.getSharedPreferences(name, Context.MODE_PRIVATE)
                val obj = JSONObject()
                p.all.forEach { (k, v) ->
                    when (v) {
                        is Set<*> -> obj.put(k, JSONArray().apply { v.forEach { put(it.toString()) } })
                        is String, is Boolean, is Int, is Long, is Float, is Double -> obj.put(k, v)
                        else -> obj.put(k, v.toString())
                    }
                }
                settingsObj.put(name, obj)
            }

            // 2) 递归收集 filesDir 下文本文件
            val files = mutableMapOf<String, String>()
            val excludeTopDirs = setOf("sessions", "imported_images", "full_backup", "cache")
            val textExt = setOf("json", "md", "txt", "py", "yaml", "yml", "config")
            fun walk(dir: File, relPrefix: String) {
                val children = dir.listFiles() ?: return
                for (f in children) {
                    if (f.isDirectory) {
                        if (relPrefix.isEmpty() && f.name in excludeTopDirs) continue
                        walk(f, if (relPrefix.isEmpty()) f.name else "$relPrefix/${f.name}")
                    } else {
                        val ext = f.name.substringAfterLast('.', "").lowercase()
                        if (ext !in textExt) continue
                        val rel = if (relPrefix.isEmpty()) f.name else "$relPrefix/${f.name}"
                        if (rel == "memory.json") continue
                        try {
                            files[rel] = f.readText(Charsets.UTF_8)
                        } catch (e: Exception) {
                            AgentLogger.log("Backup", "跳过不可读文件 $rel：${e.message}")
                        }
                    }
                }
            }
            walk(context.filesDir, "")

            // 2b) 自定义脚本在外部存储 /sdcard/FurAgent/scripts（AndroidPaths），
            //     不在 filesDir——必须单独收集，否则全量备份永远丢脚本。
            val scriptsDir = AndroidPaths.scriptsDir(context)
            if (scriptsDir.isDirectory) {
                (scriptsDir.listFiles() ?: emptyArray())
                    .filter { it.isFile && (it.name.endsWith(".py") || it.name.endsWith(".config.json")) }
                    .sortedBy { it.name }
                    .forEach { f ->
                        try {
                            val text = f.readText(Charsets.UTF_8)
                            if (text.isNotBlank()) files["scripts/${f.name}"] = text
                        } catch (e: Exception) {
                            AgentLogger.log("Backup", "跳过不可读脚本 ${f.name}：${e.message}")
                        }
                    }
            }

            // 3) sessions 结构化（含图片 base64）
            val sessionsArr = JSONArray()
            list(context).forEach { meta ->
                val s = load(context, meta.id) ?: return@forEach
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
                                encodeBase64 = { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
                            ))
                        }
                    })
                })
            }

            // 4) memory 全字段
            val memoryArr = net.xinkong.furagent.shared.memory.MemoryBackup
                .toJsonArray(MemoryStore.backupEntries(context))

            val text = FullBackup.serialize(
                device = "android",
                settings = settingsObj,
                files = files,
                sessions = sessionsArr,
                memory = memoryArr
            )
            file.writeText(text, Charsets.UTF_8)
            AgentLogger.log("Backup", "全量备份导出：${file.absolutePath}（${files.size} 个配置文件）")
            file
        } catch (e: Exception) {
            AgentLogger.log("ERR", "全量导出失败：${e.describe}")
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

    /** 全量备份 v3 导入。导入前把将被改写的 SP/文件快照到 full_backup/<ts>/，失败回滚。 */
    fun importFull(context: Context, file: File, strategy: FullBackup.Strategy): FullImportResult {
        val root = context.filesDir
        val ts = DateFormats.formatFileTsNoMs()
        val backupDir = File(root, "full_backup/$ts")
        val backedUpFiles = mutableListOf<Pair<File, File>>()
        // SP 快照：name -> 全部键值（用普通 Map 保存原始类型）
        val spSnapshot = mutableMapOf<String, Map<String, Any?>>()

        fun backupFile(target: File) {
            if (!target.exists()) return
            val copy = File(backupDir, target.relativeTo(root).toString())
            try {
                copy.parentFile?.mkdirs()
                target.copyTo(copy, overwrite = true)
                backedUpFiles += copy to target
            } catch (e: Exception) {
                AgentLogger.log("Backup", "备份失败 ${target.name}：${e.message}")
            }
        }
        fun rollback() {
            backedUpFiles.forEach { (copy, target) ->
                try { copy.copyTo(target, overwrite = true) } catch (e: Exception) {
                    AgentLogger.log("ERR", "回滚失败 ${target.name}：${e.message}")
                }
            }
            spSnapshot.forEach { (name, kv) ->
                try {
                    val p = context.getSharedPreferences(name, Context.MODE_PRIVATE)
                    p.edit().clear().apply()
                    kv.forEach { (k, v) ->
                        when (v) {
                            is String -> p.edit().putString(k, v).apply()
                            is Boolean -> p.edit().putBoolean(k, v).apply()
                            is Int -> p.edit().putInt(k, v).apply()
                            is Long -> p.edit().putLong(k, v).apply()
                            is Float -> p.edit().putFloat(k, v).apply()
                            is Set<*> -> p.edit().putStringSet(k, v.map { it.toString() }.toSet()).apply()
                        }
                    }
                } catch (e: Exception) {
                    AgentLogger.log("ERR", "回滚 SP $name 失败：${e.message}")
                }
            }
        }

        return try {
            val parsed = FullBackup.parse(file.readText(Charsets.UTF_8))
            val overwrite = strategy == FullBackup.Strategy.OVERWRITE

            // 1) 预备份将被改写的 SP 和文件
            BACKUP_PREFS.forEach { name ->
                val p = context.getSharedPreferences(name, Context.MODE_PRIVATE)
                spSnapshot[name] = HashMap(p.all)
            }
            parsed.files.keys.forEach { rel ->
                if (!FullBackup.isSafeLogicalName(rel)) return@forEach
                val target = if (rel.startsWith("scripts/"))
                    File(AndroidPaths.scriptsDir(context), rel.removePrefix("scripts/"))
                else File(root, rel)
                // 外部脚本不能用 relativeTo(root)（会生成 ..），单独备份到 backupDir/scripts/。
                if (rel.startsWith("scripts/") && target.exists()) {
                    val copy = File(backupDir, rel)
                    try {
                        copy.parentFile?.mkdirs()
                        target.copyTo(copy, overwrite = true)
                        backedUpFiles += copy to target
                    } catch (e: Exception) {
                        AgentLogger.log("ERR", "备份脚本失败 $rel：${e.message}")
                    }
                } else backupFile(target)
            }

            // 2) 写回 SP（覆盖=清空后全写；合并=只补缺失键）
            var settingsRestored = false
            parsed.settings?.let { settingsObj ->
                settingsObj.keys().forEach { spName ->
                    val node = settingsObj.optJSONObject(spName) ?: return@forEach
                    val p = context.getSharedPreferences(spName, Context.MODE_PRIVATE)
                    val editor = p.edit()
                    if (overwrite) editor.clear()
                    node.keys().forEach { k ->
                        if (!overwrite && p.contains(k)) return@forEach // MERGE：保留本地已有键
                        when (val v = node.opt(k)) {
                            is String -> editor.putString(k, v)
                            is Boolean -> editor.putBoolean(k, v)
                            is Int -> editor.putInt(k, v)
                            is Long -> editor.putLong(k, v)
                            is Double -> editor.putFloat(k, v.toFloat())
                            is JSONArray -> {
                                val set = (0 until v.length()).map { v.optString(it) }.toSet()
                                editor.putStringSet(k, set)
                            }
                        }
                    }
                    editor.apply()
                    settingsRestored = true
                }
            }

            // 3) 写回 files
            var filesWritten = 0
            parsed.files.forEach { (rel, content) ->
                if (!FullBackup.isSafeLogicalName(rel)) return@forEach
                val target = if (rel.startsWith("scripts/"))
                    File(AndroidPaths.scriptsDir(context), rel.removePrefix("scripts/"))
                else File(root, rel)
                if (!overwrite && target.exists()) return@forEach
                target.parentFile?.mkdirs()
                target.writeText(content, Charsets.UTF_8)
                filesWritten++
            }

            // 4) 会话：覆盖先清空；用 idMap 保留 parentId 引用
            if (overwrite) {
                sessionsDir(context).listFiles()?.forEach { it.delete() }
                pendingSessionSaves.clear()
                synchronized(indexLock) { cachedIndex = null; cachedIndexMtime = -1L }
            }
            val importedImagesDir = File(root, "imported_images")
            val sessionCount = parseV3Sessions(context, parsed.sessions, importedImagesDir, overwrite)
            flushPending(context)
            rebuildIndex(context)

            // 5) 记忆
            val memoryCount = parsed.memory?.let { arr ->
                val entries = net.xinkong.furagent.shared.memory.MemoryBackup.parseArray(arr)
                MemoryStore.restoreAll(context, entries, replaceExisting = overwrite)
            } ?: 0

            FullImportResult(
                ok = true, sessions = sessionCount, memory = memoryCount,
                files = filesWritten, settingsRestored = settingsRestored, backupDir = backupDir.absolutePath
            )
        } catch (e: Exception) {
            rollback()
            AgentLogger.log("ERR", "全量导入失败：${e.describe}")
            FullImportResult(ok = false, backupDir = backupDir.absolutePath, error = "导入失败：${e.message}")
        }
    }

    /** 从 v3 sessions 重建会话；新 id + parentId 映射，避免子会话隐藏。 */
    private fun parseV3Sessions(
        context: Context,
        arr: JSONArray?,
        importedImagesDir: File,
        overwrite: Boolean
    ): Int {
        if (arr == null) return 0
        if (!importedImagesDir.exists()) importedImagesDir.mkdirs()
        val idMap = HashMap<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val oldId = o.optString("id", "")
            if (oldId.isNotBlank()) idMap[oldId] = UUID.randomUUID().toString()
        }
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val newId = idMap[o.optString("id", "")] ?: UUID.randomUUID().toString()
            if (!overwrite && File(sessionsDir(context), "$newId.json").exists()) continue
            val msgs = mutableListOf<ChatMessage>()
            o.optJSONArray("messages")?.let { mArr ->
                for (j in 0 until mArr.length()) {
                    val m = mArr.optJSONObject(j) ?: continue
                    parseChatMessageFromJson(m, importedImagesDir)?.let { msgs.add(it) }
                }
            }
            val oldParent = o.optString("parentId", "").takeIf { it.isNotBlank() }
            save(context, Session(
                id = newId,
                title = o.optString("title", "导入会话"),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                messages = msgs,
                parentId = oldParent?.let { idMap[it] },
                systemPrompt = o.optString("systemPrompt", "").takeIf { it.isNotEmpty() },
                sampling = SessionSamplingCodec.parse(o),
                titleLocked = if (o.has("titleLocked")) o.optBoolean("titleLocked", false) else null,
                groupId = o.optString("groupId", ""),
                pinned = if (o.has("pinned")) o.optBoolean("pinned", false) else null
            ))
            count++
        }
        return count
    }

    fun exportAll(context: Context, prefs: android.content.SharedPreferences): File? {
        return try {
            val exportDir = File(SDCARD_PATH, "FurAgent/backup")
            if (!exportDir.exists()) exportDir.mkdirs()
            val ts = DateFormats.formatFileTsNoMs()
            val file = File(exportDir, "backup_$ts.json")

            val root = JSONObject()

            val sessionsArr = JSONArray()
            list(context).forEach { meta ->
                val s = load(context, meta.id) ?: return@forEach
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
                                encodeBase64 = { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
                            ))
                        }
                    })
                })
            }
            root.put("sessions", sessionsArr)

            root.put("settings", JSONObject().apply {
                put("profiles", buildProfilesArray(prefs))
                put("currentProfileId", prefs.getString("current_profile_id", "") ?: "")
                put("maxTurns", prefs.getInt("max_turns", 20))
                put("maxToolCallLoops", prefs.getInt("max_tool_call_loops", 20))
                put("systemPromptAddon", prefs.getString("custom_system", "") ?: "")
                put("autoSpeak", prefs.getBoolean("auto_speak_replies", false))
                put("requireConfirmWrite", prefs.getBoolean("confirm_write", true))
                put("requireConfirmDelete", prefs.getBoolean("confirm_delete", true))
                put("requireConfirmShell", prefs.getBoolean("confirm_shell", true))
                put("requireConfirmPython", prefs.getBoolean("confirm_python", true))
                put("requireConfirmUiAction", prefs.getBoolean("confirm_ui_action", false))
                put("requireConfirmRemoteCall", if (prefs.contains("confirm_remote_call"))
                    prefs.getBoolean("confirm_remote_call", true) else true)
                put("showTokenBar", prefs.getBoolean("show_token_bar", false))
                put("showModifiedFiles", prefs.getBoolean("show_modified_files", false))
                put("enableNewSessionSuggest", prefs.getBoolean("enable_new_session_suggest", false))
                put("fileBackupEnabled", prefs.getBoolean("file_backup_enabled", true))
                put("receiveDir", prefs.getString("pc_receive_dir", "/sdcard/FurAgent/downloads")
                    ?: "/sdcard/FurAgent/downloads")
                put("themeMode", prefs.getString("theme_mode", "system") ?: "system")
                put("imageCompress", prefs.getBoolean("image_compress", true))
                put("imageCompressQuality", prefs.getInt("image_compress_quality", 70))
                put("imageCompressMaxDim", prefs.getInt("image_compress_max_dim", 1280))
                put("disabledTools", JSONArray().apply {
                    StringSetCodec.decode(prefs.getString("disabled_tools", "")).forEach { put(it) }
                })
                put("enableMemory", prefs.getBoolean("enable_memory", true))
                put("notificationMode", prefs.getString("notification_mode", "off") ?: "off")
                put("notifyTools", JSONArray().apply {
                    StringSetCodec.decode(prefs.getString("notify_tools", "")).forEach { put(it) }
                })
                put("pcBridgeEnabled", prefs.getBoolean("pc_bridge_enabled", false))
                put("pcBridgeHost", prefs.getString("pc_bridge_host", "") ?: "")
                put("pcBridgePort", prefs.getInt("pc_bridge_port", 8425))
                put("pcBridgeToken", prefs.getString("pc_bridge_token", "") ?: "")
                put("floatingWindowEnabled", prefs.getBoolean("floating_window_enabled", true))
                put("imageProfileId", prefs.getString("image_profile_id", "") ?: "")
                put("subAgentProfileId", prefs.getString("sub_agent_profile_id", "") ?: "")
                put("enableThinking", prefs.getBoolean("enable_thinking", false))
            })

            // 阶段 0（BUG-1）：备份必须保留记忆的全部字段，否则恢复会改变用户意图。
            // 用共享字段契约序列化，与 Desktop 端保持同一套字段。
            val backup = net.xinkong.furagent.shared.memory.MemoryBackup
            root.put("memory", backup.toJsonArray(MemoryStore.backupEntries(context)))
            root.put(net.xinkong.furagent.shared.memory.MemoryFormat.VERSION_KEY, backup.FORMAT_VERSION)

            file.writeText(root.toString(2), Charsets.UTF_8)
            file
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "导出备份失败：${e.describe}"
            )
            null
        }
    }

    private fun buildProfilesArray(prefs: android.content.SharedPreferences): JSONArray {
        val out = JSONArray()
        val profilesStr = prefs.getString("model_profiles", "") ?: ""
        if (profilesStr.isBlank()) return out
        try {
            val arr = JSONArray(profilesStr)
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val key = p.optString("apiKey", "")
                out.put(JSONObject().apply {
                    put("id", p.optString("id", ""))
                    put("name", p.optString("name", ""))
                    put("baseUrl", p.optString("baseUrl", ""))
                    put("model", p.optString("model", ""))
                    put("apiKey", if (key.isBlank()) "" else SecretCodec.obfuscate(key))
                    put("isBuiltIn", p.optBoolean("isBuiltIn", false))
                    put("supportsDisableThinking", p.optBoolean("supportsDisableThinking", true))
                    put("supportsThinking", p.optBoolean("supportsThinking", true))
                    put("supportsVision", p.optBoolean("supportsVision", true))
                    put("temperature", p.optDouble("temperature", 0.1))
                })
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "构建 profiles 数组失败：${e.describe}"
            )
        }
        return out
    }

    /**
     * 单条会话/消息脏数据不再让整个导入失败。
     *
     * 返回值从 Triple<Int, Int, Boolean> 改成 ImportAllResult，
     * 直接带上恢复后的 AppSettings，避免调用方漏刷内存。
     */
    fun importAll(
        context: Context,
        prefs: android.content.SharedPreferences,
        file: File,
        replaceExisting: Boolean = false
    ): ImportAllResult {
        // 阶段 0（BUG-1）：导入前快照。任何一步失败都回滚记忆，
        // 满足「导入失败不会破坏原有记忆」——不能因为修数据契约反而丢数据。
        // null 表示快照读取失败——此时绝不能回滚写空，否则反而破坏原数据。
        val memoryBefore: List<net.xinkong.furagent.shared.memory.MemoryBackup.Entry>? = try {
            MemoryStore.backupEntries(context)
        } catch (_: Exception) {
            null
        }
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (!root.has("sessions") && !root.has("memory") && !root.has("settings")) {
                return ImportAllResult(-1, -1, null)
            }

            if (replaceExisting) {
                sessionsDir(context).listFiles()?.forEach { it.delete() }
                MemoryStore.clear(context)
                pendingSessionSaves.clear()
                synchronized(indexLock) {
                    cachedIndex = null
                    cachedIndexMtime = -1L
                }
            }

            var sessionCount = 0
            var memoryCount = 0
            var restoredSettings: AppSettings? = null

            val importedImagesDir = File(context.filesDir, "imported_images")
            if (!importedImagesDir.exists()) importedImagesDir.mkdirs()

            // 导出补上 parentId 后，导入必须把旧 id 映射到新生成的 id：
            // 否则子会话的 parentId 指向备份里的旧母会话（本库里不存在），
            // list() 按 parentId == null 过滤时会把子会话整个隐藏。映射不到的父 id 置 null。
            val sessionsArr = root.optJSONArray("sessions")
            val idMap = HashMap<String, String>()
            sessionsArr?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val oldId = o.optString("id", "")
                    if (oldId.isNotBlank()) idMap[oldId] = UUID.randomUUID().toString()
                }
            }
            sessionsArr?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val msgs = mutableListOf<ChatMessage>()
                    o.optJSONArray("messages")?.let { mArr ->
                        for (j in 0 until mArr.length()) {
                            val m = mArr.optJSONObject(j) ?: continue
                            val msg = parseChatMessageFromJson(m, importedImagesDir)
                            if (msg != null) msgs.add(msg)
                        }
                    }
                    val oldId = o.optString("id", "")
                    val newId = idMap[oldId] ?: UUID.randomUUID().toString()
                    val oldParent = o.optString("parentId", "").takeIf { it.isNotBlank() }
                    val newParent = oldParent?.let { idMap[it] }
                    save(context, Session(
                        id = newId,
                        title = o.optString("title", "导入会话"),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                        messages = msgs,
                        parentId = newParent,
                        systemPrompt = o.optString("systemPrompt", "").takeIf { it.isNotEmpty() },
                        sampling = SessionSamplingCodec.parse(o),
                        titleLocked = if (o.has("titleLocked")) o.optBoolean("titleLocked", false) else null
                    ))
                    sessionCount++
                }
            }

            // 阶段 0（BUG-1）：用共享字段契约解析并恢复，保留
            // id / enabled / injectMode / sessionId / createdAt 全部字段。
            // 旧版备份只含 content/createdAt，parse 会按兼容规则补默认值。
            root.optJSONArray("memory")?.let { arr ->
                val entries = net.xinkong.furagent.shared.memory.MemoryBackup.parseArray(arr)
                memoryCount = MemoryStore.restoreAll(context, entries, replaceExisting)
            }

            root.optJSONObject("settings")?.let { s ->
                prefs.edit {
                    s.optJSONArray("profiles")?.let { arr ->
                        if (arr.length() > 0) {
                            val out = JSONArray()
                            for (i in 0 until arr.length()) {
                                val p = arr.optJSONObject(i) ?: continue
                                val key = p.optString("apiKey", "")
                                p.put("apiKey", SecretCodec.decryptOrNull(key) ?: "")
                                out.put(p)
                            }
                            putString("model_profiles", out.toString())
                        }
                    }
                    s.optString("currentProfileId", "").takeIf { it.isNotBlank() }?.let {
                        putString("current_profile_id", it)
                    }

                    putString("custom_system", s.optString("systemPromptAddon", ""))
                    putInt("max_turns", s.optInt("maxTurns", 20).coerceIn(1, 100))
                    putInt("max_tool_call_loops", s.optInt("maxToolCallLoops", 20).coerceIn(5, 100))
                    putBoolean("auto_speak_replies", s.optBoolean("autoSpeak", false))
                    putBoolean("confirm_write", s.optBoolean("requireConfirmWrite", true))
                    putBoolean("confirm_delete", s.optBoolean("requireConfirmDelete", true))
                    putBoolean("confirm_shell", s.optBoolean("requireConfirmShell", true))
                    putBoolean("confirm_python", s.optBoolean("requireConfirmPython", true))
                    putBoolean("confirm_ui_action", s.optBoolean("requireConfirmUiAction", false))
                    putBoolean("confirm_remote_call", s.optBoolean("requireConfirmRemoteCall", true))
                    putBoolean("show_token_bar", s.optBoolean("showTokenBar", false))
                    putBoolean("show_modified_files", s.optBoolean("showModifiedFiles", false))
                    putBoolean("enable_new_session_suggest", s.optBoolean("enableNewSessionSuggest", false))
                    putBoolean("file_backup_enabled", s.optBoolean("fileBackupEnabled", true))
                    putString("pc_receive_dir", s.optString("receiveDir", "/sdcard/FurAgent/downloads"))
                    putString("theme_mode", s.optString("themeMode", "system"))
                    putBoolean("image_compress", s.optBoolean("imageCompress", true))
                    putInt("image_compress_quality", s.optInt("imageCompressQuality", 70).coerceIn(30, 100))
                    putInt("image_compress_max_dim", s.optInt("imageCompressMaxDim", 1280).coerceIn(320, 4096))
                    putString("disabled_tools", StringSetCodec.encode(StringSetCodec.decodeJsonArray(s.optJSONArray("disabledTools"))))
                    putBoolean("enable_memory", s.optBoolean("enableMemory", true))
                    putString("notification_mode", s.optString("notificationMode", "off"))
                    putString("notify_tools", StringSetCodec.encode(StringSetCodec.decodeJsonArray(s.optJSONArray("notifyTools"))))
                    putBoolean("pc_bridge_enabled", s.optBoolean("pcBridgeEnabled", false))
                    putString("pc_bridge_host", s.optString("pcBridgeHost", ""))
                    putInt("pc_bridge_port", s.optInt("pcBridgePort", 8425).coerceIn(1, 65535))
                    putString("pc_bridge_token", s.optString("pcBridgeToken", ""))
                    putBoolean("floating_window_enabled", s.optBoolean("floatingWindowEnabled", true))
                    putString("image_profile_id", s.optString("imageProfileId", ""))
                    putString("sub_agent_profile_id", s.optString("subAgentProfileId", ""))
                    putBoolean("enable_thinking", s.optBoolean("enableThinking", false))
                }
                // 反读一次，得到 deobfuscate 后的 AppSettings，
                // 保证 API Key、路径等字段就是内存里可用的最新值，
                // 调用方拿到后直接用即可，不需要自己再 SettingsStore.load。
                restoredSettings = SettingsStore.load(prefs)
            }

            // save() 是 500ms 节流的异步写；不先 flush 就 rebuildIndex 会扫到尚未落盘的
            // 磁盘状态，把刚导入的会话索引冲成旧值（表现为「导入成功但列表看不到」）。
            flushPending(context)
            rebuildIndex(context)
            ImportAllResult(sessionCount, memoryCount, restoredSettings)
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "导入备份失败（${file.name}）：${e.describe}"
            )
            // 失败回滚：把记忆恢复到导入前快照，避免「导入失败但记忆已被改坏」。
            // 快照读取失败（null）时不回滚，以免写空反而破坏原数据。
            if (memoryBefore != null) {
                try {
                    MemoryStore.restoreAll(context, memoryBefore, replaceExisting = true)
                } catch (rb: Exception) {
                    AgentLogger.log(
                        "ERR",
                        "导入失败后回滚记忆也失败：${rb.describe}"
                    )
                }
            }
            ImportAllResult(-1, -1, null)
        }
    }
}