package net.xinkong.furagent.superagent

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import net.xinkong.furagent.tools.AndroidSkillRuntime
import net.xinkong.furagent.shared.superagent.ApiRegistry
import net.xinkong.furagent.shared.superagent.ApiResult
import net.xinkong.furagent.shared.superagent.BuiltinApiContext
import net.xinkong.furagent.shared.superagent.ConditionEngine
import net.xinkong.furagent.shared.superagent.PythonApiExecutor
import net.xinkong.furagent.shared.superagent.SuperagentConfig
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * 移动端条件引擎：没有可靠后台常驻，所以只在服务被闹钟拉起时评估一次。
 * 配置放 filesDir/config/superagent，脚本放可见的 scripts/apis（不可写时回退私有目录）。
 */
object AndroidSuperagent {

    fun evaluateOnce(context: Context): List<ConditionEngine.Evaluation> {
        val app = context.applicationContext
        val runtime = AndroidSkillRuntime(app)
        val config = SuperagentConfig(app.filesDir, File(runtime.scriptsDir(), "apis"))
        val registry = ApiRegistry(
            configDir = config.configDir,
            scriptsDir = config.scriptsDir,
            context = BuiltinApiContext { false },
            python = AndroidPythonApiExecutor(app)
        )
        return ConditionEngine(app.filesDir, config, registry).evaluateAll()
    }
}

/** Chaquopy 进程内跑 Python 增强 API；软超时与既有 skill 运行时一致。 */
class AndroidPythonApiExecutor(private val context: Context) : PythonApiExecutor {

    override fun execute(script: File, argsJson: String, timeoutSec: Int): ApiResult {
        val holder = AtomicReference<ApiResult?>(null)
        val worker = Thread {
            try {
                synchronized(LOCK) {
                    if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
                    val out = Python.getInstance()
                        .getModule("skill_parser")
                        .callAttr("run_api", script.absolutePath, argsJson, timeoutSec)
                        .toString()
                    val envelope = JSONObject(out)
                    holder.set(
                        if (!envelope.optBoolean("ok", false)) {
                            ApiResult.error(envelope.optString("error", "python api failed"))
                        } else {
                            val stdout = envelope.optString("stdout", "")
                            val line = stdout.lines().lastOrNull { it.isNotBlank() }
                            if (line == null) ApiResult.error("python api produced no output")
                            else ApiResult.fromJson(JSONObject(line))
                        }
                    )
                }
            } catch (e: Exception) {
                holder.set(ApiResult.error(e.message ?: e.toString()))
            }
        }
        worker.isDaemon = true
        worker.start()
        worker.join(timeoutSec.toLong() * 1000L)
        if (worker.isAlive) {
            // 与 SkillRuntime 同一套兜底：强杀并复位 Python 全局流，
            // 否则死循环脚本会一直占着线程和解释器锁。
            AndroidSkillRuntime.forceStopWorker(worker)
            return ApiResult.error("Python API timeout after ${timeoutSec}s (thread killed)")
        }
        return holder.get() ?: ApiResult.error("Python API produced no result")
    }

    companion object {
        private val LOCK = Any()
    }
}
