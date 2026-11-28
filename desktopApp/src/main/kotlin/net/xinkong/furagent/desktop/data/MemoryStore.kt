package net.xinkong.furagent.desktop.data

import net.xinkong.furagent.shared.context.LegacyPromptAdapter.MAX_ENTRY_CHARS
import net.xinkong.furagent.shared.context.LegacyPromptAdapter.MAX_PROMPT_CHARS
import net.xinkong.furagent.shared.util.describe

import net.xinkong.furagent.desktop.system.DesktopLogger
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
    /** 注入模式：always=每轮常驻，query=只进检索索引不常驻。缺省按 always 兼容旧数据。 */
    val injectMode: String = net.xinkong.furagent.shared.memory.MemoryPolicy.MODE_ALWAYS,
    /**
     * 会话摘要专用：来源会话 id。
     * 普通记忆为空串；会话摘要填对应 sessionId，用于幂等覆盖。
     */
    val sessionId: String = "",
    /**
     * 会话摘要专用：摘要生成详情（JSON 字符串）。
     * 包含提取到的工具/路径/命令/高频词、喂给模型的 prompt、模型原始输出。
     * 普通记忆为空串。
     */
    val summaryDetail: String = "",
    /** 分组作用域。空串=全局可见；非空=仅该分组可见。 */
    val groupId: String = "",
    /**
     * 记忆生命周期。active 常驻/可检索；disputed = AI 复核后判定过时，退出注入但不删除。
     * 与 enabled 正交：enabled 是用户许可，lifecycle 是事实时效。
     */
    val lifecycle: String = net.xinkong.furagent.shared.memory.MemoryRecord.LIFECYCLE_ACTIVE,
    /** 被哪条记忆替代（可逆，用户可 unmerge）。 */
    val supersededBy: String = ""
)

object MemoryStore {

    // 原先硬上限 200 条，超出后 takeLast 会静默丢弃最旧的普通记忆。
    // 记忆是用户资产，改为不设上限（条目本身很小，检索直接读文件）。

    private fun file(): File = File(DesktopPaths.dataDir(), "memory.json")

    // 内存缓存：避免每次操作都读盘解析 JSON
    @Volatile private var cachedMemories: List<Memory>? = null
    @Volatile private var cachedMtime: Long = -1L
    private val cacheLock = Any()

    /**
     * 读-改-写 互斥锁。
     *
     * cacheLock 只保护缓存字段本身；这把锁保护「list() 取快照 → 改 → save() 写回」
     * 整个事务。没有它，并行删两条记忆会互相覆盖：
     *   T1 读到 [A,B,C]，T2 也读到 [A,B,C]
     *   T1 删 A 写回 [B,C]，T2 删 B 写回 [A,C]  ← A 复活了
     * 两次调用都返回成功，但实际只删掉一条。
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
     * 缓存关键 按 createdAt 升序（旧→新）。
     * 记忆会注入 system prompt，若顺序不稳定，新增一条就会让
     * 整个对话历史的 prompt 前缀缓存全部失效。
     * 升序 + 追加写入 = 已有记忆位置不变，只有尾部新增部分未命中。
     *
     * 内存缓存 通过文件 mtime 判断是否需要重新读盘。
     * 命中缓存时直接返回，避免每次都解析 JSON。
     */
    fun list(): List<Memory> {
        val f = file()
        if (!f.exists()) {
            synchronized(cacheLock) { cachedMemories = null; cachedMtime = -1L }
            return emptyList()
        }
        val currentMtime = f.lastModified()
        synchronized(cacheLock) {
            val cached = cachedMemories
            if (cached != null && cachedMtime == currentMtime) return cached
        }
        // 缓存未命中或文件已变更，重新读盘
        val loaded = loadFromDisk(f)
        synchronized(cacheLock) {
            cachedMemories = loaded
            cachedMtime = currentMtime
        }
        return loaded
    }

