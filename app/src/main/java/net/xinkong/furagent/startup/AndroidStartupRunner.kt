package net.xinkong.furagent.startup

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.skill.SkillStore
import net.xinkong.furagent.shared.startup.StartupItem
import net.xinkong.furagent.shared.startup.StartupRunnerCore
import net.xinkong.furagent.tools.AndroidPaths
import net.xinkong.furagent.system.ShizukuHelper
import org.json.JSONObject

/**
 * 手机端启动项执行器（与桌面 DesktopStartupRunner 对等）。
 *
 * 命令与外部脚本走 Shizuku（无 root 时不可用，给出明确提示而不是静默失败）。
 * 内置脚本走 Chaquopy，与 AI 工具共用同一个 SkillRuntime。
 */
object AndroidStartupRunner {

    private var appContext: Context? = null
    /** 进程级 scope：启动项属于全局资源，不能挂在 Activity 生命周期上。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context) { appContext = context.applicationContext }

    fun onAppStart() {
        val ctx = appContext ?: return
        scope.launch(Dispatchers.IO) {
            val ran = StartupRunnerCore.runAllOnce(
                baseDir = AndroidPaths.dataDir(ctx),
                execute = { execute(ctx, it) }
            ) { item, outcome ->
                AgentLogger.log(
                    "Startup",
                    "启动项「${item.name}」${if (outcome.ok) "成功" else "失败"}：${outcome.output.take(200)}"
                )
            }
            if (ran) AgentLogger.log("Startup", "启动项执行完毕")
        }
    }

    suspend fun runNow(item: StartupItem): StartupRunnerCore.Outcome {
        val ctx = appContext
            ?: return StartupRunnerCore.Outcome(false, "应用上下文未初始化")
        return StartupRunnerCore.runOne(AndroidPaths.dataDir(ctx), item) { execute(ctx, it) }
    }

    private suspend fun execute(ctx: Context, item: StartupItem): StartupRunnerCore.Outcome = when (item.type) {
        StartupItem.TYPE_BUILTIN -> runBuiltin(item)
        StartupItem.TYPE_COMMAND -> runShell(item.target, item.timeoutSec)
        StartupItem.TYPE_EXTERNAL -> runShell("sh ${quote(item.target)}", item.timeoutSec)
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

    private suspend fun runShell(command: String, timeoutSec: Int): StartupRunnerCore.Outcome {
        if (command.isBlank()) return StartupRunnerCore.Outcome(false, "命令为空")
        if (!ShizukuHelper.isAvailable())
            return StartupRunnerCore.Outcome(false, "Shizuku 服务未运行，无法执行命令")
        if (!ShizukuHelper.hasPermission())
            return StartupRunnerCore.Outcome(false, "Shizuku 未授权，请在设置中授权")
        return withContext(Dispatchers.IO) {
            try {
                val out = ShizukuHelper.executeCommand(command, timeoutSec)
                val ok = !out.startsWith("失败") && !out.startsWith("错误")
                StartupRunnerCore.Outcome(ok, out.take(4000))
            } catch (e: Exception) {
                StartupRunnerCore.Outcome(false, "执行失败：${e.message}")
            }
        }
    }

    private fun quote(path: String): String = "'" + path.replace("'", "'\\''") + "'"
}
