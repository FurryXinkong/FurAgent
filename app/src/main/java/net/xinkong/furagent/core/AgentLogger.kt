package net.xinkong.furagent.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import net.xinkong.furagent.data.LogEntry
import net.xinkong.furagent.shared.util.DateFormats
import java.io.File
import java.io.FileOutputStream
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 日志系统。
 *
 * 双写：
 *  - 内存列表（Compose 直接订阅，给 UI 显示"实时"）
 *  - 文件（filesDir/logs/yyyy-MM-dd.log，按天滚动，保留 7 天，单文件超 10MB 切分）
 *
 * 性能
 *  - 100ms 节流：主线程处理次数从"N 次 add"降为"1 次 addAll"
 *  - `_logs` 仍是 SnapshotStateList，Compose diff 机制不变
 *
 * 完整性
 *  - 单条 content 上限 1_000_000 字符（约 1MB），足够覆盖任何工具返回
 *  - 内存条数：panelOpen=true 保留 500 条，否则 200 条
 */
object AgentLogger {

    private const val MAX_LOG_ENTRIES = 500
    private const val IDLE_KEEP_ENTRIES = 200
    private const val KEEP_DAYS = 7
    private const val MAX_FILE_SIZE = 10L * 1024 * 1024

    /**
     * 单条 content 上限。
     *
     * 1MB。与桌面端 DesktopLogger 对齐。
     * UI 树的文本量本身不大（复杂屏幕也就几万字符），
     * 但用户可能主动读大文件 / 大网页，日志要完整记录。
     */
    private const val MAX_CONTENT_LEN = 1_000_000

    private const val FLUSH_THROTTLE_MS = 100L

    val logs: List<LogEntry>
        field = mutableStateListOf<LogEntry>()
    private val h = Handler(Looper.getMainLooper())

    @Volatile
    var panelOpen: Boolean = false

    private val pendingQueue = ArrayDeque<LogEntry>()
    private val pendingLock = Any()
    private val flushPending = AtomicBoolean(false)
    // 独立计数，避免在后台线程读 SnapshotStateList 的 size（跨 Snapshot 上下文会抛异常）
    private val entryCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile private var appContext: Context? = null
    @Volatile private var workerStarted = false