    /** 实际的磁盘读取逻辑（从原 list() 拆出）。 */
    private fun loadFromDisk(f: File): List<Memory> {
        return try {
            // 工程包 A：字段解析统一走 MemoryRepository；空 id 与 Android 一致生成 UUID，
            // 双端行为收敛。平台层只保留缓存 / 损坏备份 / I/O。
            val repo = net.xinkong.furagent.shared.memory.MemoryRepository
            repo.parse(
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
        } catch (e: Exception) {
            DesktopLogger.error(
                "Memory",
                "读取记忆失败，已备份损坏文件：${e.describe}"
            )
            FileRecovery.backupCorrupted(f)
            emptyList()
        }
    }

    fun search(query: String): List<Memory> {
        val q = query.lowercase()
        return list().filter { it.content.lowercase().contains(q) }
    }

    fun add(
        content: String, injectMode: String? = null, observedAt: String = "",
        groupId: String = ""
    ): Memory = synchronized(writeLock) {
        val current = list().toMutableList()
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
        // 追加到尾部
        current.add(m)
        save(current)
        m
    }

    fun addAll(contents: List<String>): Int = synchronized(writeLock) {
        if (contents.isEmpty()) return 0
        val current = list().toMutableList()
        val existing = current.map { it.content }.toHashSet()
        var added = 0
        for (c in contents) {
            val t = c.trim()
            if (t.isBlank() || t in existing) continue
            // 追加到尾部
            current.add(Memory(
                id = UUID.randomUUID().toString(),
                content = t,
                createdAt = System.currentTimeMillis(),
                enabled = true // 默认开启
            ))
            existing.add(t)
            added++
        }
        if (added > 0) {
            save(current)
        }
        return added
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
        summaryDetail = m.summaryDetail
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

    /** 备份导出的记忆数组：全字段序列化，与 memory.json / Android 端契约一致。 */
    fun backupEntries(): List<net.xinkong.furagent.shared.memory.MemoryBackup.Entry> =
        list().map { toBackupEntry(it) }

    /**
     * 备份恢复的唯一入口：保留 id / enabled / injectMode / sessionId / summaryDetail。
     *
     * @param replaceExisting true=清空后整体恢复；false=合并导入，走 [MemoryBackup.merge] 冲突策略：
     *   同 id 同内容跳过、同 id 不同内容保留本地、无 id 才生成新 id。
     */
    fun restoreAll(
        entries: List<net.xinkong.furagent.shared.memory.MemoryBackup.Entry>,
        replaceExisting: Boolean
    ): Int = synchronized(writeLock) {
        val backup = net.xinkong.furagent.shared.memory.MemoryBackup
        val finalEntries = if (replaceExisting) {
            entries.map { if (it.id.isBlank()) it.copy(id = UUID.randomUUID().toString()) else it }
        } else {
            val local = list().map { toBackupEntry(it) }
            backup.merge(local, entries) { UUID.randomUUID().toString() }.entries
        }
        val restored = finalEntries.map { fromBackupEntry(it) }
        save(restored)
        // 用户显式恢复的 id 必须重新可见，撤销对应墓碑。
        net.xinkong.furagent.shared.memory.MemoryTombstones.unmark(DesktopPaths.dataDir(), restored.map { it.id })
        restored.size
    }

    fun update(id: String, newContent: String) = synchronized(writeLock) {
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx >= 0) {
            current[idx] = current[idx].copy(content = newContent)
            save(current)
        }
    }

    /**
     * save(memory_id=...) 的覆盖入口：只改指定 id，不新建条目。
     * 返回 false 表示 id 不存在——调用方必须如实报错，不能回退成新建（那正是重复条目的来源）。
     */
    fun updateById(
        id: String,
        newContent: String,
        injectMode: String?,
        observedAt: String?,
    ): Boolean = synchronized(writeLock) {
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        val prev = current[idx]
        current[idx] = prev.copy(
            content = newContent,
            injectMode = injectMode?.let { policy.normalize(it) } ?: prev.injectMode,
            observedAt = observedAt?.takeIf { it.isNotBlank() } ?: prev.observedAt,
        )
        save(current)
        true
    }

    /**
     * 执行期过时闭环：把一条记忆标记为 disputed（过时，退出注入）或恢复 active。
     * 只改 lifecycle，不删内容、不改 enabled —— 用户资产不自动删除，且随时可逆。
     */
    fun setLifecycle(id: String, lifecycle: String): Boolean = synchronized(writeLock) {
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        current[idx] = current[idx].copy(lifecycle = lifecycle)
        save(current)
        true
    }

    /** 把一条记忆归入指定分组（groupId 空=全局）。供分组记忆面板按条目勾选使用。 */
    fun setGroup(id: String, groupId: String) = synchronized(writeLock) {
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx >= 0) {
            current[idx] = current[idx].copy(groupId = groupId.trim())
            save(current)
        }
    }

    /** 同步应用后清缓存：restoreMtime 会把 mtime 改成来源端的值，单靠 mtime 可能漏判。 */
    fun invalidateCache() {
        synchronized(cacheLock) { cachedMemories = null; cachedMtime = -1L }
    }

