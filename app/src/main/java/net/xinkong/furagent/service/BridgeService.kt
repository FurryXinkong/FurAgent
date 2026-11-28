package net.xinkong.furagent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.pm.ServiceInfo
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import net.xinkong.furagent.bridge.AndroidHttpFileServer
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.data.SettingsStore
import net.xinkong.furagent.data.appPrefs
import net.xinkong.furagent.shared.util.describe

/**
 * FurAgent 互联互通服务：维持手机与电脑之间的桥接连接。
 *
 * 设计取舍（用户明确要求「后台服务，不要常驻通知」）：
 *  - Android 8+ 禁止应用在后台直接 startService，所以启动仍走 startForegroundService；
 *  - onCreate 里用一条 IMPORTANCE_NONE 的瞬时通知满足系统要求，随即 stopForeground 移除——
 *    通知栏不常驻，但服务以 START_STICKY 常驻，系统回收后自动重建并重连；
 *  - 不依赖开机广播 / 自启动权限 / root：国内 ROM 拦截 BOOT_COMPLETED 是常态。
 *
 * 进程被系统回收后，START_STICKY 让系统重建服务并重放 onStartCommand；
 * 进程因其它组件（闹钟、其它服务）重启时，Application.onCreate 也会按设置拉起本服务。
 * 连接断开后的退避重连由 PcBridgeClient.connectLoop 负责。
 */
class BridgeService : Service() {

    companion object {
        private const val CHANNEL_ID = "furagent_bridge_silent"
        private const val NOTIFICATION_ID = 1003
        private const val CHANNEL_NAME = "FurAgent 互联互通"

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, BridgeService::class.java))
            } catch (e: Exception) {
                AgentLogger.log("SYS", "启动互联互通服务失败：${e.describe}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BridgeService::class.java))
            } catch (e: Exception) {
                AgentLogger.log("SYS", "停止互联互通服务失败：${e.describe}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AgentLogger.log("SYS", "BridgeService onCreate")
        // HTTP 文件接收服务随桥接服务存活：页面退出但服务还在时，文件推送仍可用。
        try {
            if (!AndroidHttpFileServer.isRunning()) {
                val settings = SettingsStore.load(appPrefs())
                AndroidHttpFileServer.setReceiveDir(settings.pcReceiveDir)
                val port = (settings.pcBridgePort + 1).coerceIn(1, 65535)
                AndroidHttpFileServer.start(this, port)
                AgentLogger.log("BRIDGE", "HTTP 文件服务随桥接启动，端口=$port")
            }
        } catch (e: Exception) {
            AgentLogger.log("ERR", "桥接服务启动 HTTP 文件服务失败：${e.describe}")
        }
        // 瞬时前台通知：只为满足 Android 8+ 的启动约束，随后立刻移除，不留常驻通知。
        try {
            createSilentChannel()
            startForeground(
                NOTIFICATION_ID, buildTransientNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            AgentLogger.log("ERR", "BridgeService 前台启动转后台失败：${e.describe}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val settings = try {
            SettingsStore.load(appPrefs())
        } catch (e: Exception) {
            AgentLogger.log("ERR", "读取桥接设置失败：${e.describe}")
            null
        }
        if (settings == null || !settings.pcBridgeEnabled || settings.pcBridgeHost.isBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!PcBridgeClient.isConnected()) {
            PcBridgeClient.connect(this, settings.pcBridgeHost, settings.pcBridgePort, settings)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        AgentLogger.log("SYS", "BridgeService onDestroy")
        try {
            AndroidHttpFileServer.stop()
        } catch (e: Exception) {
            AgentLogger.log("SYS", "停止 HTTP 文件服务失败：${e.describe}")
        }
        super.onDestroy()
    }

    /** IMPORTANCE_NONE + setShowBadge(false)：渠道本身不在通知栏显示。 */
    private fun createSilentChannel() {
        try {
            val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_NONE)
                        .apply { setShowBadge(false); enableVibration(false); enableLights(false) }
                )
            }
        } catch (e: Exception) {
            AgentLogger.log("ERR", "创建互联互通通知渠道失败：${e.describe}")
        }
    }

    private fun buildTransientNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(CHANNEL_NAME)
            .setOngoing(true)
            .setSilent(true)
            .build()
}
