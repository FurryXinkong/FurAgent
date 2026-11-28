package net.xinkong.furagent

import net.xinkong.furagent.shared.util.describe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.service.TaskExecutionService

/**
 * 作息闹钟到点后的入口。
 *
 * 只做转发就够：真正要跑一轮 Agent、可能要几十秒，BroadcastReceiver 的
 * 生命周期扛不住，所以交给 [TaskExecutionService]（前台服务 + WakeLock）。
 */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        try {
            TaskExecutionService.start(appContext, Intent().apply { putExtra("action", "wake") })
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "[作息] 转发到执行服务失败：${e.describe}"
            )
        }
    }
}
