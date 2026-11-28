package net.xinkong.furagent.desktop.wake

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.rules.FileEventRules
import net.xinkong.furagent.shared.rules.RuleStore
import java.io.File
import java.security.MessageDigest

/**
 * 文件事件监视器：让 AI 写的审查规则真正跑起来。
 *
 * 工作方式：按间隔扫描「规则里提到的文件」，与上次快照做差分，命中规则就回调 [onHit]。
 * 只扫被监听的文件，不是全盘扫描；hash + 行数 + 尾部行足够判断变化，不读全文进内存。
 *
 * 为什么用轮询而不是 WatchService：
 *  - 规则里的路径是 `~/xxx` 相对数据根，WatchService 要为每个目录注册监听，跨平台差异大；
 *  - 轮询间隔可配，策略与 WakeEngine 的 tick 一致，行为可预测；
 *  - 文件被"覆盖式写入"（编辑器原子替换）时 WatchService 的父目录事件不一定可靠。
 */
object FileEventWatcher {

    /** 被监听文件的最大字节数：超过就跳过内容差分，只报 changed。 */
    private const val MAX_DIFF_BYTES = 4 * 1024 * 1024
    private const val DEFAULT_INTERVAL_MS = 2000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null

    /** 命中回调：参数是规则提示词与命中详情，由平台层决定怎么唤醒 agent。 */
    var onHit: ((rulePrompt: String, detail: String, matchedLines: List<String>) -> Unit)? = null

    @Volatile
    private var running = false

    val isRunning: Boolean get() = running

    private val baseDir: File get() = DesktopPaths.dataDir()

    /** 把规则里的 ~/xxx 解析成数据根下的真实路径；绝对路径原样返回。 */
    fun resolvePath(pattern: String): File {
        val p = pattern.replace('\\', '/').trim()
        return when {
            p.startsWith("~/") -> File(baseDir, p.removePrefix("~/"))
            p.startsWith("/") || Regex("^[A-Za-z]:/").containsMatchIn(p) -> File(p)
            else -> File(baseDir, p)
        }
    }

    fun start(intervalMs: Long = DEFAULT_INTERVAL_MS) {
        if (running) return
        running = true
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive && running) {
                try {
                    scanOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DesktopLogger.warn("FileWatcher", "扫描异常：${e.message}")
                }
                delay(intervalMs.coerceAtLeast(500))
            }
        }
        DesktopLogger.info("FileWatcher", "文件事件监视已启动（${intervalMs}ms）")
    }

    fun stop() {
        running = false
        loopJob?.cancel()
        loopJob = null
    }

    /** 扫描一次。暴露出来供手动触发与测试使用。 */
    fun scanOnce() {
        val allRules = RuleStore.loadRules(baseDir)
        val rules = allRules.filter { it.enabled }
        if (rules.isEmpty()) return
        val firedIds = mutableSetOf<String>()
        val snapshots = RuleStore.loadSnapshots(baseDir).toMutableMap()
        var changed = false

        // 按规则涉及的文件去重，避免同一文件被多条规则重复读盘
        val targets = rules.map { resolvePath(it.path).absolutePath }.distinct()
        val currentByPath = mutableMapOf<String, Pair<FileEventRules.Snapshot, List<String>>>()

        for (path in targets) {
            val f = File(path)
            if (!f.isFile) {
                if (snapshots.containsKey(path)) {
                    FileEventRules.evaluateDeletion(path, rules).forEach {
                        fire(it)
                        firedIds += it.rule.id
                    }
                    snapshots.remove(path)
                    changed = true
                }
                continue
            }
            val bytes = try { f.readBytes() } catch (_: Exception) { continue }
            val hash = md5Hex(bytes)
            val text = if (bytes.size <= MAX_DIFF_BYTES) String(bytes, Charsets.UTF_8) else ""
            val lines = if (text.isEmpty()) emptyList() else text.lines()
            val snap = FileEventRules.Snapshot(
                path = path,
                hash = hash,
                lineCount = lines.size,
                lastLine = lines.lastOrNull().orEmpty()
            )
            currentByPath[path] = snap to addedLines(lines, snapshots[path], text)
        }

        for ((path, pair) in currentByPath) {
            val (snap, added) = pair
            val hits = FileEventRules.evaluate(path, snapshots[path], snap, added, rules)
            hits.forEach {
                fire(it)
                firedIds += it.rule.id
            }
            if (snapshots[path]?.hash != snap.hash) changed = true
            snapshots[path] = snap
        }

        if (firedIds.isNotEmpty()) {
            val now = System.currentTimeMillis()
            RuleStore.saveRules(baseDir, allRules.map {
                if (it.id in firedIds) it.markFired(now) else it
            })
        }
        if (changed) RuleStore.saveSnapshots(baseDir, snapshots)
    }

    /** 计算相对上次快照新增的行。第一次看到文件时不算"新增"（避免首次全量刷屏）。 */
    private fun addedLines(lines: List<String>, previous: FileEventRules.Snapshot?, text: String): List<String> {
        if (previous == null || text.isEmpty()) return emptyList()
        val keep = previous.lineCount.coerceAtLeast(0).coerceAtMost(lines.size)
        return lines.drop(keep)
    }

    private fun fire(hit: FileEventRules.Hit) {
        DesktopLogger.info("FileWatcher", "规则命中：${hit.rule.id} - ${hit.detail}")
        try {
            onHit?.invoke(hit.rule.prompt, hit.detail, hit.matchedLines)
        } catch (e: Exception) {
            DesktopLogger.warn("FileWatcher", "命中回调失败：${e.message}")
        }
    }

    private fun md5Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("MD5").digest(bytes)
        return md.joinToString("") { "%02x".format(it) }
    }
}
