package net.xinkong.furagent.data

import net.xinkong.furagent.shared.util.describe

import android.content.Context
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.context.LegacyPromptAdapter.MAX_ENTRY_CHARS
import net.xinkong.furagent.shared.context.LegacyPromptAdapter.MAX_PROMPT_CHARS
import net.xinkong.furagent.shared.util.FileRecovery
import java.io.File
import java.util.*

data class Memory(
    val id: String,
    val content: String,
    val createdAt: Long,
    /** 信息时点（日期字符串，YYYY/YYYY-MM/YYYY-MM-DD）：空串表示未标注，退化用 createdAt。 */
    val observedAt: String = "",
    /**
     * 是否注入 system prompt。
     * 新建的记忆默认 true；用户可在记忆列表手动关闭某条。
     * 反序列化时默认 true，保证旧数据不丢失。
     */
    val enabled: Boolean = true,
    /**
     * 注入模式：always=每轮常驻，query=只进检索索引不常驻。
     *
     * 这是「减少 token 消耗」的核心开关：项目笔记 / 工作日志 / 会话摘要
     * 默认 query，只有身份与偏好类信息常驻。
     * 旧数据没有这个字段，反序列化时按 always 处理，行为不变。
     */
    val injectMode: String = net.xinkong.furagent.shared.memory.MemoryPolicy.MODE_ALWAYS,
    /**
     * 会话摘要专用：对应会话 id。
     * 普通记忆为空串；会话摘要填对应 sessionId，用于幂等覆盖。
     */
    val sessionId: String = "",
    /**
     * 会话摘要专用：摘要生成详情（JSON 字符串）。
     * 桌面端与 shared MemoryRecord 都有此字段；移动端曾漏掉，导致同步过来的详情丢失。
     */
    val summaryDetail: String = "",
    /** 分组作用域。空串=全局可见；非空=仅该分组可见。 */
    val groupId: String = "",
    /** active=正常；disputed=AI 复核判定过时，退出注入但不删除。与 enabled 正交。 */
    val lifecycle: String = net.xinkong.furagent.shared.memory.MemoryRecord.LIFECYCLE_ACTIVE,
    /** 被哪条记忆替代（可逆）。 */
    val supersededBy: String = ""
)

object MemoryStore {
    private const val FILE_NAME = "memory.json"

    /** 单条记忆注入时最多保留的字符数；完整原文仍可用 kb_search 取。 */
    /** 整个记忆块最多占多少字符，防止长记忆把上下文吃满。 */

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    // 内存缓存。
    // 每轮对话组装 prompt 都会调 toPromptString -> list()，如果每次都读盘解析 JSON，
    // 记忆条目多了会严重拖慢 Agent 响应速度。
    @Volatile private var cachedMemories: List<Memory>? = null
    @Volatile private var cachedFileMtime: Long = -1L

    /**
     * 读-改-写 互斥锁。
     *
     * 所有「list() 取快照 → 改 → save() 写回」的操作都必须持有这把锁，
     * 否则并行调用会互相覆盖：
     *   T1 读到 [A,B,C]，T2 也读到 [A,B,C]
     *   T1 删 A 写回 [B,C]，T2 删 B 写回 [A,C]  ← A 复活了
     * 两次调用都返回成功，但实际只删掉一条。
     *
     * 用 MemoryStore 单例本身当锁，保证全进程唯一。
     */
    private val writeLock = Any()

    private fun atomicWrite(target: File, content: String) {
        net.xinkong.furagent.shared.util.JsonFile.atomicWrite(target, content)
    }

    /**
     * 读取全部记忆。
     *
     * P0 已修 单条容错 + FileRecovery
     * 反序列化 enabled，缺省 true
     *
     * 缓存关键 按 createdAt 升序（旧 → 新）。
     * 记忆会拼进 system prompt，顺序稳定才能保住前缀缓存。
     */
    fun list(context: Context): List<Memory> {
        return try {
            val f = file(context)
            if (!f.exists()) {
                cachedMemories = emptyList()
                cachedFileMtime = 0L
                return emptyList()
            }
            
            // 检查缓存。先保存一份局部引用，避免并发 clear() 时 cachedMemories 变 null
            val cached = cachedMemories
            val currentMtime = f.lastModified()
            if (cached != null && cachedFileMtime == currentMtime) {
                return cached
            }

            // 工程包 A：字段解析统一走 MemoryRepository，平台层只保留缓存 / UUID 兜底 / I/O。
            // 空 id 仍按本端历史行为生成 UUID（通过 emptyIdFactory 注入，保持身份契约不变）。
            val repo = net.xinkong.furagent.shared.memory.MemoryRepository
            val list = repo.parse(
                text = f.readText(Charsets.UTF_8),
                emptyIdFactory = { UUID.randomUUID().toString() },
            ).map { rec ->
                Memory(
                    id = rec.id,
                    content = rec.content,
                    createdAt = rec.createdAt,
                    observedAt = rec.observedAt,
                    enabled = rec.enabled,
                    injectMode = rec.injectMode,
                    sessionId = rec.sessionId,
                    summaryDetail = rec.summaryDetail,
                    groupId = rec.groupId,
                    lifecycle = rec.lifecycle,
                    supersededBy = rec.supersededBy
                )
            }
            cachedMemories = list
            cachedFileMtime = currentMtime
            list
        } catch (e: Exception) {
            AgentLogger.log(
                "Memory",
                "读取记忆失败，已备份损坏文件：${e.describe}"
            )
            FileRecovery.backupCorrupted(file(context))
            emptyList()
        }
    }

    fun search(context: Context, query: String): List<Memory> {
        val q = query.lowercase()
        return list(context).filter { it.content.lowercase().contains(q) }
    }

    fun add(
        context: Context,
        content: String,
        injectMode: String? = null,
        observedAt: String = "",
        groupId: String = ""
    ): Memory = synchronized(writeLock) {
        val current = list(context).toMutableList()
        // 重复内容不删除旧条目，避免已有记忆位置变化。
        current.firstOrNull { it.content == content }?.let { return it }
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        val mode = injectMode?.let { policy.normalize(it) } ?: policy.autoMode(content)
        val m = Memory(
            id = UUID.randomUUID().toString(),
            content = content,
            createdAt = System.currentTimeMillis(),
            observedAt = observedAt,
            enabled = true, // 新建默认开启
            injectMode = mode,
            groupId = groupId.trim()
        )
        // 追加到尾部（list() 已按 createdAt 升序）
        current.add(m)
        // 记忆是用户资产，不设上限
        save(context, current)
        m
    }

    fun addAll(context: Context, contents: List<String>): Int = synchronized(writeLock) {
        if (contents.isEmpty()) return@synchronized 0
        val current = list(context).toMutableList()
        val existing = current.map { it.content }.toHashSet()
        var added = 0
        for (c in contents) {
            val trimmed = c.trim()
            if (trimmed.isBlank() || trimmed in existing) continue
            // 追加到尾部
            current.add(Memory(
                id = UUID.randomUUID().toString(),
                content = trimmed,
                createdAt = System.currentTimeMillis(),
                enabled = true // 默认开启
            ))
            existing.add(trimmed)
            added++
        }
        if (added > 0) {
            // 记忆是用户资产，不设上限
            save(context, current)
        }
        added
    }

    // ---------------- 备份恢复（阶段 0 · BUG-1） ----------------

    private fun toBackupEntry(m: Memory) = net.xinkong.furagent.shared.memory.MemoryBackup.Entry(
        id = m.id,
        content = m.content,
        createdAt = m.createdAt,
        observedAt = m.observedAt,
        enabled = m.enabled,
        injectMode = m.injectMode,
        sessionId = m.sessionId,
        groupId = m.groupId,
        summaryDetail = "" // Android 端 Memory 无此字段，导出空串，契约仍统一
    )

    private fun fromBackupEntry(e: net.xinkong.furagent.shared.memory.MemoryBackup.Entry): Memory {
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        return Memory(
            id = e.id.ifBlank { UUID.randomUUID().toString() },
            content = e.content,
            createdAt = e.createdAt,
            observedAt = e.observedAt,
            enabled = e.enabled,
            // 旧版备份缺 injectMode 时，按与 load 一致的旧数据规则即时归类。
            injectMode = if (e.injectMode.isBlank())
                policy.autoMode(e.content, e.sessionId)
            else policy.normalize(e.injectMode),
            sessionId = e.sessionId,
            groupId = e.groupId,
            summaryDetail = e.summaryDetail
        )
    }

    /**
     * 备份导出的记忆数组：全字段序列化，与 memory.json 契约一致。
     * 旧实现只写 id/content/createdAt，导致恢复时权限与关联全丢。
     */
    fun backupEntries(context: Context): List<net.xinkong.furagent.shared.memory.MemoryBackup.Entry> =
        list(context).map { toBackupEntry(it) }

