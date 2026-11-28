package net.xinkong.furagent

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import net.xinkong.furagent.data.appPrefs
import net.xinkong.furagent.shared.util.describe
import java.io.File

/**
 * 进程启动时注入 i18n 资源读取器。
 * shared 的 composeResources/files 在 com.android.kotlin.multiplatform.library 下
 * 不会进 APK，语言包由 gradle 同步到 app/src/main/assets/i18n，这里从 assets 读。
 */
class FurAgentApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 内容句柄持久化：进程重启后 $vN 仍可解析。
        net.xinkong.furagent.shared.util.ContentHandleStore.init(filesDir)
        // 上下文状态持久化：压缩摘要 / 用量 / 回溯累计跨进程恢复。
        net.xinkong.furagent.shared.util.ContextStateJvm.init(filesDir)
        net.xinkong.furagent.shared.util.ConversationCompactor.init(filesDir)
        // 进程级完成事件分发器：页面退出后后台 Agent 仍要推送完成事件，
        // 因此 scope 随进程存活，不随 Activity 销毁（见项目进程级资源约定）。
        runCatching {
            net.xinkong.furagent.shared.events.EventDispatcher.start(
                CoroutineScope(SupervisorJob() + Dispatchers.IO),
                File(filesDir, "config/events.json"),
                File(filesDir, "events_outbox.jsonl")
            )
        }.onFailure { e ->
            net.xinkong.furagent.core.AgentLogger.log("EVENT", "dispatcher init failed: ${e.describe}")
        }
        // 桥接常驻：进程启动后按设置拉起互联互通前台服务。
        // 前台服务由系统按 START_STICKY 恢复，不依赖开机广播 / 自启动权限。
        runCatching {
            val settings = net.xinkong.furagent.data.SettingsStore.load(appPrefs())
            if (settings.pcBridgeEnabled && settings.pcBridgeHost.isNotBlank()) {
                net.xinkong.furagent.service.BridgeService.start(this)
            }
        }.onFailure { e ->
            net.xinkong.furagent.core.AgentLogger.log(
                "BRIDGE", "拉起互联互通服务失败：${e.describe}"
            )
        }
        // 作息闹钟：进程被杀后闹钟可能丢失，这里只在没有有效闹钟时补排一次。
        runCatching { net.xinkong.furagent.wake.AndroidWake.ensureScheduled(this) }
        net.xinkong.furagent.shared.i18n.Localization.setResourceReader { path ->
            try { assets.open(path).use { it.readBytes() } }
            catch (e: Exception) { null }
        }
    }
}
