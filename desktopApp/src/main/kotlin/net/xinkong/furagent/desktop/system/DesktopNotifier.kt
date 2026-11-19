package net.xinkong.furagent.desktop.system

import java.awt.SystemTray
import java.awt.TrayIcon

/**
 * 桌面通知。
 *
 * 使用 JDK 内置 `SystemTray` + `TrayIcon.displayMessage`：
 *  - Windows / macOS / Linux 都支持
 *  - 不需要额外依赖（JNA / PowerShell）
 *  - 会走系统通知中心，不会一闪而过
 *
 * 只创建 TrayIcon 用来发通知，**不挂菜单**（之前 AWT PopupMenu 中文是方块，
 * 那个功能已删除；本次只保留弹通知能力，菜单相关 API 保留为空实现）。
 *
 * 初始化失败（无系统托盘 / 权限不足 / headless 环境）时降级为日志。
 */
object DesktopNotifier {

    data class TrayActions(
        val onShowWindow: () -> Unit = {},
        val onHideWindow: () -> Unit = {},
        val onOpenSettings: () -> Unit = {},
        val onQuitApp: () -> Unit = {},
        /**
         * 复用 Compose Tray 发通知：返回 true 表示已成功投递。
         * 常驻托盘由 Compose 的 Tray 创建时，本模块不再自建第二个图标，
         * 而是走这条通道真正弹通知——绝不退化成"只打日志"。
         */
        val onNotify: (title: String, content: String, type: NotificationType) -> Boolean = DEFAULT_NOTIFY
    )

    /** 通知类型：映射到 Compose Notification.Type / AWT TrayIcon.MessageType。 */
    enum class NotificationType { NONE, INFO, WARNING, ERROR }

    private val DEFAULT_NOTIFY: (String, String, NotificationType) -> Boolean = { _, _, _ -> false }

    @Volatile private var actions: TrayActions = TrayActions()

    fun setActions(a: TrayActions) {
        actions = a
        // 注册了 Compose Tray 通道：允许启用，不必自建第二个图标
        if (a.onNotify !== DEFAULT_NOTIFY) composeTrayAvailable = true
    }

    @Volatile private var trayIcon: TrayIcon? = null
    @Volatile private var initialized = false
    @Volatile private var available = false
    @Volatile private var composeTrayAvailable = false
    private val initLock = Any()

    private fun ensureInit() {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            initialized = true
            try {
                if (!SystemTray.isSupported()) {
                    DesktopLogger.warn("Notify", "系统不支持 SystemTray，通知将只写日志")
                    available = false
                    return
                }
                val tray = SystemTray.getSystemTray()
                // 已有托盘图标（通常是 Compose 的 Tray）：不再自建第二个图标，
                // 也不再"降级为只打日志"——通知改走 Compose Tray 通道真正弹出。
                val existing = tray.trayIcons
                if (existing.isNotEmpty() || composeTrayAvailable) {
                    DesktopLogger.info(
                        "Notify",
                        "复用已有托盘图标（${existing.size} 个），通知走 Compose Tray 通道"
                    )
                    available = true
                    return
                }
                val image = net.xinkong.furagent.desktop.ui.AppIcon.awtImage()
                val icon = TrayIcon(image, "FurAgent").apply {
                    isImageAutoSize = true
                }
                tray.add(icon)
                trayIcon = icon
                available = true
                DesktopLogger.info("Notify", "系统通知已就绪")
            } catch (e: Exception) {
                DesktopLogger.warn(
                    "Notify",
                    "初始化系统通知失败（降级为日志）：${e.javaClass.simpleName}: ${e.message}"
                )
                available = false
            }
        }
    }

    /**
     * 发送系统通知。
     *
     * @param title 标题
     * @param content 内容
     */
    fun notify(title: String, content: String) {
        try {
            DesktopLogger.info("Notify", "$title - $content")
        } catch (_: Exception) {
            // 日志本身失败也不能影响后续
        }

        // 优先走 Compose Tray 通道（常驻托盘由 Compose 创建时）
        val nt = NotificationType.INFO
        try {
            if (actions.onNotify(title, content, nt)) return
        } catch (e: Exception) {
            DesktopLogger.warn("Notify", "Compose Tray 通知失败：${e.message}")
        }

        ensureInit()
        if (!available) return

        try {
            val icon = trayIcon ?: return
            val msgType = when (nt) {
                NotificationType.NONE -> TrayIcon.MessageType.NONE
                NotificationType.INFO -> TrayIcon.MessageType.INFO
                NotificationType.WARNING -> TrayIcon.MessageType.WARNING
                NotificationType.ERROR -> TrayIcon.MessageType.ERROR
            }
            icon.displayMessage(
                title.ifBlank { "FurAgent" },
                content.take(500),
                msgType
            )
        } catch (e: Exception) {
            DesktopLogger.warn(
                "Notify",
                "发送系统通知失败：${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    /** 关闭时清理托盘图标。 */
    fun shutdown() {
        try {
            trayIcon?.let { SystemTray.getSystemTray().remove(it) }
        } catch (_: Exception) { }
        trayIcon = null
        available = false
        initialized = false
    }
}