    /**
     * 备份恢复的唯一入口：保留 id / enabled / injectMode / sessionId。
     *
     * @param replaceExisting true=清空后整体恢复（用于用户显式选择的「替换」）；
     *   false=合并导入，走 [MemoryBackup.merge] 的冲突策略：
     *   同 id 同内容跳过、同 id 不同内容保留本地、无 id 才生成新 id。
     * 返回实际写入的条目数。
     */
    fun restoreAll(
        context: Context,
        entries: List<net.xinkong.furagent.shared.memory.MemoryBackup.Entry>,
        replaceExisting: Boolean
    ): Int = synchronized(writeLock) {
        val backup = net.xinkong.furagent.shared.memory.MemoryBackup
        val finalEntries = if (replaceExisting) {
            entries.map {
                if (it.id.isBlank()) it.copy(id = UUID.randomUUID().toString()) else it
            }
        } else {
            val local = list(context).map { toBackupEntry(it) }
            backup.merge(local, entries) { UUID.randomUUID().toString() }.entries
        }
        val restored = finalEntries.map { fromBackupEntry(it) }
        // 用 save 的原子写；恢复是全量替换，不保留导入前的本地状态。
        save(context, restored)
        // 用户显式恢复的 id 必须重新可见，撤销对应墓碑。
        net.xinkong.furagent.shared.memory.MemoryTombstones.unmark(context.filesDir, restored.map { it.id })
        restored.size
    }

    fun update(context: Context, id: String, newContent: String) = synchronized(writeLock) {
        val current = list(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx >= 0) {
            current[idx] = current[idx].copy(content = newContent)
            save(context, current)
        }
    }

    /**
     * save(memory_id=...) 的覆盖入口：只改指定 id，不新建条目。
     * 返回 false 表示 id 不存在——调用方必须如实报错，不能回退成新建（那正是重复条目的来源）。
     */
    fun updateById(
        context: Context,
        id: String,
        newContent: String,
        injectMode: String?,
        observedAt: String?,
    ): Boolean = synchronized(writeLock) {
        val current = list(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        val prev = current[idx]
        current[idx] = prev.copy(
            content = newContent,
            injectMode = injectMode?.let { policy.normalize(it) } ?: prev.injectMode,
            observedAt = observedAt?.takeIf { it.isNotBlank() } ?: prev.observedAt,
        )
        save(context, current)
        true
    }

    /** 同步应用后清缓存：restoreMtime 会把 mtime 改成来源端的值，单靠 mtime 可能漏判。 */
    fun invalidateCache() {
        cachedMemories = null
        cachedFileMtime = -1L
    }

    /**
     * 切换单条记忆的启用状态。
     * 关闭后该条不注入 system prompt，但仍留在列表可随时重开。
     */
    fun setEnabled(context: Context, id: String, enabled: Boolean) = synchronized(writeLock) {
        val current = list(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx >= 0) {
            current[idx] = current[idx].copy(enabled = enabled)
            save(context, current)
        }
    }

    /** 把一条记忆归入指定分组（groupId 空=全局）。供分组记忆面板按条目勾选使用。 */
    fun setGroup(context: Context, id: String, groupId: String) = synchronized(writeLock) {
        val current = list(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx >= 0) {
            current[idx] = current[idx].copy(groupId = groupId.trim())
            save(context, current)
        }
    }

    /**
     * 删除一条记忆。
     *
     * 必须持锁：并行删多条时，无锁的「读-改-写」会互相覆盖，
     * 表现为「提示删除成功但列表没变」。
     *
     * @return 是否真的删掉了（id 不存在时返回 false）
     */
    fun remove(context: Context, id: String): Boolean = synchronized(writeLock) {
        val current = list(context).toMutableList()
        val removed = current.removeAll { it.id == id }
        if (removed) {
            save(context, current)
            // 墓碑必须落盘，否则对端旧副本会在下次同步把这条记忆并回来。
            net.xinkong.furagent.shared.memory.MemoryTombstones.mark(context.filesDir, listOf(id))
        }
        removed
    }

    /**
     * 新增一条会话摘要（幂等：同 sessionId 只保留一条）。
     * 调用前应先 [removeBySessionId]。
     */
    fun addSessionSummary(
        context: Context,
        sessionId: String,
        content: String,
        detail: String = ""
    ): Memory = synchronized(writeLock) {
        val current = list(context).toMutableList()
        val m = Memory(
            id = UUID.randomUUID().toString(),
            content = content,
            createdAt = System.currentTimeMillis(),
            enabled = true,
            // 会话摘要是过程性信息，只进检索索引，不常驻 prompt。
            injectMode = net.xinkong.furagent.shared.memory.MemoryPolicy.MODE_QUERY,
            sessionId = sessionId,
            // 桌面端一直传 detail（摘要来源/时间范围），移动端曾漏传导致详情丢失。
            summaryDetail = detail
        )
        current.add(m)
        save(context, current)
        m
    }

    /** 修改一条记忆的注入模式。返回是否真的改了。 */
    fun setMode(context: Context, id: String, mode: String): Boolean = synchronized(writeLock) {
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        val next = policy.normalize(mode)
        val current = list(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0 || current[idx].injectMode == next) return@synchronized false
        current[idx] = current[idx].copy(injectMode = next)
        save(context, current)
        true
    }

    /** 删除某个会话的摘要（会话删除 / 重新摘要前调用）。 */
    fun removeBySessionId(context: Context, sessionId: String) = synchronized(writeLock) {
        if (sessionId.isBlank()) return@synchronized
        val current = list(context).toMutableList()
        val ids = current.filter { it.sessionId == sessionId }.map { it.id }
        if (current.removeAll { it.sessionId == sessionId }) {
            save(context, current)
            net.xinkong.furagent.shared.memory.MemoryTombstones.mark(context.filesDir, ids)
        }
    }

    fun clear(context: Context) = synchronized(writeLock) {
        try {
            // 全清也要留墓碑，否则对端会把整份旧记忆同步回来。
            net.xinkong.furagent.shared.memory.MemoryTombstones.mark(
                context.filesDir, list(context).map { it.id }
            )
            file(context).delete()
            cachedMemories = emptyList()
            cachedFileMtime = 0L
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "清空记忆失败：${e.describe}"
            )
        }
    }

