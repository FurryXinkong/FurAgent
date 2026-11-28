package net.xinkong.furagent.desktop.startup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.SkillStore
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.startup.StartupItem
import net.xinkong.furagent.shared.startup.StartupRunnerCore
import net.xinkong.furagent.shared.startup.StartupStoreCore
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 桌面端启动项执行器。
 *
 * 三种 type 的落点：
 *  - builtin_script  SkillStore 里部署的脚本（与 AI 工具共用同一运行时）
 *  - command        通过 cmd /c（Windows）或 sh -c（Unix）执行
 *  - external_script 直接跑指定的脚本文件（按扩展名选解释器）
 *
 * 所有执行都带超时强杀，避免启动项卡住整个 FurAgent。
 */
object DesktopStartupRunner {

    /** App 启动时调用一次；重复调用由 Core 的 once 门禁拦住。 */
    fun onAppStart(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val ran = StartupRunnerCore.runAllOnce(
                baseDir = DesktopPaths.dataDir(),
                execute = { execute(it) }
            ) { item, outcome ->
                DesktopLogger.info(
                    "Startup",
                    "启动项「${item.name}」${if (outcome.ok) "成功" else "失败"}：${outcome.output.take(200)}"
                )
            }
            if (ran) DesktopLogger.info("Startup", "启动项执行完毕")
        }
    }

    /** 页面「立即执行」用：直接跑单条，返回结果。 */
    suspend fun runNow(item: StartupItem): StartupRunnerCore.Outcome =
        StartupRunnerCore.runOne(DesktopPaths.dataDir(), item) { execute(it) }

    suspend fun execute(item: StartupItem): StartupRunnerCore.Outcome = when (item.type) {
        StartupItem.TYPE_BUILTIN -> runBuiltin(item)
        StartupItem.TYPE_COMMAND -> runCommand(item.target, item.timeoutSec)
        StartupItem.TYPE_EXTERNAL -> runExternal(item)
        else -> StartupRunnerCore.Outcome(false, "未知启动项类型：${item.type}")
    }

    private suspend fun runBuiltin(item: StartupItem): StartupRunnerCore.Outcome {
        val meta = SkillStore.find(item.target)
            ?: return StartupRunnerCore.Outcome(false, "脚本不存在：${item.target}")
        val cfg = SkillStore.loadConfig(meta.name)
        val args = try {
            if (item.args.isBlank()) JSONObject() else JSONObject(item.args)
        } catch (e: Exception) {
            return StartupRunnerCore.Outcome(false, "脚本参数不是合法 JSON：${e.message}")
        }
        val result = SkillStore.runScript(meta, args, cfg, item.timeoutSec)
        return StartupRunnerCore.Outcome(result.success, result.output)
    }

    private suspend fun runExternal(item: StartupItem): StartupRunnerCore.Outcome {
        val f = File(item.target)
        if (!f.isFile) return StartupRunnerCore.Outcome(false, "脚本文件不存在：${item.target}")
        val command = when (f.extension.lowercase()) {
            "py" -> listOf(pythonOrDefault(), f.absolutePath)
            "sh" -> listOf("sh", f.absolutePath)
            "bat", "cmd" -> listOf("cmd", "/c", f.absolutePath)
            "ps1" -> listOf("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", f.absolutePath)
            else -> listOf(f.absolutePath)
        }
        return runProcess(command, f.parentFile, item.timeoutSec)
    }

    private suspend fun runCommand(command: String, timeoutSec: Int): StartupRunnerCore.Outcome {
        if (command.isBlank()) return StartupRunnerCore.Outcome(false, "命令为空")
        val isWindows = System.getProperty("os.name").lowercase().contains("windows")
        val parts = if (isWindows) listOf("cmd", "/c", command)
                    else listOf("sh", "-c", command)
        return runProcess(parts, null, timeoutSec)
    }

    private suspend fun runProcess(
        command: List<String>,
        workDir: File?,
        timeoutSec: Int
    ): StartupRunnerCore.Outcome = withContext(Dispatchers.IO) {
        try {
            val pb = ProcessBuilder(command).redirectErrorStream(true)
            if (workDir != null && workDir.isDirectory) pb.directory(workDir)
            val env = pb.environment()
            if (env["PYTHONIOENCODING"].isNullOrBlank()) env["PYTHONIOENCODING"] = "utf-8"
            if (env["PYTHONUTF8"].isNullOrBlank()) env["PYTHONUTF8"] = "1"
            val p = pb.start()
            val finished = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            if (!finished) {
                p.destroyForcibly()
                StartupRunnerCore.Outcome(false, "执行超时（${timeoutSec}s），已终止\n${out.take(2000)}")
            } else {
                val code = p.exitValue()
                StartupRunnerCore.Outcome(
                    code == 0,
                    if (code == 0) out.take(4000).ifBlank { "(无输出)" }
                    else "退出码 $code\n${out.take(3000)}"
                )
            }
        } catch (e: Exception) {
            StartupRunnerCore.Outcome(false, "启动失败：${e.message}")
        }
    }

    private fun pythonOrDefault(): String = try {
        net.xinkong.furagent.desktop.tools.PythonTools.getPythonPath() ?: "python"
    } catch (_: Exception) { "python" }
}
