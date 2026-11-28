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

    private fun sealForPeer(rel: String, text: String): String =
        net.xinkong.furagent.shared.security.SyncSecretSeal.seal(text, PcBridgeClient.getPeerPublicKey())

    private fun unsealFromPeer(rel: String, text: String): String =
        net.xinkong.furagent.shared.security.SyncSecretSeal.unseal(text, PcBridgeClient.getPeerPublicKey())

    fun export(
        context: Context,
        device: String = "phone",
        sections: Set<String> = emptySet(),
        deviceName: String = PcBridgeClient.getLocalDeviceName()
    ): String {
        // 关键：SessionStore.save 有 500ms 写盘节流，最新聊天记录可能还在 pending 队列。
        // 打包前强制落盘，否则 push 的是旧会话——这正是"手机最新聊天记录同步不过去"的根因之一。
        try { SessionStore.flushPending(context) } catch (_: Exception) { }
        val b = SyncBundle.collect(paths(context), device, sections, deviceName, ::sealForPeer)
        // 自动同步每 15 秒一轮，打包明细属于调试信息。
        AgentLogger.debug(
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
                    // 与桌面端一致：磁盘写了但 Compose state 不会自动更新，
                    // 必须显式通知，否则用户看到的还是旧会话。
                    net.xinkong.furagent.core.UiRefreshBus.post(
                        net.xinkong.furagent.core.UiRefreshBus.RefreshEvent.Sessions(id)
                    )
                    true
                }
            }
        }
        val report = SyncBundle.apply(
            paths(context), bundle, writer, dryRun,
            unseal = ::unsealFromPeer,
            onDeleteSession = { id ->
                if (!dryRun) {
                    SessionStore.delete(context, id)
                    net.xinkong.furagent.core.UiRefreshBus.post(
                        net.xinkong.furagent.core.UiRefreshBus.RefreshEvent.Sessions(id)
                    )
                }
            }
        )
        // SessionStore.save 有 500ms 写盘节流；同步合并后立即 flush，
        // 避免紧接着的指纹比对/再导出读到尚未落盘的旧会话，造成"指纹反复不同"。
        if (!dryRun && (report.added > 0 || report.updated > 0)) {
            try { SessionStore.flushPending(context) } catch (_: Exception) { }
            // 同步会直接写 memory.json 并把 mtime 还原成来源端时间，缓存按 mtime 判新会漏判。
            net.xinkong.furagent.data.MemoryStore.invalidateCache()
        }
        val line = "合并同步包：来源设备=${bundle.displayName()}（角色=${bundle.device}）| " +
                "新增 ${report.added} 更新 ${report.updated} 跳过 ${report.skipped}" +
                (if (origin.isBlank()) "" else " | 来源通道=$origin") +
                (if (dryRun) " | 预演未落盘" else "")
        // 与桌面端一致：无变更的空转写 DEBUG，真实变更才写 INFO。
        if (report.added == 0 && report.updated == 0) AgentLogger.debug("SYNC", line)
        else AgentLogger.info("SYNC", line)
        return report
    }

    fun fingerprint(context: Context, device: String = "phone"): String {
        // 指纹必须反映最新会话（含节流窗口内的写入），否则会误判"两端一致"而跳过同步。
        try { SessionStore.flushPending(context) } catch (_: Exception) { }
        return SyncBundle.collect(paths(context), device, emptySet(), PcBridgeClient.getLocalDeviceName(), ::sealForPeer).fingerprint()
    }
}
