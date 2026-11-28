package net.xinkong.furagent.desktop.bridge

import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.data.getSystemHostname
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.sync.SyncBundle
import net.xinkong.furagent.shared.sync.SyncSessionIO
import java.io.File
import java.util.Base64

/**
 * 桌面端同步桥：把共享 SyncBundle 接到本机的真实路径与会话存储上。
 *
 * 会话写入走 DesktopSessionStore.save()，它会同时更新 index.json，
 * 保证同步进来的会话立刻出现在列表里。
 */
object DesktopSyncBridge {

    private fun paths(): SyncBundle.Paths = SyncBundle.Paths(
        root = DesktopPaths.rootDir(),
        dataDir = DesktopPaths.dataDir(),
        mcpFile = File(DesktopPaths.configDir(), "mcp.json"),
        scriptsDir = DesktopPaths.scriptsDir(),
        sessionsDir = DesktopPaths.sessionDir(),
        tempDir = File(DesktopPaths.rootDir(), "temp/sync")
    )

    /** 打包本机数据给对端拉取；返回序列化文本。 */
    fun export(
        device: String = "pc",
        sections: Set<String> = emptySet(),
        deviceName: String = getSystemHostname()
    ): String {
        val bundle = SyncBundle.collect(paths(), device, sections, deviceName, ::sealForPeer)
        logPacked(bundle)
        return SyncBundle.serialize(bundle)
    }

    /** 打包成 Bundle 对象（工具需要读 items 分类统计）。 */
    fun exportBundle(
        device: String = "pc",
        sections: Set<String> = emptySet(),
        deviceName: String = getSystemHostname()
    ): SyncBundle.Bundle = SyncBundle.collect(paths(), device, sections, deviceName, ::sealForPeer)

    /** 落一份同步包到临时文件（供 /download 拉取）。 */
    fun exportTempFile(device: String = "pc", deviceName: String = getSystemHostname()): File {
        val p = paths()
        val bundle = SyncBundle.collect(p, device, emptySet(), deviceName, ::sealForPeer)
        logPacked(bundle)
        return SyncBundle.writeTemp(p, bundle)
    }

    private fun sealForPeer(rel: String, text: String): String =
        net.xinkong.furagent.shared.security.SyncSecretSeal.seal(text, BridgeServer.peerPublicKey())

    private fun unsealFromPeer(rel: String, text: String): String =
        net.xinkong.furagent.shared.security.SyncSecretSeal.unseal(text, BridgeServer.peerPublicKey())

    /** 统一出口：每次打包都写清「本机是谁、角色是什么、多少项」。 */
    private fun logPacked(bundle: SyncBundle.Bundle) {
        // 自动同步每 15 秒一轮，打包明细属于调试信息。
        DesktopLogger.debug(
            "Sync",
            "打包同步数据：${bundle.items.size} 项 | 来源设备=${bundle.displayName()} | 角色=${bundle.device}"
        )
    }

    /**
     * 合并对端同步包。会话按 updatedAt LWW、保留原 id。
     *
     * @param origin 传输通道信息（HTTP 远端地址 / 桥接设备），只用于日志溯源。
     */
    fun apply(text: String, dryRun: Boolean = false, origin: String = ""): SyncBundle.ApplyReport {
        val bundle = SyncBundle.deserialize(text)
        val writer = SyncBundle.SessionWriter { path, content, incomingTs ->
            val id = File(path).name.removeSuffix(".json")
            val local = DesktopSessionStore.load(id)
            // LWW：本地较新则跳过（保留本地），否则用对端版本覆盖（保留同一 id）。
            if (!dryRun && local != null && local.updatedAt > incomingTs) {
                false
            } else {
                val session = SyncSessionIO.parse(
                    content,
                    DesktopPaths.importedImagesDir()
                ) { Base64.getDecoder().decode(it) }
                if (session == null || dryRun) {
                    session != null // dryRun 时只报告"可解析即会写"
                } else {
                    DesktopSessionStore.save(session)
                    // 关键：同步写入会话后立即通知 UI 刷新。
                    // 以前数据写进磁盘了但 sessionList/messages 的 Compose state 没更新，
                    // 用户看到的就是"手机聊天记录没同步过来"（其实已在盘上，只是界面没刷）。
                    net.xinkong.furagent.desktop.core.UiRefreshBus.post(
                        net.xinkong.furagent.desktop.core.UiRefreshBus.RefreshEvent.Sessions(id)
                    )
                    true
                }
            }
        }
        val report = SyncBundle.apply(
            paths(), bundle, writer, dryRun,
            unseal = ::unsealFromPeer,
            onDeleteSession = { id ->
                if (!dryRun) {
                    DesktopSessionStore.delete(id)
                    // 与上面的写入分支对称：对端删掉的会话磁盘已删，但 Compose
                    // state 不会自动更新，必须显式发刷新事件，否则 UI 上仍显示。
                    net.xinkong.furagent.desktop.core.UiRefreshBus.post(
                        net.xinkong.furagent.desktop.core.UiRefreshBus.RefreshEvent.Sessions(id)
                    )
                }
            }
        )
        val line = "合并同步包：来源设备=${bundle.displayName()}（角色=${bundle.device}）| " +
                "新增 ${report.added} 更新 ${report.updated} 跳过 ${report.skipped}" +
                (if (origin.isBlank()) "" else " | 来源通道=$origin") +
                (if (dryRun) " | 预演未落盘" else "")
        // 自动同步每 15 秒一轮；无变更时写 DEBUG，避免日志页被空转刷屏。
        if (report.added == 0 && report.updated == 0) DesktopLogger.debug("Sync", line)
        else {
            DesktopLogger.info("Sync", line)
            // 同步直接写 memory.json 且还原 mtime，必须显式清缓存，否则 list() 读到旧列表。
            if (!dryRun) net.xinkong.furagent.desktop.data.MemoryStore.invalidateCache()
        }
        return report
    }

    /** 轻量指纹，供手机端 status 对比两端是否一致，不传全量数据。 */
    fun fingerprint(device: String = "pc"): String {
        val bundle = SyncBundle.collect(paths(), device, emptySet(), getSystemHostname(), ::sealForPeer)
        return bundle.fingerprint()
    }
}