    /**
     * 切换单条记忆的启用状态。
     * 关闭后该条不注入 system prompt，但仍留在列表可随时重开。
     */
    fun setEnabled(id: String, enabled: Boolean) = synchronized(writeLock) {
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx >= 0) {
            current[idx] = current[idx].copy(enabled = enabled)
            save(current)
        }
    }

    /**
     * 删除一条记忆。
     *
     * 必须持 writeLock：并行删多条时，无锁的「读-改-写」会互相覆盖，
     * 表现为「提示删除成功但列表没变」。
     *
     * @return 是否真的删掉了（id 不存在时返回 false）
     */
    fun remove(id: String): Boolean = synchronized(writeLock) {
        val current = list().toMutableList()
        val removed = current.removeAll { it.id == id }
        if (removed) {
            save(current)
            // 墓碑必须落盘，否则对端旧副本会在下次同步把这条记忆并回来。
            net.xinkong.furagent.shared.memory.MemoryTombstones.mark(DesktopPaths.dataDir(), listOf(id))
        }
        removed
    }

    /**
     * 新增一条会话摘要（幂等：同 sessionId 只保留一条）。
     * 调用前应先 removeBySessionId。
     * detail：摘要生成详情 JSON（可为空）。
     */
    fun addSessionSummary(
        sessionId: String,
        content: String,
        detail: String = ""
    ): Memory = synchronized(writeLock) {
        val current = list().toMutableList()
        val m = Memory(
            id = UUID.randomUUID().toString(),
            content = content,
            createdAt = System.currentTimeMillis(),
            enabled = true,
            // 会话摘要只进检索索引，不常驻 prompt。
            injectMode = net.xinkong.furagent.shared.memory.MemoryPolicy.MODE_QUERY,
            sessionId = sessionId,
            summaryDetail = detail
        )
        current.add(m)
        save(current)
        return m
    }

    /** 修改一条记忆的注入模式。返回是否真的改了。 */
    fun setMode(id: String, mode: String): Boolean = synchronized(writeLock) {
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        val next = policy.normalize(mode)
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0 || current[idx].injectMode == next) return@synchronized false
        current[idx] = current[idx].copy(injectMode = next)
        save(current)
        true
    }

    /**
     * 删除某会话的旧摘要（幂等覆盖用）。
     */
    fun removeBySessionId(sessionId: String) = synchronized(writeLock) {
        if (sessionId.isBlank()) return@synchronized
        val current = list().toMutableList()
        val ids = current.filter { it.sessionId == sessionId }.map { it.id }
        val before = current.size
        current.removeAll { it.sessionId == sessionId }
        if (current.size != before) {
            save(current)
            net.xinkong.furagent.shared.memory.MemoryTombstones.mark(DesktopPaths.dataDir(), ids)
        }
    }

    fun clear() = synchronized(writeLock) {
        try {
            // 全清也要留墓碑，否则对端会把整份旧记忆同步回来。
            net.xinkong.furagent.shared.memory.MemoryTombstones.mark(DesktopPaths.dataDir(), list().map { it.id })
            file().delete()
            synchronized(cacheLock) { cachedMemories = null; cachedMtime = -1L }
        } catch (e: Exception) {
            DesktopLogger.error(
                "Memory",
                "清空记忆失败：${e.describe}"
            )
        }
    }

    private fun save(list: List<Memory>) {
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
            atomicWrite(file(), repo.serialize(records))
            // 缓存同步 写盘成功后立即更新缓存，避免下次 list() 再读盘。
            // 用写入后的时间戳作为 mtime（atomicWrite 可能跨线程，取当前时间兜底）。
            synchronized(cacheLock) {
                cachedMemories = list
                cachedMtime = file().lastModified().coerceAtLeast(System.currentTimeMillis())
            }
        } catch (e: Exception) {
            DesktopLogger.error(
                "Memory",
                "保存记忆失败（${list.size} 条）：${e.describe}"
            )
        }
    }

    /**
     * 只注入 enabled=true 的记忆。
     *
     * 缓存关键 取最近 maxEntries 条（list() 已按 createdAt 升序，故取尾部）。
     */
    fun toPromptString(
        maxEntries: Int = 20, query: String = "", groupId: String? = null
    ): String {
        // 工程包 C：渲染委托给 shared LegacyPromptAdapter，双端共用一套分组/预算语义。
        val records = list().map {
            net.xinkong.furagent.shared.memory.MemoryRecord(
                id = it.id, content = it.content, createdAt = it.createdAt,
                observedAt = it.observedAt,
                enabled = it.enabled, injectMode = it.injectMode, sessionId = it.sessionId,
                summaryDetail = it.summaryDetail, groupId = it.groupId,
                lifecycle = it.lifecycle, supersededBy = it.supersededBy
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
                ki.search(DesktopPaths.dataDir(), query, maxEntries, setOf(ki.SCOPE_MEMORY), groupId)
                    .map { it.id.substringBefore('#') }
            } catch (_: Exception) { emptyList() }
        } else emptyList()

        return net.xinkong.furagent.shared.context.LegacyPromptAdapter
            .render(eligible, maxEntries, query, hits).text
    }
}