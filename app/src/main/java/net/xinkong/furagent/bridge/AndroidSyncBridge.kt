package net.xinkong.furagent.bridge

import android.content.Context
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.data.SessionStore
import net.xinkong.furagent.shared.skill.SkillStore
import net.xinkong.furagent.shared.sync.SyncBundle
import net.xinkong.furagent.shared.sync.SyncSessionIO
import net.xinkong.furagent.tools.AndroidPaths
import java.io.File

/**
 * 手机端同步桥：把共享 SyncBundle 接到本机真实路径与会话存储上。
 *
 * 会话写入走 SessionStore.save()，它会同时更新 index.json。
 */
object AndroidSyncBridge {

    private fun paths(context: Context): SyncBundle.Paths {
        val root = AndroidPaths.dataDir(context)
        val scripts = try { SkillStore.scriptsDir() } catch (_: Exception) {
            AndroidPaths.scriptsDir(context)
        }
        return SyncBundle.Paths(
            root = root,
            dataDir = root,
            mcpFile = File(root, "mcp.json"),
            scriptsDir = scripts,
            sessionsDir = File(root, "sessions"),
            tempDir = File(AndroidPaths.tempDir(context), "sync")
        )
    }

    fun export(
        context: Context,
        device: String = "phone",
        sections: Set<String> = emptySet(),
        deviceName: String = PcBridgeClient.getLocalDeviceName()
    ): String {
        val b = SyncBundle.collect(paths(context), device, sections, deviceName)
        AgentLogger.log(
            "SYNC",
            "打包同步数据：${b.items.size} 项 | 来源设备=${b.displayName()} | 角色=${b.device}"
        )
        return SyncBundle.serialize(b)
    }

    fun apply(
        context: Context,
        text: String,
        dryRun: Boolean = false,
        origin: String = ""
    ): SyncBundle.ApplyReport {
        val bundle = SyncBundle.deserialize(text)
        val writer = SyncBundle.SessionWriter { path, content, incomingTs ->
            val id = File(path).name.removeSuffix(".json")
            val local = SessionStore.load(context, id)
            if (!dryRun && local != null && local.updatedAt > incomingTs) {
                false
            } else {
                val session = SyncSessionIO.parse(content) {
                    android.util.Base64.decode(it, android.util.Base64.DEFAULT)
                }
                if (session == null) {
                    false
                } else if (dryRun) {
                    true
                } else {
                    SessionStore.save(context, session)
                    true
                }
            }
        }
        val report = SyncBundle.apply(paths(context), bundle, writer, dryRun)
        // SessionStore.save 有 500ms 写盘节流；同步合并后立即 flush，
        // 避免紧接着的指纹比对/再导出读到尚未落盘的旧会话，造成"指纹反复不同"。
        if (!dryRun && (report.added > 0 || report.updated > 0)) {
            try { SessionStore.flushPending(context) } catch (_: Exception) { }
        }
        AgentLogger.log(
            "SYNC",
                    "合并同步包：来源设备=${bundle.displayName()}（角色=${bundle.device}）| " +
                    "新增 ${report.added} 更新 ${report.updated} 跳过 ${report.skipped}" +
                    (if (origin.isBlank()) "" else " | 来源通道=$origin") +
                    (if (dryRun) " | 预演未落盘" else "")
        )
        return report
    }

    fun fingerprint(context: Context, device: String = "phone"): String =
        SyncBundle.collect(paths(context), device, emptySet(), PcBridgeClient.getLocalDeviceName()).fingerprint()
}
