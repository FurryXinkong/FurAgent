package net.xinkong.furagent.desktop.system.native

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.core.TaskRuntime
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.workbench.AgentWorkLoop
import net.xinkong.furagent.shared.workbench.WorkbenchBridge
import java.io.File
import kotlin.concurrent.thread
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 原生程序子进程桥。
 *
 * JNA 的 in-process 调用与 JVM 共享地址空间，原生层的 access violation / heap corruption
 * 会直接杀死整个 JVM；Java 的 try/catch 和另开线程都无法隔离。真正的隔离边界是进程。
 * 本模块把外部原生程序放进独立进程：崩溃只影响一次调用，父进程通过退出码识别后继续运行。
 *
 * 进程管理与 PythonTools.runProcess 同构：双守护线程读流、2MB 截断、超时强杀 +
 * Windows 进程树 taskkill。额外提供崩溃退出码识别与长驻进程表，供 scrcpy 这类 GUI 程序使用。
 *
 * 生命周期：短调用用 [run]；长驻程序用 [start] / [stop] / [shutdownAll]。
 */
object NativeSubprocess {
    private const val TAG = "NativeProc"
    private const val MAX_OUTPUT = 2_000_000

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val durationMs: Long,
        val timedOut: Boolean,
        val crashed: Boolean
    )

    /** 长驻进程句柄。字段用 @Volatile 保证跨线程可见。 */
    class Handle internal constructor(
        val id: String,
       val process: Process,
        val command: List<String>,
        val startedAt: Long = System.currentTimeMillis()
    ) {
        @Volatile var lastExitCode: Int? = null
            internal set
        @Volatile var lastCrash: Boolean = false
            internal set
        @Volatile var note: String = ""
            internal set

        fun pid(): Long = try { process.pid() } catch (_: Throwable) { -1L }
        fun alive(): Boolean = process.isAlive

        /** 已运行毫秒数。 */
        fun elapsedMs(): Long = System.currentTimeMillis() - startedAt
    }

    private val handles = ConcurrentHashMap<String, Handle>()
    private val seq = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * 崩溃退出码识别。
     * Windows NTSTATUS 失败码（高位为 1）与 POSIX signal 退出码（128+n）都算原生崩溃；
     * 普通非零退出码只是程序主动报错，不算崩溃。
     */
    fun isCrashExit(code: Int): Boolean {
        if (code == 0) return false
        val u = code.toLong() and 0xFFFF_FFFFL
        // 0xC000013A = STATUS_CONTROL_C_EXIT，用户主动中断，不算崩溃。
        if (u == 0xC000_013AL) return false
        if (u >= 0x8000_0000L) return true
        return code in 128..192
    }

    /** 一次性执行原生程序并收集输出。 */
    suspend fun run(
        cmd: List<String>,
        timeoutSec: Int = 30,
        workDir: File? = null,
        env: Map<String, String> = emptyMap(),
        stdin: String = "",
        taskId: String? = null,
        ingestEvents: Boolean = false
    ): Result {
        if (cmd.isEmpty()) return Result(-1, "", "空命令", 0, false, false)
        val start = System.currentTimeMillis()
        val pb = ProcessBuilder(cmd).redirectErrorStream(false)
        if (workDir != null && workDir.isDirectory) pb.directory(workDir)
        env.forEach { (k, v) -> pb.environment()[k] = v }

        val p = withContext(Dispatchers.IO) { pb.start() }
        val effectiveTaskId = taskId ?: TaskRuntime.currentId()

        // 立即挂取消回调：start 前点停止时 cancelledBeforeStart 兜底。
        val cancelledBeforeStart = java.util.concurrent.atomic.AtomicBoolean(false)
        if (effectiveTaskId != null) {
            TaskRuntime.registerCancel(effectiveTaskId) {
                cancelledBeforeStart.set(true)
                killTree(p)
            }
        }

        writeStdin(p, stdin)
        val stdoutSb = StringBuilder()
        val stderrSb = StringBuilder()
        val outThread = drain(p.inputStream, stdoutSb, effectiveTaskId, "out")
        val errThread = drain(p.errorStream, stderrSb, effectiveTaskId, "err")
        outThread.start()
        errThread.start()

        if (cancelledBeforeStart.get()) killTree(p)

        val finished = withContext(Dispatchers.IO) {
            p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
        }
        val elapsed = System.currentTimeMillis() - start
        if (!finished) {
            killTree(p)
            joinQuietly(outThread, 500)
            joinQuietly(errThread, 500)
            val stdout = stdoutSb.toString()
            maybeIngest(stdout, ingestEvents)
            return Result(-1, stdout.trim(), stderrSb.toString().trim(), elapsed, true, false)
        }

        joinQuietly(outThread, 1000)
        joinQuietly(errThread, 1000)
        val code = try { p.exitValue() } catch (_: Throwable) { -1 }
        val stdout = stdoutSb.toString()
        maybeIngest(stdout, ingestEvents)
        return Result(code, stdout.trim(), stderrSb.toString().trim(), elapsed, false, isCrashExit(code))
    }

    /** 启动长驻进程，返回句柄。重复 id 会先停掉旧实例。 */
    fun start(id: String, cmd: List<String>, workDir: File? = null, env: Map<String, String> = emptyMap()): Handle {
        require(cmd.isNotEmpty()) { "空命令" }
        stop(id)
        val pb = ProcessBuilder(cmd).redirectErrorStream(false)
        if (workDir != null && workDir.isDirectory) pb.directory(workDir)
        env.forEach { (k, v) -> pb.environment()[k] = v }
        val p = pb.start()
        val handle = Handle(id, p, cmd)
        handles[id] = handle

        // 双流持续读到内存上限，避免管道缓冲区写满导致子进程卡死。
        thread(name = "native-out-$id", isDaemon = true) {
            p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                if (handle.note.length < MAX_OUTPUT) {
                    handle.note = handle.note + line + "\n"
                }
                DesktopLogger.info(TAG, "[$id] $line")
            }
            handle.lastExitCode = try { p.exitValue() } catch (_: Throwable) { -1 }
            handle.lastCrash = isCrashExit(handle.lastExitCode ?: -1)
            if (handle.lastCrash) {
                DesktopLogger.error(TAG, "[$id] 原生进程崩溃，exit=${handle.lastExitCode}")
            }
        }
        thread(name = "native-err-$id", isDaemon = true) {
            p.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                DesktopLogger.warn(TAG, "[$id][err] $line")
            }
        }
        return handle
    }

    /** 取长驻进程句柄。 */
    fun get(id: String): Handle? = handles[id]

    /** 所有长驻进程。 */
    fun all(): List<Handle> = handles.values.toList()

    /** 停止单个长驻进程。 */
    fun stop(id: String) {
        val h = handles.remove(id) ?: return
        killTree(h.process)
    }

    /** 停止全部长驻进程。退出时调用。 */
    fun shutdownAll() {
        handles.keys.toList().forEach(::stop)
    }

    /** 生成唯一实例 id，用于窗口标题等。 */
    fun nextId(prefix: String): String = "$prefix-" + seq.incrementAndGet()

    private fun writeStdin(p: Process, stdin: String) {
        try {
            if (stdin.isNotEmpty()) {
                p.outputStream.bufferedWriter(Charsets.UTF_8).use { w ->
                    w.write(stdin)
                    if (!stdin.endsWith("\n")) w.write("\n")
                }
            } else {
                p.outputStream.close()
            }
        } catch (_: Exception) { }
    }

    private fun drain(
        stream: java.io.InputStream,
        sb: StringBuilder,
        taskId: String?,
        tag: String
    ): Thread = Thread {
        try {
            stream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                if (sb.length < MAX_OUTPUT) sb.append(line).append('\n')
                if (taskId != null) {
                    TaskRuntime.appendOutput(taskId, if (tag == "err") "[err] $line" else line)
                }
            }
        } catch (e: Exception) {
            DesktopLogger.warn(TAG, "读 $tag 失败：${e.message}")
        }
    }

    private fun joinQuietly(t: Thread, ms: Long) {
        try { t.join(ms) } catch (_: Exception) { }
    }

    /** 杀进程及子进程树：先优雅 destroy，再 Windows taskkill /F /T。 */
    private fun killTree(p: Process) {
        try {
            p.descendants().toList().forEach { h ->
                try { h.destroyForcibly() } catch (_: Throwable) { }
            }
            p.destroyForcibly()
        } catch (_: Throwable) { }
        if (System.getProperty("os.name").contains("Windows", ignoreCase = true)) {
            try {
                val pid = p.pid()
                if (pid > 0) {
                    ProcessBuilder("taskkill", "/F", "/T", "/PID", pid.toString())
                        .redirectErrorStream(true).start()
                }
            } catch (_: Throwable) { }
        }
    }

    private fun maybeIngest(stdout: String, enabled: Boolean) {
        if (!enabled || stdout.isBlank()) return
        try {
            val results = WorkbenchBridge.ingestScriptOutput(
                net.xinkong.furagent.desktop.data.DesktopPaths.dataDir(), stdout
            )
            if (results.any { it.queued }) AgentWorkLoop.signal()
        } catch (e: Exception) {
            DesktopLogger.warn(TAG, "回呼事件失败：${e.message}")
        }
    }
}