    /** 执行期过时闭环：标记 disputed / 恢复 active。不删除内容，随时可逆。 */
    fun setLifecycle(context: Context, id: String, lifecycle: String): Boolean = synchronized(writeLock) {
        val current = list(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        current[idx] = current[idx].copy(lifecycle = lifecycle)
        save(context, current)
        true
    }

    private fun save(context: Context, list: List<Memory>) {
        try {
            // 工程包 A：序列化统一走 MemoryRepository，保证双端字段名一致。
            val repo = net.xinkong.furagent.shared.memory.MemoryRepository
            val records = list.map {
                net.xinkong.furagent.shared.memory.MemoryRecord(
                    id = it.id,
                    content = it.content,
                    createdAt = it.createdAt,
                    observedAt = it.observedAt,
                    enabled = it.enabled,
                    injectMode = it.injectMode,
                    sessionId = it.sessionId,
                    summaryDetail = it.summaryDetail,
                    groupId = it.groupId,
                    lifecycle = it.lifecycle,
                    supersededBy = it.supersededBy
                )
            }
            atomicWrite(file(context), repo.serialize(records))
            // 写入后刷新缓存
            cachedMemories = list
            cachedFileMtime = file(context).lastModified()
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "保存记忆失败（${list.size} 条）：${e.describe}"
            )
        }
    }

    /**
     * 只注入 enabled=true 且 injectMode=always 的记忆。
     *
     * 「仅查询」记忆不在这里出现，但仍进 KnowledgeIndex 检索索引，
     * kb_search 能查到——这正是它与 enabled=false 的区别。
     *
     * 另外加了两道预算：单条 [MAX_ENTRY_CHARS] 与总量 [MAX_PROMPT_CHARS]。
     * 只按条数截断时，几条超长记忆就能把上下文吃满，而且长尾信息（项目笔记）
     * 往往最占地方。预算按分组填充，优先级：偏好 > 用户事实 > 项目 > 日志。
     */
    fun toPromptString(
        context: Context, maxEntries: Int = 20, query: String = "", groupId: String? = null
    ): String {
        // 工程包 C：渲染委托给 shared LegacyPromptAdapter，双端共用一套分组/预算语义。
        // 平台层只负责：取记忆、检索命中、Memory→MemoryRecord 投影。
        val records = list(context).map {
            net.xinkong.furagent.shared.memory.MemoryRecord(
                id = it.id, content = it.content, createdAt = it.createdAt,
                observedAt = it.observedAt,
                enabled = it.enabled, injectMode = it.injectMode, sessionId = it.sessionId,
                summaryDetail = it.summaryDetail,
                groupId = it.groupId, lifecycle = it.lifecycle, supersededBy = it.supersededBy
            )
        }
        val scoped = if (groupId == null) records else records.filter {
            net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, groupId)
        }
        val eligible = net.xinkong.furagent.shared.context.LegacyPromptAdapter.eligibleAlways(scoped)
        if (eligible.isEmpty()) return ""

        val hits = if (query.isNotBlank()) {
            try {
                val ki = net.xinkong.furagent.shared.knowledge.KnowledgeIndex
                ki.search(context.filesDir, query, maxEntries, setOf(ki.SCOPE_MEMORY), groupId)
                    .map { it.id.substringBefore('#') }
            } catch (_: Exception) { emptyList() }
        } else emptyList()

        return net.xinkong.furagent.shared.context.LegacyPromptAdapter
            .render(eligible, maxEntries, query, hits).text
    }
}