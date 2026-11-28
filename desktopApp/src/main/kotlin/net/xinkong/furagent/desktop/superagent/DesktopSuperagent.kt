package net.xinkong.furagent.desktop.superagent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.system.BundledPython
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.DesktopPlatform
import net.xinkong.furagent.desktop.system.ProcUtil
import net.xinkong.furagent.desktop.tools.PythonTools
import net.xinkong.furagent.desktop.workbench.AgentWorkLoop
import net.xinkong.furagent.shared.superagent.ApiRegistry
import net.xinkong.furagent.shared.superagent.ApiResult
import net.xinkong.furagent.shared.superagent.BuiltinApiContext
import net.xinkong.furagent.shared.superagent.ConditionEngine
import net.xinkong.furagent.shared.superagent.PythonApiExecutor
import net.xinkong.furagent.shared.superagent.SuperagentConfig
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** 桌面端条件轮询：配置变了自动热重载，命中后只排工作台工单。 */
object DesktopSuperagent {

    private const val TICK_MS = 5_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val config = SuperagentConfig(DesktopPaths.rootDir())
    private val registry = ApiRegistry(
        configDir = config.configDir,
        scriptsDir = config.scriptsDir,
        context = BuiltinApiContext { keyword -> processRunning(keyword) },
        python = DesktopPythonApiExecutor
    )
    private val engine = ConditionEngine(DesktopPaths.dataDir(), config, registry)

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                try {
                    evaluateOnce()
                } catch (e: Exception) {
                    DesktopLogger.warn("Superagent", "条件评估异常：${e.message}")
                }
                delay(TICK_MS)
            }
        }
        DesktopLogger.info("Superagent", "条件引擎已启动（每 ${TICK_MS / 1000}s 检查一次）")
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun evaluateOnce(): List<ConditionEngine.Evaluation> {
        val results = engine.evaluateAll()
        if (results.any { it.fired }) AgentWorkLoop.signal()
        return results
    }

    private fun processRunning(keyword: String): Boolean {
        val cmd = if (DesktopPlatform.isWindows) listOf("tasklist") else listOf("ps", "-A")
        val stdout = ProcUtil.runCapture(cmd, timeoutSec = 5)?.stdout.orEmpty()
        return stdout.contains(keyword, ignoreCase = true)
    }
}

/** 用内置 CPython 跑 scripts/apis/<name>/main.py，stdin 收 JSON 参数，stdout 末行回 JSON。 */
object DesktopPythonApiExecutor : PythonApiExecutor {
    override fun execute(script: File, argsJson: String, timeoutSec: Int): ApiResult {
        val python = PythonTools.getPythonPath()
            ?: return ApiResult.error("Python runtime unavailable")
        return try {
            val pb = ProcessBuilder(python, "-u", script.absolutePath)
            pb.directory(script.parentFile)
            pb.redirectErrorStream(true)
            val env = pb.environment()
            env["PYTHONIOENCODING"] = "utf-8"
            env["PYTHONUTF8"] = "1"
            BundledPython.environment().forEach { (k, v) -> if (env[k].isNullOrBlank()) env[k] = v }

            val p = pb.start()
            p.outputStream.bufferedWriter(Charsets.UTF_8).use { w ->
                w.write(argsJson)
                w.write("\n")
            }
            val stdout = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                        if (stdout.length < 1_000_000) stdout.append(line).append("\n")
                    }
                } catch (_: Exception) { }
            }
            reader.start()
            val finished = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) {
                p.destroyForcibly()
                return ApiResult.error("Python API timeout after ${timeoutSec}s")
            }
            reader.join(1_000)
            val line = stdout.toString().lines().lastOrNull { it.isNotBlank() }
                ?: return ApiResult.error("Python API produced no output")
            ApiResult.fromJson(JSONObject(line))
        } catch (e: Exception) {
            ApiResult.error(e.message ?: e.toString())
        }
    }
}