    // 加容量上限：原来无上限，execute_command 跑 Gradle 输出几十 MB 全塞队列，
    // 磁盘 IO 慢时能涨到几百 MB。给 256 条上限，满了用 offer 自动丢弃（日志系统的取舍）。
    private val writeQueue = LinkedBlockingQueue<String>(256)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AgentLogger-writer").apply { isDaemon = true }
    }

    private val fileSdf = DateFormats.fullMsFormatter()
    private val dateSdf = DateFormats.dateFormatter()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        startWriter()
        cleanupOldFiles()
    }

    private fun startWriter() {
        if (workerStarted) return
        workerStarted = true
        writer.execute {
            while (true) {
                try {
                    val first = writeQueue.take()
                    val batch = mutableListOf(first)
                    writeQueue.drainTo(batch, 255)
                    writeBatch(batch)
                } catch (_: InterruptedException) {
                    return@execute
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun writeBatch(batch: List<String>) {
        val ctx = appContext ?: return
        try {
            val dir = net.xinkong.furagent.tools.AndroidPaths.logsDir(ctx)
            if (!dir.exists()) dir.mkdirs()
            val now = System.currentTimeMillis()
            val baseName = dateSdf.format(Date(now))
            var target = File(dir, "$baseName.log")
            if (target.exists() && target.length() > MAX_FILE_SIZE) {
                val ts = DateFormats.formatHourTs(now)
                target.renameTo(File(dir, "${baseName}_$ts.log"))
                target = File(dir, "$baseName.log")
            }
            FileOutputStream(target, true).bufferedWriter(Charsets.UTF_8).use { w ->
                batch.forEach {
                    w.write(it)
                    w.newLine()
                }
            }
        } catch (_: Exception) { }
    }

    private fun enqueueFile(line: String) {
        if (appContext == null) return
        writeQueue.offer(line)
    }

    /** 兼容旧调用：默认 INFO 级别，type 仍是业务分类标签。 */
    fun log(type: String, content: String) = log("INFO", type, content)

    fun debug(type: String, content: String) = log("DEBUG", type, content)
    fun info(type: String, content: String) = log("INFO", type, content)
    fun warn(type: String, content: String) = log("WARN", type, content)
    fun error(type: String, content: String) = log("ERROR", type, content)

    /** 写一条带显式级别的日志；文件行格式 "时间 [级别/分类] 内容"。 */
    fun log(level: String, type: String, content: String) {
        val now = System.currentTimeMillis()
        val full = if (content.length > MAX_CONTENT_LEN) {
            content.take(MAX_CONTENT_LEN) + "\n...(日志单条超过 $MAX_CONTENT_LEN 字符已截断，完整长度 ${content.length})"
        } else content
        val entry = LogEntry(now, type, full, level)

        enqueueFile("${fileSdf.format(Date(now))} [$level/$type] $full")

        if (!panelOpen && entryCount.get() >= IDLE_KEEP_ENTRIES) return

        synchronized(pendingLock) {
            pendingQueue.addLast(entry)
            while (pendingQueue.size > MAX_LOG_ENTRIES * 2) {
                pendingQueue.removeFirst()
            }
        }
        scheduleFlush()
    }

    private fun scheduleFlush() {
        if (!flushPending.compareAndSet(false, true)) return
        h.postDelayed({
            flushPending.set(false)
            val batch: List<LogEntry>
            synchronized(pendingLock) {
                if (pendingQueue.isEmpty()) return@postDelayed
                batch = pendingQueue.toList()
                pendingQueue.clear()
            }
            logs.addAll(batch)
            entryCount.set(logs.size)  // 主线程内一致，安全
            // 原 `while (_logs.size > MAX) _logs.removeAt(0)` 是 O(n) × excess 次：
            // SnapshotStateList.removeAt(0) 每次搬移全部元素。100 次 × 500 条 = 50000 次操作。
            // 改成一次性重建：O(4n) 一次，远好于 O(n²)。
            val excess = logs.size - MAX_LOG_ENTRIES
            if (excess > 0) {
                val keep = logs.toList().takeLast(MAX_LOG_ENTRIES)
                logs.clear()
                logs.addAll(keep)
            }
        }, FLUSH_THROTTLE_MS)
    }

    fun clear() {
        synchronized(pendingLock) { pendingQueue.clear() }
        h.post {
            logs.clear()
            entryCount.set(0)
        }
    }

    fun logDir(): File? {
        val ctx = appContext ?: return null
        return net.xinkong.furagent.tools.AndroidPaths.logsDir(ctx)
    }

    fun listLogDates(): List<String> {
        val dir = logDir() ?: return emptyList()
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.extension == "log" }
            ?.map { it.name.removeSuffix(".log") }
            ?.sortedDescending()
            ?: emptyList()
    }

    fun logFileFor(date: String): File? {
        val dir = logDir() ?: return null
        val f = File(dir, "$date.log")
        return if (f.exists()) f else null
    }

    fun loadFromFile(date: String): List<LogEntry> {
        val f = logFileFor(date) ?: return emptyList()
        return try {
            f.readLines(Charsets.UTF_8).mapNotNull { parseLine(it) }
        } catch (_: Exception) { emptyList() }
    }

    /** 旧日志无级别字段，按业务分类推断；规则与日志页原有归类保持一致。 */
    private fun levelFromLegacyType(type: String): String = when (type) {
        "ERR", "ERROR", "CRASH" -> "ERROR"
        "WARN", "WARNING" -> "WARN"
        "DEBUG" -> "DEBUG"
        else -> "INFO"
    }

    private fun parseLine(line: String): LogEntry? {
        val open = line.indexOf('[')
        if (open <= 0) return null
        val close = line.indexOf("] ", open)
        if (close < 0) return null
        val tsStr = line.substring(0, open).trim()
        val rawType = line.substring(open + 1, close)
        val content = line.substring(close + 2)
        val ts = DateFormats.parseFullMs(tsStr) ?: return null
        // 新格式 [LEVEL/TYPE]；旧格式 [TYPE] 按分类推断级别，保证历史日志可读。
        val slash = rawType.indexOf('/')
        val (level, type) = if (slash > 0) {
            rawType.substring(0, slash) to rawType.substring(slash + 1)
        } else {
            levelFromLegacyType(rawType) to rawType
        }
        return LogEntry(ts, type, content, level)
    }

    fun clearFiles() {
        try {
            val dir = logDir() ?: return
            dir.listFiles()?.forEach { it.delete() }
        } catch (_: Exception) { }
    }

    private fun cleanupOldFiles() {
        try {
            val dir = logDir() ?: return
            if (!dir.exists()) return
            val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600L * 1000L
            dir.listFiles()?.forEach { f ->
                if (f.lastModified() < cutoff) f.delete()
            }
        } catch (_: Exception) { }
    }
}

val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }