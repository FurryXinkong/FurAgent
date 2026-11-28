package net.xinkong.furagent.shared.startup

import java.io.File

/**
 * 启动项执行调度核心（双端唯一真相源）。
 *
 * 平台层注入 [execute]（命令/脚本的真正跑法两端不同），本类只负责：
 * 顺序、启用过滤、异常隔离、结果回写。任何一条失败都不影响其它条继续执行。
 */
object StartupRunnerCore {
    data class Outcome(val ok: Boolean, val output: String)

    /** 防止重复启动（进程内多次 init）导致同一批脚本跑两遍。 */
    @Volatile
    private var started = false

    /**
     * 进程启动时跑一次。返回是否由本次调用真正触发。
     * [execute] 必须是 suspend（两端都可能切 IO 线程）。
     */
    suspend fun runAllOnce(
        baseDir: File,
        execute: suspend (StartupItem) -> Outcome,
        onProgress: (StartupItem, Outcome) -> Unit = { _, _ -> }
    ): Boolean {
        synchronized(this) {
            if (started) return false
            started = true
        }
        val items = StartupStoreCore.load(baseDir).filter { it.enabled }
        for (item in items) {
            val outcome = try {
                execute(item)
            } catch (e: Throwable) {
                Outcome(false, "执行异常：${e.message ?: e::class.simpleName}")
            }
            StartupStoreCore.updateResult(baseDir, item.id, outcome.ok, outcome.output, System.currentTimeMillis())
            onProgress(item, outcome)
        }
        return true
    }

    /** 手动「立即执行」单条（不走 once 门禁）。 */
    suspend fun runOne(
        baseDir: File,
        item: StartupItem,
        execute: suspend (StartupItem) -> Outcome
    ): Outcome {
        val outcome = try {
            execute(item)
        } catch (e: Throwable) {
            Outcome(false, "执行异常：${e.message ?: e::class.simpleName}")
        }
        StartupStoreCore.updateResult(baseDir, item.id, outcome.ok, outcome.output, System.currentTimeMillis())
        return outcome
    }

    /** 仅测试用：重置 once 门禁。 */
    internal fun resetForTest() { started = false }
}
