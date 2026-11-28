package net.xinkong.furagent.desktop.system

import java.util.Locale

/**
 * 桌面端平台检测（唯一真相源）。
 *
 * 在土耳其语等 locale 下 lowercase 行为不同；统一到这里避免平台判断漂移。
 */
object DesktopPlatform {
    val name: String = System.getProperty("os.name").orEmpty()
    val nameLower: String = name.lowercase(Locale.ROOT)
    val isWindows: Boolean get() = nameLower.contains("win")
    val isMac: Boolean get() = nameLower.contains("mac")
    val isLinux: Boolean get() = nameLower.contains("linux")

    /** 跨平台 shell 命令前缀。 */
}
