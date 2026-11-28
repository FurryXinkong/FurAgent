package net.xinkong.furagent.desktop.system

import java.io.File

/**
 * 桌面端「打开文件 / 在文件管理器中揭示」的统一入口。
 *
 * 有的静默吞异常、有的弹 Toast。这里统一优先 java.awt.Desktop，
 * 不支持时按平台回退到系统命令。
 */
object DesktopFileLauncher {

    /** 用系统默认程序打开文件。 */
    fun open(path: String): Result<Unit> = runCatching {
        val f = File(path)
        require(f.exists()) { "文件不存在：$path" }
        val d = java.awt.Desktop.getDesktop()
        if (d.isSupported(java.awt.Desktop.Action.OPEN)) {
            d.open(f)
        } else {
            ProcessBuilder(*openCommand(f.absolutePath)).start()
        }
    }

    /** 用系统文件管理器打开目录；目录不存在时可选创建。 */
    fun openDirectory(path: String, createIfMissing: Boolean = false): Result<Unit> = runCatching {
        val dir = File(path)
        if (!dir.exists()) {
            require(createIfMissing) { "目录不存在：$path" }
            require(dir.mkdirs() || dir.exists()) { "无法创建目录：$path" }
        }
        val d = java.awt.Desktop.getDesktop()
        if (d.isSupported(java.awt.Desktop.Action.OPEN)) {
            d.open(dir)
        } else {
            ProcessBuilder(*openCommand(dir.absolutePath)).start()
        }
    }

    /** 在文件管理器中选中该文件（reveal 与 open 语义不同，不能合并）。 */
    fun reveal(path: String): Result<Unit> = runCatching {
        val f = File(path)
        require(f.exists()) { "文件不存在：$path" }
        val d = java.awt.Desktop.getDesktop()
        if (d.isSupported(java.awt.Desktop.Action.OPEN) && DesktopPlatform.isMac) {
            ProcessBuilder("open", "-R", f.absolutePath).start()
        } else {
            ProcessBuilder(*revealCommand(f.absolutePath)).start()
        }
    }

    private fun openCommand(path: String): Array<String> = when {
        DesktopPlatform.isWindows -> arrayOf("cmd", "/c", "start", "", path)
        DesktopPlatform.isMac -> arrayOf("open", path)
        else -> arrayOf("xdg-open", path)
    }

    private fun revealCommand(path: String): Array<String> = when {
        DesktopPlatform.isWindows -> arrayOf("explorer", "/select,", path)
        else -> arrayOf("xdg-open", File(path).parentFile?.absolutePath ?: ".")
    }
}
