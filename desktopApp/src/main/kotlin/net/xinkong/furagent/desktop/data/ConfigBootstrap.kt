package net.xinkong.furagent.desktop.data

import net.xinkong.furagent.desktop.system.DesktopLogger
import java.io.File

/**
 * 首次运行配置初始化。
 *
 * 从 `Main.kt` 抽出来，落到 `data/` 包（TOAI §22.1）。
 *
 * 职责：
 *   - 触发所有功能域目录 mkdirs（config / data / state / exports / assets / history / scripts / logs / temp）
 *   - 首次启动时创建 5 个空 JSON 文件（内容写 `[]`，标准 JSON 不支持注释）
 *
 * 只认规范化新布局，不做旧目录/路径迁移（数据字段级的缺省兼容不在此列）。
 * 幂等：已存在的文件不动。任何异常都只记日志，不阻塞启动。
 */
object ConfigBootstrap {

    /** 确保所有目录、初始配置文件就位。 */
    fun ensureAllConfigFiles() {
        try {
            // 触发所有功能域 + 子目录 mkdirs（DesktopPaths.under 自身也会建，这里显式列出便于审计）
            listOf(
                DesktopPaths.rootDir(), DesktopPaths.configDir(), DesktopPaths.dataDir(),
                DesktopPaths.stateDir(), DesktopPaths.assetsDir(), DesktopPaths.historyDir(),
                DesktopPaths.exportsDir(), DesktopPaths.scriptsDir(), DesktopPaths.logsDir(),
                DesktopPaths.tempDir(), DesktopPaths.screenshotsDir(), DesktopPaths.sessionDir(),
                DesktopPaths.diaryDir(), DesktopPaths.kbDir(), DesktopPaths.draftsDir(),
                DesktopPaths.importedImagesDir(), DesktopPaths.generatedImagesDir(),
                DesktopPaths.receivedDir()
            ).forEach { it.mkdirs() }

            val initialFiles = listOf(
                File(DesktopPaths.configDir(), "mcp.json"),
                File(DesktopPaths.configDir(), "direct_devices.json"),
                File(DesktopPaths.stateDir(), "workflows.json"),
                File(DesktopPaths.stateDir(), "schedules.json"),
                File(DesktopPaths.dataDir(), "memory.json")
            )
            var created = 0
            initialFiles.forEach { f ->
                if (!f.exists()) {
                    try {
                        f.writeText("[]", Charsets.UTF_8)
                        created++
                    } catch (e: Exception) {
                        DesktopLogger.warn(
                            "SYS",
                            "创建初始文件失败：${f.absolutePath} - ${e.message}"
                        )
                    }
                }
            }
            if (created > 0) {
                DesktopLogger.info("SYS", "首次运行初始化：创建 $created 个配置文件")
            }
        } catch (e: Exception) {
            DesktopLogger.warn("SYS", "初始化配置目录失败：${e.message}")
        }
    }

}