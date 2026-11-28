package net.xinkong.furagent.desktop

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.SessionMeta
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.data.Session

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.*
import kotlinx.coroutines.*
import net.xinkong.furagent.desktop.bridge.BridgeServer
import net.xinkong.furagent.desktop.bridge.DesktopNotificationManager
import net.xinkong.furagent.desktop.bridge.HttpFileServer
import net.xinkong.furagent.desktop.core.*
import net.xinkong.furagent.desktop.core.mcp.McpManager
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.desktop.mcp.FurAgentMcpServer
import net.xinkong.furagent.desktop.system.*
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.desktop.ui.*
import net.xinkong.furagent.shared.data.deleteMessagePair
import net.xinkong.furagent.shared.events.AgentCompletionEvent
import net.xinkong.furagent.shared.events.AgentEventBus
import net.xinkong.furagent.shared.events.EventDispatcher
import net.xinkong.furagent.desktop.api.FurAgentApiServer
import net.xinkong.furagent.shared.update.UpdateChecker
import net.xinkong.furagent.shared.update.UpdateInfo
import net.xinkong.furagent.shared.util.DateFormats
import org.json.JSONObject
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds

private fun shutdownAndExit() {
    try { FurAgentApiServer.stop() } catch (_: Throwable) { }
    try { FurAgentMcpServer.stop() } catch (_: Throwable) { }
    try { EventDispatcher.stop() } catch (_: Throwable) { }
    try { net.xinkong.furagent.desktop.wake.WakeEngine.shutdown() } catch (_: Throwable) { }
    try { net.xinkong.furagent.desktop.superagent.DesktopSuperagent.stop() } catch (_: Throwable) { }
    try { net.xinkong.furagent.desktop.tools.ScrcpyTools.shutdownAll() } catch (_: Throwable) { }
    try { net.xinkong.furagent.desktop.workbench.ProcessWatcher.stop() } catch (_: Throwable) { }
    try { net.xinkong.furagent.desktop.wake.FileEventWatcher.stop() } catch (_: Throwable) { }
    try { net.xinkong.furagent.desktop.workbench.AgentWorkLoop.stop() } catch (_: Throwable) { }
    try { TaskScheduler.stop() } catch (_: Throwable) { }
    try { BridgeServer.stop() } catch (_: Throwable) { }
    try { HttpFileServer.stop() } catch (_: Throwable) { }
    try { McpManager.shutdown() } catch (_: Throwable) { }
    try { DesktopSpeechHelper.stop() } catch (_: Throwable) { }
    try { JnaScreenController.shutdown() } catch (_: Throwable) { }
    try { GlobalHotkeyManager.shutdown() } catch (_: Throwable) { }
    try { DesktopNotifier.shutdown() } catch (_: Throwable) { }
    try { DesktopLogger.info("SYS", "正在退出") } catch (_: Throwable) { }
    exitProcess(0)
}

/**
 * 用系统文件管理器打开目录。
 * 导出完成后直接把用户带到导出文件夹，不用自己去 ~/.furagent/exports 里找。
 */
fun openPathInSystem(path: String) {
    DesktopFileLauncher.openDirectory(path, createIfMissing = true)
}

/**
 * 全局崩溃处理
 *
 * 背景：桌面端（Compose Desktop / Skiko）在未捕获异常时，JVM 默认会弹一个
 * AWT 原生错误对话框（只有一个路径/堆栈，点“确定”后进程就退出）。
 * 用户看到的就是“莫名其妙弹个框，确认后软件就崩了”。
 *
 * 方案：
 *   1. 装全局 UncaughtExceptionHandler，把异常写进日志文件，不再弹原生框；
 *   2. 关掉 AWT 的异常弹窗（sun.awt.exception.handler / 系统属性）；
 *   3. 崩溃后不直接 exitProcess，让用户能继续看到界面（除非是致命错误）。
 *
 * 日志位置：~/.furagent/logs/crash-*.log（与 DesktopLogger 同目录）。
 */
private fun installGlobalCrashHandler() {
    // AWT 的 EDT 不走 setDefaultUncaughtExceptionHandler，
    // 必须把处理器类名设给 sun.awt.exception.handler，否则剪贴板被占用时
    // 会弹原生框 “cannot open system clipboard”。
    // 注意：这里必须设**类名**，设空字符串是无效值（AWT 会回退到默认弹框）。
    try {
        System.setProperty("sun.awt.exception.handler", AwtExceptionHandler::class.java.name)
    } catch (_: Throwable) { }

    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        try {
            val sw = java.io.StringWriter()
            throwable.printStackTrace(java.io.PrintWriter(sw))
            val stack = sw.toString()
            val header = "[${DateFormats.formatFullMs()}] " +
                    "线程 ${thread.name} 未捕获异常：${throwable.javaClass.name}: ${throwable.message}\n"
            // 优先走 DesktopLogger（已初始化时）；否则直接写文件
            try {
                DesktopLogger.error("CRASH", header + stack)
            } catch (_: Throwable) {
                try {
                    val dir = File(System.getProperty("user.home"), ".furagent/logs")
                    dir.mkdirs()
                    val f = File(dir, "crash-${System.currentTimeMillis()}.log")
                    f.writeText(header + stack)
                } catch (_: Throwable) { }
            }
        } catch (_: Throwable) { }
        // 不再调用 defaultHandler（它会弹 AWT 原生框并退出）
    }
}

fun main() {
    // 最先装全局崩溃处理器，拦住 JVM 原生错误弹窗
    installGlobalCrashHandler()

    // 设备根密钥必须在任何 SecretCodec 读写之前注入
    net.xinkong.furagent.desktop.security.DesktopDeviceKey.install()

    // UI 卡死看门狗：独立守护线程，UI 超过 5 秒无心跳就把全线程栈 dump 到
    // ~/.furagent/logs/stuck-*.log。卡死时日志写不进去，只能靠这个抓现场。
    UiWatchdog.start()

    val renderApi = System.getenv("FURAGENT_RENDER")?.takeIf { it.isNotBlank() } ?: "OPENGL"
    System.setProperty("skiko.renderApi", renderApi)

    // 抑制 Skiko 原生崩溃弹窗
    // Skiko 在渲染线程崩溃时会弹一个 Windows 原生 MessageBox（只显示一个日志路径），
    // 用户点“确定”后进程就退出。这里关掉它的弹窗行为，让异常走我们的日志。
    // 不同 Skiko 版本属性名不同，全部设一遍，不存在的属性会被忽略。
    try { System.setProperty("skiko.win.exception.handler", "") } catch (_: Throwable) { }
    try { System.setProperty("skiko.exception.handler", "") } catch (_: Throwable) { }
    try { System.setProperty("skiko.crash.report", "false") } catch (_: Throwable) { }
    try { System.setProperty("skiko.show.crash.dialog", "false") } catch (_: Throwable) { }

    application {
        LaunchedEffect(Unit) {
            // 首次运行 自动创建所有目录和初始配置文件
            // 实现已移到 data/ConfigBootstrap.kt
            ConfigBootstrap.ensureAllConfigFiles()
            // 内容句柄持久化：进程重启后 $vN 仍可解析。
            net.xinkong.furagent.shared.util.ContentHandleStore.init(
                DesktopPaths.dataDir()
            )
            // 上下文状态持久化：压缩摘要、用量快照、回溯累计重启后恢复，
            // 不再重复调压缩模型、不再把请求视图退回全量历史。
            net.xinkong.furagent.shared.util.ContextStateJvm.init(DesktopPaths.dataDir())
            net.xinkong.furagent.shared.util.ConversationCompactor.init(DesktopPaths.dataDir())

            val s = DesktopSettings.load()
            DesktopLogger.init()
            // 浏览器扩展随 FurAgent 内置，每次启动自动释放到数据目录。
            // 浏览器侧的一次性加载仍由用户完成（Chrome/Edge 禁止程序静默安装扩展）。
            runCatching { net.xinkong.furagent.desktop.system.PlaywrightDriver.ensureExtension() }
                .onFailure { DesktopLogger.warn("Browser", "Extension deploy failed: ${it.message}") }
            net.xinkong.furagent.shared.tools.ToolLogger.setHook { tag, msg ->
                DesktopLogger.info(tag, msg)
            }
            DesktopSettingsHolder.current = s
            // 环境检测读取手工配置的工具路径（多版本探测时置顶）
            EnvDetector.manualPathProvider = { key ->
                DesktopSettingsHolder.current.toolPath(key).ifBlank { null }
            }
            HttpFileServer.start(s.port + 1)
            BridgeServer.start(s.port)
            // 通知同步开关（手机 → 电脑）
            DesktopNotificationManager.load()
            TaskScheduler.start()
            McpManager.startAll()
            // FurAgent 官方 MCP Server（按保存的开关启动；默认关闭）
            FurAgentMcpServer.startIfEnabled()
            // 外部 REST API（非 MCP，默认关闭；登录 token 复用 HttpFileServer）
            FurAgentApiServer.startIfEnabled()
            // 统一完成事件：出站 webhook 分发器（配置 <configDir>/events.json，默认关闭）
            EventDispatcher.start(
                this,
                File(DesktopPaths.configDir(), "events.json"),
                File(DesktopPaths.dataDir(), "events_outbox.jsonl")
            )
            // 启动时按设置清理 temp 目录（只删程序生成的、超过 N 天的文件）
            TempCleaner.cleanupOnStartup(s.tempCleanupDays)
            // 双端共用 安装桌面端脚本运行时（ProcessBuilder 调系统 python）
            SkillStore.install()
            // 首次运行时创建示例脚本，让用户知道脚本目录怎么用
            SkillStore.ensureExample()
            // 启动项：按用户配置执行内置脚本 / 命令 / 外部脚本（异步，不阻塞 UI）
            net.xinkong.furagent.desktop.startup.DesktopStartupRunner.onAppStart(this)
            // 屏幕控制（UIA）。内部异步探活，不阻塞启动。
            JnaScreenController.init()
            GlobalHotkeyManager.init()
            // 作息引擎：按 <dataDir>/wake/schedule.json 自主睡醒（关掉时只是一份待命的配置）
            net.xinkong.furagent.desktop.wake.WakeEngine.init()
            // 事件工作台：文件/进程/脚本事件统一排队，由同一个工作循环串行处理。
            // 事件本身就是工作理由，不走作息引擎的「值不值得开口」判断。
            net.xinkong.furagent.desktop.workbench.AgentWorkLoop.start()
            net.xinkong.furagent.desktop.wake.FileEventWatcher.onHit = { rulePrompt, detail, lines ->
                net.xinkong.furagent.desktop.wake.WakeEngine.onFileEvent(rulePrompt, detail, lines)
            }
            net.xinkong.furagent.desktop.wake.FileEventWatcher.start()
            net.xinkong.furagent.desktop.workbench.ProcessWatcher.start()
            // 目录式条件引擎：config/superagent 下的 API 与触发器命中后进同一个工作台。
            net.xinkong.furagent.desktop.superagent.DesktopSuperagent.start()

            // 会话摘要：每天首次打开时异步跑一次（不阻塞 UI）
            launch {
                try {
                    SessionSummarizer.runOnStartup(s)
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        ensureActive()
                    }
                    DesktopLogger.warn("SYS", "会话摘要启动失败：${e.message}")
                }
            }

            // 重启恢复：上次退出时还在跑的子会话 = 被中断的，报告给用户。
            // 之前子代理跑在内存协程里，软件一重启全部丢失，
            // 用户连「刚才在跑什么」都不知道，只能重新派一遍。
            launch {
                try {
                    val interrupted = SubSessionRegistry.takeInterrupted()
                    if (interrupted.isNotEmpty()) {
                        DesktopLogger.warn(
                            "SYS",
                            "检测到 ${interrupted.size} 个被中断的子会话：" +
                                    interrupted.joinToString("、") { it.title }
                        )
                        ToastBus.info(
                            "上次有 ${interrupted.size} 个子代理被中断（软件重启），" +
                                    "可在「子代理」列表查看已完成的进度"
                        )
                    }
                } catch (e: Exception) {
                    DesktopLogger.warn("SYS", "子会话恢复检测失败：${e.message}")
                }
            }

            DesktopLogger.info("SYS", "渲染后端：$renderApi")
        }

        // settings 提升到 application 作用域，悬浮窗也要读它
        var settings by remember { mutableStateOf(DesktopSettings.load()) }

        // 常驻后台 窗口是否已收进托盘；托盘图标常驻，菜单可恢复/退出
        var hiddenToTray by remember { mutableStateOf(false) }
        val trayState = rememberTrayState()

        // 关闭统一入口 窗口右上角的 × 是自建标题栏按钮，它不会触发
        // onCloseRequest（那是系统声明的关闭事件）。之前它直接调 quitApp()，
        // 所以点×永远是真退出，closeToTray 开关形同虚设。现在两边走同一个入口。
        fun requestClose() {
            if (settings.closeToTray && java.awt.SystemTray.isSupported()) {
                // 只隐藏窗口，不发任何通知：托盘图标就在那儿，
                // 再弹一个“仍在后台运行”只会嫌烦。
                hiddenToTray = true
            } else {
                shutdownAndExit()
            }
        }

        Window(
            visible = !hiddenToTray,
            onCloseRequest = { requestClose() },
            title = "FurAgent Desktop",
            icon = AppIcon.painter(),
            undecorated = true,
            state = rememberWindowState(width = 1280.dp, height = 820.dp),
            onPreviewKeyEvent = { event ->
                // 排除 Shift/Alt，避免 Ctrl+Shift+N 也触发新建会话
                event.type == KeyEventType.KeyDown &&
                    event.isCtrlPressed &&
                    !event.isShiftPressed &&
                    !event.isAltPressed &&
                    when (event.key) {
                        Key.N -> { HotkeyBus.send(HotkeyBus.Action.NEW_CHAT); true }
                        Key.K -> { HotkeyBus.send(HotkeyBus.Action.SEARCH_SESSIONS); true }
                        Key.L -> { HotkeyBus.send(HotkeyBus.Action.CLEAR_INPUT); true }
                        Key.Comma -> { HotkeyBus.send(HotkeyBus.Action.OPEN_SETTINGS); true }
                        Key.B -> { HotkeyBus.send(HotkeyBus.Action.TOGGLE_SIDEBAR); true }
                        else -> false
                    }
            }
        ) {
            val window = this.window
            var isMaximized by remember { mutableStateOf(false) }
            // 最大化前的窗口位置和大小，还原时用（无边框窗口手动模拟最大化，必须自己记）
            var restoreBounds by remember { mutableStateOf<java.awt.Rectangle?>(null) }

            DisposableEffect(window) {
                MainWindowHolder.register(window)
                // 文件拖拽：AWT 窗口层接收拖进来的文件，转发给聊天输入区附件流水线。
                val dropTarget = object : java.awt.dnd.DropTarget() {
                    override fun drop(e: java.awt.dnd.DropTargetDropEvent) {
                        try {
                            e.acceptDrop(java.awt.dnd.DnDConstants.ACTION_COPY)
                            val flavors = e.transferable.transferDataFlavors
                            val fileFlavor = java.awt.datatransfer.DataFlavor.javaFileListFlavor
                            val picked = if (flavors.any { it.equals(fileFlavor) }) {
                                @Suppress("UNCHECKED_CAST")
                                (e.transferable.getTransferData(fileFlavor) as? List<File>)
                                    ?.filter { it.isFile } ?: emptyList()
                            } else emptyList()
                            FileDropBus.emit(picked)
                            e.dropComplete(picked.isNotEmpty())
                        } catch (_: Throwable) {
                            e.dropComplete(false)
                        }
                    }
                }
                val oldTarget = window.dropTarget
                window.dropTarget = dropTarget
                onDispose {
                    window.dropTarget = oldTarget
                    MainWindowHolder.register(null)
                }
            }

            fun quitApp() {
                shutdownAndExit()
            }

            // applySettings 由 UI 控件频繁触发（滑块拖动、开关切换）。
            // 同步写盘会阻塞主线程，改为后台异步写。仍需立即更新内存态，
            // 否则 UI 控件读不到新值。
            val settingsSaveScope = rememberCoroutineScope()
            fun applySettings(newSettings: DesktopSettings) {
                settings = newSettings
                DesktopSettingsHolder.current = newSettings
                EnvDetector.clearCache()
                settingsSaveScope.launch(Dispatchers.IO) { newSettings.save() }
            }

            fun toggleMaximize() {
                if (!isMaximized) {
                    // 记一下原来的位置，个别 JVM 上系统还原会跑位，兜底用
                    restoreBounds = window.bounds
                    // MAXIMIZED_BOTH 对无边框窗口不管用：Windows 看到「无边框 + 铺满整屏」
                    // 就按全屏独占路径处理（DirectFlip），所以最大化后跟全屏一样。
                    // 现在只铺「工作区」（已扣掉任务栏），窗口不覆盖整屏，
                    // 系统就不会当它是全屏，任务栏也正常可见。
                    runCatching {
                        val ge = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                        val wa = ge.maximumWindowBounds      // 工作区，已排除任务栏
                        val screen = ge.screenDevices.firstOrNull()?.defaultConfiguration?.bounds ?: wa
                        var w = wa.width
                        var h = wa.height
                        // 任务栏自动隐藏时工作区等于整屏，再缩 1px 避开全屏判定
                        if (w >= screen.width && h >= screen.height) {
                            w -= 1
                            h -= 1
                        }
                        window.extendedState = window.extendedState and java.awt.Frame.MAXIMIZED_BOTH.inv()
                        window.bounds = java.awt.Rectangle(wa.x, wa.y, w, h)
                    }
                    isMaximized = true
                } else {
                    window.extendedState = window.extendedState and java.awt.Frame.MAXIMIZED_BOTH.inv()
                    isMaximized = false
                    // 等系统把 NORMAL 状态处理完再校正一次位置，避免无边框窗口还原后跑位
                    val b = restoreBounds
                    if (b != null) {
                        javax.swing.SwingUtilities.invokeLater {
                            try {
                                if (window.extendedState and java.awt.Frame.MAXIMIZED_BOTH == 0) {
                                    window.bounds = b
                                }
                            } catch (_: Throwable) { }
                        }
                    }
                }
            }

            // 用 ComponentListener 监听 AWT 窗口状态变化，
            // 覆盖 Win+↑ / 双击标题栏等用户直接操作，保证 isMaximized 与实际状态一致
            DisposableEffect(window) {
                val listener = object : java.awt.event.ComponentAdapter() {
                    override fun componentResized(e: java.awt.event.ComponentEvent) {
                        try {
                            val wa = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
                            val b = window.bounds
                            val nowMax = kotlin.math.abs(b.width - wa.width) <= 2 &&
                                    kotlin.math.abs(b.height - wa.height) <= 2 &&
                                    kotlin.math.abs(b.x - wa.x) <= 2 &&
                                    kotlin.math.abs(b.y - wa.y) <= 2
                            if (nowMax != isMaximized) isMaximized = nowMax
                        } catch (_: Throwable) { }
                    }
                }
                window.addComponentListener(listener)
                onDispose { window.removeComponentListener(listener) }
            }

            DisposableEffect(Unit) {
                DesktopNotifier.setActions(
                    DesktopNotifier.TrayActions(
                        // 托盘/通知恢复窗口时必须同步 hiddenToTray，
                        // 否则 Window(visible = !hiddenToTray) 会在下一次重组时把窗口藏回去
                        onShowWindow = {
                            hiddenToTray = false
                            javax.swing.SwingUtilities.invokeLater {
                                window.isVisible = true
                                window.toFront()
                                window.requestFocus()
                            }
                        },
                        onHideWindow = {
                            javax.swing.SwingUtilities.invokeLater { window.isVisible = false }
                        },
                        onOpenSettings = {
                            hiddenToTray = false
                            javax.swing.SwingUtilities.invokeLater {
                                window.isVisible = true
                                window.toFront()
                                window.requestFocus()
                            }
                            HotkeyBus.send(HotkeyBus.Action.OPEN_SETTINGS)
                        },
                        onQuitApp = {
                            javax.swing.SwingUtilities.invokeLater { quitApp() }
                        },
                        // 通知走 Compose Tray 真正弹出（常驻托盘由 Compose 创建）。
                        // 只有 closeToTray 开启时 Tray 组件才存在，此时返回 true 表示已投递；
                        // 否则返回 false，让 DesktopNotifier 自建 TrayIcon 发通知。
                        onNotify = { title, content, type ->
                            if (!settings.closeToTray || !java.awt.SystemTray.isSupported()) {
                                false
                            } else {
                                try {
                                    val ct = when (type) {
                                        DesktopNotifier.NotificationType.NONE ->
                                            Notification.Type.None
                                        DesktopNotifier.NotificationType.WARNING ->
                                            Notification.Type.Warning
                                        DesktopNotifier.NotificationType.ERROR ->
                                            Notification.Type.Error
                                        else -> Notification.Type.Info
                                    }
                                    trayState.sendNotification(
                                        Notification(title, content, ct)
                                    )
                                    true
                                } catch (e: Exception) {
                                    false
                                }
                            }
                        }
                    )
                )
                onDispose { }
            }

            DisposableEffect(Unit) {
                HttpFileServer.setWindowActivator {
                    javax.swing.SwingUtilities.invokeLater {
                        window.isVisible = true
                        window.toFront()
                        window.requestFocus()
                    }
                }
                onDispose { HttpFileServer.setWindowActivator { } }
            }

            FurAgentTheme(themeMode = settings.themeMode) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize()) {
                            WindowTitleBar(
                                title = "FurAgent Desktop",
                                window = window,
                                onMinimize = {
                                    try { window.setState(java.awt.Frame.ICONIFIED) } catch (_: Exception) { }
                                },
                                onMaximize = { toggleMaximize() },
                                onClose = { requestClose() },
                                // 最大化状态下拖拽先还原，避免无边框窗口乱跳
                                isMaximized = isMaximized,
                                onRestoreIfMaximized = {
                                    val b = restoreBounds
                                    if (b != null) {
                                        window.extendedState = window.extendedState and
                                                java.awt.Frame.MAXIMIZED_BOTH.inv()
                                        window.bounds = b
                                        isMaximized = false
                                    }
                                }
                            )
                            App(settings = settings, onSettingsChange = { applySettings(it) })
                        }

                        // 右上角浮层区：工具运行状态 + 下载进度 + 轻提示
                        Column(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(end = 24.dp, top = 60.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.End
                        ) {
                            TaskFloatingBar()
                            ToastHost()
                        }
                        // 下载进度不再固定在右上角：开了侧边小窗就由小窗承载，
                        // 没开则退到右下角，避免长下载条挡住聊天内容。
                        if (!settings.floatingWindowEnabled) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 24.dp, bottom = 24.dp)
                            ) { DownloadToastBar() }
                        }
                    }
                }
            }
        }

        // 常驻后台 系统托盘：关闭窗口后靠它恢复/退出
        if (settings.closeToTray && java.awt.SystemTray.isSupported()) {
            Tray(
                state = trayState,
                icon = AppIcon.painter() ?: androidx.compose.ui.graphics.painter.ColorPainter(
                    androidx.compose.ui.graphics.Color(0xFF7C5CFF)
                ),
                tooltip = net.xinkong.furagent.shared.i18n.Localization.t("ui.furagent_is_running_in_the_background"),
                onAction = {
                    hiddenToTray = false
                    MainWindowHolder.activate()
                },
                // 右键菜单只用 ASCII：AWT 托盘菜单在 Windows 上不跟随 JVM 字体，
                // 中文会变方块（历史问题）；英文标签能稳定渲染，且语义一目了然。
                menu = {
                    Item("Show FurAgent") {
                        hiddenToTray = false
                        MainWindowHolder.activate()
                    }
                    Item("Quit FurAgent") { shutdownAndExit() }
                },
            )
        }

        // 独立的置顶悬浮窗，显示 AI 运行状态
        FloatingStatusWindow(
            visible = settings.floatingWindowEnabled,
            themeMode = settings.themeMode,
            onOpenMainWindow = {
                hiddenToTray = false
                MainWindowHolder.activate()
            },
        )
    }
}

@Composable
fun App(settings: DesktopSettings, onSettingsChange: (DesktopSettings) -> Unit) {
    // UI 心跳：每帧给看门狗报一次。UI 线程被阻塞时帧循环停摆，心跳就断，
    // 看门狗 5 秒后自动 dump 全线程栈。开销只有一次 volatile 写。
    LaunchedEffect(Unit) {
        while (true) {
            UiWatchdog.beat()
            withFrameNanos { }
        }
    }

    var messages by remember { mutableStateOf<List<ChatMessage>>(emptyList()) }
    var currentSessionId by remember { mutableStateOf<String?>(null) }
    var sessionCreatedAt by remember { mutableStateOf(0L) }
    var sessionList by remember { mutableStateOf<List<SessionMeta>>(emptyList()) }
    // 多会话并发 运行状态按会话隔离，切会话不互相干扰。
    // runningSessions：哪些会话正在跑；sessionThinking/sessionStreaming：各会话的中间态。
    var runningSessions by remember { mutableStateOf<Set<String>>(emptySet()) }
    var sessionThinking by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // 错误状态 API 错误（如「HTTP 429 · 用量配额已用尽」），渲染成状态小气泡。
    // 与 sessionThinking 分开：thinking 在任务结束时清空，error 保留到下次发消息。
    var sessionError by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var sessionReasoning by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var sessionStreaming by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // 多会话并发 运行中会话的最新消息列表（供悬浮窗显示非当前会话的工具名/进度）。
    var sessionMessages by remember { mutableStateOf<Map<String, List<ChatMessage>>>(emptyMap()) }
    var inputText by remember { mutableStateOf("") }
    // 生成中排队的用户输入：按会话存已格式化的正文与图片，当前回复生成完再逐条执行。
    // 用户在 AI 回复途中补充的话不再被丢弃，且能改变后续生成方向。
    data class QueuedInput(val content: String, val imagePaths: List<String>)
    var queuedInputs by remember { mutableStateOf<Map<String, List<QueuedInput>>>(emptyMap()) }

    // 检查更新结果。 = 还没查完 / 查失败，此时不显示红点也不改按钮文案。
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }

    // 启动时静默检查更新：UpdateChecker 内部切 Dispatchers.IO，
    // 这里直接 launch 不会阻塞 UI 线程。失败静默忽略。
    LaunchedEffect(Unit) {
        val ver = DesktopVersion.current()
        if (ver.isNotBlank()) {
            UpdateChecker.check(ver, UpdateChecker.Platform.DESKTOP).onSuccess { updateInfo = it }
        }
    }

    // 会话隔离 输入框草稿按会话保存：切走存盘、切回恢复、输入后防抖落盘。
    // 监听 currentSessionId 而非逐个改切换入口，新增入口也不会漏。
    // 从 Preferences 改为文件存储：Preferences 单值有 8KB 上限，
    // 超长草稿 put 会抛异常或静默失败，且 Windows 走注册表不稳。
    val draftDir = remember { DesktopPaths.draftsDir() }
    fun draftFile(id: String) = File(draftDir, "$id.txt")
    fun readDraft(id: String): String = try {
        val f = draftFile(id)
        if (f.exists()) f.readText(Charsets.UTF_8) else ""
    } catch (_: Throwable) { "" }
    fun writeDraft(id: String, text: String) {
        try {
            val f = draftFile(id)
            if (text.isEmpty()) {
                if (f.exists()) f.delete()
            } else {
                // 原子写：先写临时文件再 rename，防止崩溃留下半截草稿
                val tmp = File(draftDir, "$id.tmp")
                tmp.writeText(text, Charsets.UTF_8)
                if (f.exists()) f.delete()
                if (!tmp.renameTo(f)) {
                    f.writeText(text, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        } catch (_: Throwable) { }
    }
    // 草稿归属者：知道当前 inputText 属于哪个会话
    var draftOwner by remember { mutableStateOf(currentSessionId) }
    LaunchedEffect(currentSessionId) {
        val prev = draftOwner
        if (prev == currentSessionId) return@LaunchedEffect
        // 切会话时把上一个会话的草稿落盘，同样不能在 UI 线程做同步 IO
        if (prev != null) {
            val text = inputText
            withContext(Dispatchers.IO) {
                writeDraft(prev, text)
            }
        }
        draftOwner = currentSessionId
        // readDraft 也是同步文件 IO，同样切到 IO 线程
        inputText = currentSessionId?.let { sid ->
            withContext(Dispatchers.IO) { readDraft(sid) }
        } ?: ""
    }
    LaunchedEffect(inputText, currentSessionId) {
        delay(400.milliseconds)
        // 只写回「自己的」会话：切换瞬间 inputText 可能还是旧的，
        // 不加这个判断会把 A 的草稿写进 B
        if (draftOwner == currentSessionId) {
            // 必须切到 IO 线程：writeDraft 是同步文件 IO（写临时文件 + rename），
            // 跑在 Compose 的 main 调度器上会直接阻塞 UI 线程。
            // 打字时每 400ms 触发一次，磁盘慢或杀软扫描时就会卡顿甚至卡死。
            val sid = currentSessionId
            val text = inputText
            if (sid != null) {
                withContext(Dispatchers.IO) {
                    writeDraft(sid, text)
                }
            }
        }
    }

    // 把"当前显示会话"同步给 UI 层 shim（HistoryPage 等页面使用）。
    // 主 Agent 的工具归属已改用协程上下文（SessionIdElement），不再依赖此字段。
    LaunchedEffect(currentSessionId) {
        DesktopTools.CurrentTaskSession.id =
            currentSessionId ?: ""
    }

    var currentPage by remember { mutableStateOf(AppPage.CHAT) }
    var sidebarExpanded by remember { mutableStateOf(true) }

    // 首次运行引导：只弹一次。看过一次后 ~/.furagent/config/onboarding.json 里
    // guideDone=true，之后永远不再弹（TOAI §22.4）。
    var showOnboardingGuide by remember {
        mutableStateOf(!OnboardingStore.isGuideDone())
    }

    var pendingImportFile by remember { mutableStateOf<File?>(null) }
    var pendingOverwriteFile by remember { mutableStateOf<File?>(null) }
    var pendingDeleteSessionId by remember { mutableStateOf<String?>(null) }
    var pendingBatchDeleteIds by remember { mutableStateOf<List<String>>(emptyList()) }
    // ---- 分组作用域状态 ----
    var groupList by remember { mutableStateOf<List<net.xinkong.furagent.shared.data.ConversationGroup>>(emptyList()) }
    var pendingDeleteGroup by remember { mutableStateOf<net.xinkong.furagent.shared.data.ConversationGroup?>(null) }
    var knowledgeGroup by remember { mutableStateOf<net.xinkong.furagent.shared.data.ConversationGroup?>(null) }
    var memoryGroup by remember { mutableStateOf<net.xinkong.furagent.shared.data.ConversationGroup?>(null) }
    // 体验优化 清空全部会话的二次确认
    var pendingClearAllSessions by remember { mutableStateOf(false) }
    var editingMessageId by remember { mutableStateOf<String?>(null) }

    // 导出走直接落盘 + Toast，不再弹「是否包含工具消息」对话框。
    fun exportSessionDirect(id: String, includeTools: Boolean) {
        val session = DesktopSessionStore.load(id)
        if (session == null) {
            ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_no_longer_exists"))
            return
        }
        val file = DesktopSessionStore.exportMarkdown(session, hideToolMessages = !includeTools)
        if (file != null) {
            ToastBus.info(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.exported_to", file.absolutePath),
                actionLabel = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_folder")
            ) { openPathInSystem(file.parent) }
        } else {
            ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_failed"))
        }
    }

    var showSearch by remember { mutableStateOf(false) }
    var scrollToMessageId by remember { mutableStateOf<String?>(null) }

    // 多会话并发 每个会话一个 Job / token，互不干扰。
    var sessionJobs by remember { mutableStateOf<Map<String, Job>>(emptyMap()) }
    var sessionTokens by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }

    // 竞态A防护：send() 在 UI 线程同步递增 sendEpoch；stopSession 把当前 epoch 记为已取消。
    // 用户"发一句话→AI还没说话（send 的 launch 还在压缩图片/写盘，job 尚未创建）→取消"时，
    // 旧实现的 stopSession 找不到 job（cancel 空操作），随后 launch 才 runAgent → AI 照跑。
    // 现在 launch 在 runAgent 前比对 epoch：被取消的 epoch 直接跳过启动。
    // 用 ConcurrentHashMap 而非 Compose State：这些只做读写判定、不参与 UI 重组，
    // 且 stopSession 可能从后台线程（AgentControlBus / 悬浮窗）调用。
    val sendEpochs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val cancelledSendEpochs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    val scope = rememberCoroutineScope()

    // 当前会话的派生状态（UI 用）
    val isLoading = currentSessionId != null && currentSessionId in runningSessions
    val thinking = currentSessionId?.let { sessionThinking[it] } ?: ""
    val reasoning = currentSessionId?.let { sessionReasoning[it] } ?: ""
    val streamingText = currentSessionId?.let { sessionStreaming[it] } ?: ""
    // 错误状态 API 错误（如「HTTP 429 · 用量配额已用尽」）
    val errorText = currentSessionId?.let { sessionError[it] } ?: ""

    // 局部函数：先定义，后使用

    /** 停掉指定会话的 Agent 任务。 */
    fun stopSession(sessionId: String) {
        // cancel 之前把已产生的完整历史落盘。
        // 关键：sessionMessages 在 onUpdate 里持续更新，含所有工具调用/结果。
        // 旧实现只在 streaming 非空时落盘——用户正在跑工具时点停止（此时还没输出文本），
        // 工具过程既不落盘又被下面 sessionMessages-sid 清掉 → 聊天记录里什么都看不到。
        // 现在无条件落盘完整历史，让用户能看到停止前做到了哪一步。
        val streaming = sessionStreaming[sessionId] ?: ""
        val base = sessionMessages[sessionId] ?: messages
        val withStreaming = if (streaming.isNotBlank()) {
            base + ChatMessage(
                role = "assistant",
                content = streaming,
                type = "text",
                interrupted = true
            )
        } else base
        sessionMessages = sessionMessages + (sessionId to withStreaming)
        if (currentSessionId == sessionId) messages = withStreaming
        val createdAt = if (sessionId == currentSessionId) sessionCreatedAt
            else DesktopSessionStore.load(sessionId)?.createdAt ?: System.currentTimeMillis()
        // persist 定义在 stopSession 之后，局部函数不能前向引用，
        // 这里直接调 DesktopSessionStore.save（标题/父会话保护逻辑与 persist 保持一致）。
        try {
            val existing = if (sessionId.startsWith("sub_")) DesktopSessionStore.load(sessionId) else null
            val title = when {
                existing?.title?.startsWith("↳") == true -> existing.title
                sessionId.startsWith("sub_") -> "↳ " + DesktopSessionStore.generateTitle(withStreaming)
                else -> DesktopSessionStore.generateTitle(withStreaming)
            }
            DesktopSessionStore.save(
                Session(
                    id = sessionId,
                    title = title,
                    createdAt = createdAt,
                    updatedAt = System.currentTimeMillis(),
                    messages = withStreaming,
                    parentId = existing?.parentId
                )
            )
        } catch (_: Throwable) { }

        // 竞态A：把该会话当前 send epoch 标记为已取消。
        // 这样即使 send 的 launch 还在异步压缩图片/写盘、job 尚未创建，
        // 它随后 runAgent 前也会发现自己这代已被取消而跳过启动。
        cancelledSendEpochs[sessionId] = sendEpochs[sessionId] ?: 0L
        // 递增该会话的 token，让旧任务的 isCurrent() 变 false
        sessionTokens = sessionTokens + (sessionId to ((sessionTokens[sessionId] ?: 0L) + 1))
        sessionJobs[sessionId]?.cancel()
        sessionJobs = sessionJobs - sessionId
        // 级联取消该会话派生的所有子代理：它们跑在独立 subSessionScope，
        // 光 cancel 主 job 杀不到，用户点停止后它们仍在后台跑、还注入"完成"通知唤醒主对话。
        try { DesktopTools.cancelSubSessionsByParent(sessionId) } catch (_: Throwable) { }
        // 清空该会话的排队消息：用户既然点了停止，就不该在停止/切会话后
        // 又被 finally 或下次 send 乱序补发出去。
        scope.launch(Dispatchers.Main.immediate) {
            queuedInputs = queuedInputs.filterKeys { it != sessionId }
        }
        // 杀掉正在跑的工具进程（execute_command / python 等）。
        // 光 cancel 协程只能停住“下一轮”，正在阻塞执行的子进程不会自己退出，
        // 必须主动触发 TaskRuntime 的取消回调（内部会 destroyForcibly + taskkill）。
        //
        // 按会话精确取消：只杀属于本会话的正在运行工具，
        // 不再误杀其他并发会话正在跑的工具。
        try {
            TaskRuntime.cancelBySession(sessionId)
        } catch (_: Throwable) { }
        runningSessions = runningSessions - sessionId
        sessionThinking = sessionThinking - sessionId
        sessionReasoning = sessionReasoning - sessionId
        sessionStreaming = sessionStreaming - sessionId
        sessionMessages = sessionMessages - sessionId
        if (currentSessionId == sessionId) {
            try { DesktopSpeechHelper.stop() } catch (_: Throwable) { }
        }
    }

    /** 停掉当前会话的 Agent 任务（UI 的“停止”按钮）。 */
    fun stopAgent() {
        currentSessionId?.let { stopSession(it) }
    }

    fun persist(
        sessionId: String? = currentSessionId,
        history: List<ChatMessage> = messages,
        createdAt: Long = sessionCreatedAt,
        refreshList: Boolean = true
    ) {
        val id = sessionId ?: return
        // 空会话守卫：删光消息后 history 可能为空，继续 save 会造出空壳污染历史。
        val existing = DesktopSessionStore.load(id)
        if (!net.xinkong.furagent.shared.util.SessionHygiene.shouldPersist(history.size)) {
            if (existing != null) {
                DesktopSessionStore.delete(id)
                sessionList = sessionList.filterNot { it.id == id }
            }
            return
        }
        // 子会话标题保护 子会话标题带「↳ 」前缀，是子代理列表的识别依据。
        // 以前这里无条件 generateTitle，一 persist 就把前缀抹掉，
        // 子会话于是出现在主会话侧栏、又不在子代理列表里（看起来就像
        // “子代理把原会话覆盖了”，而且再也找不到回去的入口）。
        // 现在：子会话（id 以 sub_ 开头）保留原标题。
        // load 不限于子会话：主会话也可能被用户手动重命名过。
        // titleLocked=true 表示用户手动设置过标题，persist 时保留，不覆盖。
        val title = when {
            existing?.titleLocked == true -> existing.title
            existing?.title?.startsWith("↳") == true -> existing.title
            id.startsWith("sub_") -> "↳ " + DesktopSessionStore.generateTitle(history)
            else -> DesktopSessionStore.generateTitle(history)
        }
        DesktopSessionStore.save(
            Session(
                id = id,
                title = title,
                createdAt = createdAt,
                updatedAt = System.currentTimeMillis(),
                messages = history,
                parentId = existing?.parentId,
                titleLocked = existing?.titleLocked
            )
        )
        if (refreshList) {
            sessionList = DesktopSessionStore.listHistory()
        }
    }

    fun startNewSession(groupId: String = "") {
        val s = DesktopSessionStore.newSession()
        if (groupId.isNotBlank()) DesktopSessionStore.setGroup(s.id, groupId)
        DesktopConfirmation.clearSession()
        currentSessionId = s.id
        sessionCreatedAt = s.createdAt
        messages = emptyList()
        sessionList = DesktopSessionStore.listHistory()
        net.xinkong.furagent.shared.ContextUsageStore.resetForSession(s.id)
        net.xinkong.furagent.shared.ContextTraceStore.resetForSession(s.id)
    }

    fun switchSession(id: String) {
        val s = DesktopSessionStore.load(id) ?: return
        DesktopConfirmation.clearSession()
        currentSessionId = s.id
        sessionCreatedAt = s.createdAt
        messages = s.messages
        // P2 #3：切会话立即切到该会话自己的用量快照（无则清零），不让旧会话数字残留。
        net.xinkong.furagent.shared.ContextUsageStore.resetForSession(s.id)
        net.xinkong.furagent.shared.ContextTraceStore.resetForSession(s.id)
    }

    fun duplicateSession(id: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                DesktopSessionStore.duplicate(id)
            }
            if (result != null) {
                sessionList = DesktopSessionStore.listHistory()
                ToastBus.info("已复制会话「${result.title}」")
            } else {
                ToastBus.error("复制失败：会话不存在")
            }
        }
    }

    fun pickAndImportSingleSession() {
        // 改用原生文件对话框
        val f = NativeFilePicker.pickFile(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_conversation_to_import_json_markdown"),
            extensions = listOf("json", "md")
        ) ?: return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                DesktopSessionStore.importSingleSession(f)
            }
            if (result.success) {
                sessionList = DesktopSessionStore.listHistory()
                result.sessionId?.let { switchSession(it) }
                currentPage = AppPage.CHAT
                ToastBus.info("已导入「${result.sessionTitle}」（${result.messageCount} 条消息）")
            } else {
                ToastBus.error("导入失败：${result.error ?: "未知错误"}")
            }
        }
    }

    // 立即压缩执行器：压缩只产出「请求视图摘要」写入上下文追踪，
    // UI 聊天记录一条不动、也不插入任何摘要卡；进度和结果都用灰色胶囊表达。
    // 放在这里（persist 之后）是因为 Kotlin 局部函数不能前向引用。
    DisposableEffect(Unit) {
        net.xinkong.furagent.shared.ContextUsageStore.registerCompactExecutor {
            val sid = currentSessionId ?: return@registerCompactExecutor false
            val hist = sessionMessages[sid] ?: messages
            // 必须现场重新加载：DisposableEffect(Unit) 的闭包捕获的是首次组合时的
            // settings 快照，用户后来重填的 API Key 不会反映进去（磁盘对、内存旧）。
            // 现场 load 还能覆盖 MCP / 外部工具改设置的路径，不依赖 UI 重组。
            val liveSettings = DesktopSettings.load()
            val outcome = DesktopAgent.compactNow(liveSettings, hist, sid)
            val result = outcome.result
            // 成功与失败都用 system_note 常驻聊天记录；失败按真实原因写，不再一律说"内容不足"。
            val note = if (result != null) {
                net.xinkong.furagent.shared.i18n.Localization.t(
                    "ui.compaction_done", result.savedChars
                )
            } else {
                val key = when (outcome.failure) {
                    net.xinkong.furagent.shared.util.ManualCompactFailure.NO_PROFILE,
                    net.xinkong.furagent.shared.util.ManualCompactFailure.NO_KEY -> "ui.compact_no_key"
                    net.xinkong.furagent.shared.util.ManualCompactFailure.LLM_FAILED ->
                        if (outcome.detail.isNullOrBlank()) "ui.compact_failed" else "ui.compact_failed_detail"
                    else -> "ui.compact_too_short"
                }
                if (key == "ui.compact_failed_detail") {
                    net.xinkong.furagent.shared.i18n.Localization.t(key, outcome.detail.orEmpty())
                } else {
                    net.xinkong.furagent.shared.i18n.Localization.t(key)
                }
            }
            if (currentSessionId == sid) {
                withContext(Dispatchers.Main) {
                    val base = sessionMessages[sid] ?: hist
                    val last = base.lastOrNull()
                    // 连续失败只保留一条：文案相同就替换时间，避免刷屏；note 永久保留。
                    val withNote = if (last?.type == "system_note" && last.content == note) {
                        base
                    } else {
                        base + ChatMessage(
                            role = "system",
                            type = "system_note",
                            content = note,
                            timestamp = System.currentTimeMillis()
                        )
                    }
                    sessionMessages = sessionMessages + (sid to withNote)
                    messages = withNote
                    persist(sid, withNote, sessionCreatedAt)
                }
            }
            result != null
        }
        onDispose {}
    }

    fun runAgent(history: List<ChatMessage>, continuationPrefix: String = "") {
        val profile = settings.currentProfile()
        if (profile == null || profile.apiKey.isBlank()) {
            currentPage = AppPage.SETTINGS
            return
        }

        try { DesktopSpeechHelper.stop() } catch (_: Throwable) { }

        val taskSessionId = currentSessionId ?: return
        val taskCreatedAt = sessionCreatedAt

        val myToken = (sessionTokens[taskSessionId] ?: 0L) + 1
        sessionTokens = sessionTokens + (taskSessionId to myToken)

        runningSessions = runningSessions + taskSessionId
        sessionThinking = sessionThinking + (taskSessionId to "")
        sessionReasoning = sessionReasoning + (taskSessionId to "")
        sessionStreaming = sessionStreaming + (taskSessionId to "")
        // 错误消失 新一轮任务一开始，把上一次的 API 错误清掉。
        // 之前只在重试按钮里清，所以切了模型、发了新消息，
        // 那个 HTTP 429 气泡还挂在底下不动。
        sessionError = sessionError + (taskSessionId to "")
        sessionMessages = sessionMessages + (taskSessionId to history)

        val job = scope.launch {
            fun isCurrent() = sessionTokens[taskSessionId] == myToken
            // 流式输出缓冲：每 chunk 直接写 state 会让主窗口每 chunk 全量重组，
            // 合并到 32ms 间隔再由 flusher 协程刷出
            val streamBuf = java.util.concurrent.ConcurrentLinkedQueue<String>()
            // reasoning 也走队列节流，否则每 chunk 都触发全局重组
            val reasoningBuf = java.util.concurrent.ConcurrentLinkedQueue<String>()
            var thinkingLastFlush = 0L
            fun drainStream() {
                if (streamBuf.isEmpty()) return
                val sb = StringBuilder()
                while (true) {
                    val c = streamBuf.poll() ?: break
                    sb.append(c)
                }
                sessionStreaming = sessionStreaming +
                    (taskSessionId to ((sessionStreaming[taskSessionId] ?: "") + sb))
            }
            fun drainReasoning() {
                if (reasoningBuf.isEmpty()) return
                val sb = StringBuilder()
                while (true) {
                    val c = reasoningBuf.poll() ?: break
                    sb.append(c)
                }
                sessionReasoning = sessionReasoning +
                    (taskSessionId to ((sessionReasoning[taskSessionId] ?: "") + sb))
            }
            val flusher = launch {
                while (isActive) { delay(32.milliseconds); drainStream(); drainReasoning() }
            }
            try {
                // 不再写全局：sessionId 通过协程上下文传递，
                // runTurn 内部 withContext(SessionIdElement(taskSessionId))
                val result = DesktopAgent.runTurn(
                    settings = settings,
                    history = history,
                    sessionId = taskSessionId,
                    continuationPrefix = continuationPrefix,
                    onUpdate = { newList ->
                        if (!isCurrent()) return@runTurn
                        // 只更新内存状态，不在每次消息变化时写盘（persist 移到 onStreamCommit/finally）
                        sessionMessages = sessionMessages + (taskSessionId to newList)
                        if (currentSessionId == taskSessionId) {
                            messages = newList
                        }
                    },
                    onThinking = { t ->
                        if (!isCurrent()) return@runTurn
                        // 全量替换语义，32ms 窗口内只保留最后一帧，减少主窗口重组
                        val now = System.currentTimeMillis()
                        if (now - thinkingLastFlush >= 32) {
                            thinkingLastFlush = now
                            sessionThinking = sessionThinking + (taskSessionId to t)
                        }
                    },
                    onError = { err ->
                        if (!isCurrent()) return@runTurn
                        // 错误走独立状态：不进消息列表（不占 AI 聊天气泡）
                        // 半句话不能丢：存成 interrupted 消息，供「从这里继续」使用。
                        val partial = sessionStreaming[taskSessionId].orEmpty().trimEnd()
                        if (partial.isNotBlank()) {
                            val cur = sessionMessages[taskSessionId].orEmpty()
                            val last = cur.lastOrNull()
                            if (last == null || last.content != partial) {
                                val withPartial = cur + ChatMessage(
                                    role = "assistant", content = partial, type = "text", interrupted = true
                                )
                                sessionMessages = sessionMessages + (taskSessionId to withPartial)
                                if (currentSessionId == taskSessionId) messages = withPartial
                            }
                        }
                        sessionError = sessionError + (taskSessionId to err)
                    },
                    onReasoning = { r ->
                        if (!isCurrent()) return@runTurn
                        reasoningBuf.add(r)
                    },
                    onStream = { chunk ->
                        if (!isCurrent()) return@runTurn
                        streamBuf.add(chunk)
                    },
                    onStreamCommit = {
                        if (!isCurrent()) return@runTurn
                        drainStream()
                        drainReasoning()
                        // 每次助手消息落盘时持久化一次（比 onUpdate 每次工具返回都写盘省 I/O）
                        // refreshList=false：agent 运行期间会话列表不变，省掉磁盘读取
                        // 多会话并发时，用本会话的历史，不用当前显示的 messages；
                        // 否则用户切到 B 会话时，A 的流式内容会写进 B 的会话文件
                        persist(
                            taskSessionId,
                            sessionMessages[taskSessionId] ?: history,
                            taskCreatedAt,
                            refreshList = false
                        )
                        sessionStreaming = sessionStreaming + (taskSessionId to "")
                        sessionReasoning = sessionReasoning + (taskSessionId to "")
                    },
                    // 会话专用提示词：每轮发送前实时读盘，编辑后下一轮即生效
                    sessionPrompt = DesktopSessionStore.load(taskSessionId)?.systemPrompt ?: "",
                    sampling = DesktopSessionStore.load(taskSessionId)?.sampling,
                    // 会话级能力开关：同样每轮实时读盘，在「会话设置」里改完下一轮就生效。
                    // 三态：null 或 false 都视为允许（默认全开），只有 true 才关闭。
                    allowTools = DesktopSessionStore.load(taskSessionId)?.toolsDisabled != true,
                    allowMemory = DesktopSessionStore.load(taskSessionId)?.memoryDisabled != true,
                    // 排队消息：在工具循环之间注入，让用户在 AI 回答期间补发的消息
                    // 在“这一轮回答完成后”立即被 AI 看到，不必等整个任务结束。
                    takeQueuedUserMessage = {
                        val q = withContext(Dispatchers.Main.immediate) {
                            val first = queuedInputs[taskSessionId]?.firstOrNull()
                            if (first != null) {
                                queuedInputs = queuedInputs +
                                    (taskSessionId to queuedInputs[taskSessionId]!!.drop(1))
                            }
                            first
                        }
                        q?.let { it.content to it.imagePaths }
                    }
                )
                if (isCurrent()) {
                    persist(taskSessionId, result, taskCreatedAt)
                    AgentEventBus.publish(AgentCompletionEvent.make(
                        sessionId = taskSessionId,
                        turnId = myToken.toString(),
                        status = AgentCompletionEvent.STATUS_SUCCESS,
                        finalText = result.lastOrNull { it.role == "assistant" && it.type == "text" }?.content.orEmpty(),
                        toolCount = result.count { it.type == "tool_call" },
                        startedAt = sessionCreatedAt,
                        platform = "desktop"
                    ))
                    sessionMessages = sessionMessages + (taskSessionId to result)
                    if (currentSessionId == taskSessionId) {
                        messages = result
                    }
                    // 最终结果弹窗：只取最后一条 assistant 文本，工作过程不弹。
                    if (settings.notifyFinalReply && currentSessionId == taskSessionId) {
                        val lastReply = result.lastOrNull {
                            it.role == "assistant" && it.type == "text"
                        }?.content.orEmpty()
                        if (lastReply.isNotBlank()) {
                            DesktopNotifier.notify("AI 已回复", lastReply.take(200))
                        }
                    }
                    if (settings.autoSpeak && currentSessionId == taskSessionId) {
                        val last = result.lastOrNull {
                            it.role == "assistant" && it.type == "text"
                        }
                        if (last != null && last.content.isNotBlank()) {
                            val clean = cleanForSpeech(last.content)
                            if (clean.isNotBlank()) {
                                try {
                                    DesktopSpeechHelper.speakSmart(clean)
                                } catch (e: Exception) {
                                    DesktopLogger.warn("Agent", "TTS 启动失败：${e.message}")
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                // Throwable 而非 Exception：NoClassDefFoundError 等 Error 也要兜住，
                // 否则会穿出协程直达 EDT 弹原生 Error 框并打崩进程
                DesktopLogger.error(
                    "Agent",
                    "runAgent 任务异常：${e.describe}\n" +
                            e.stackTrace.take(5).joinToString("\n") { "  at $it" }
                )
                // 异常退出时也要保存已产生的消息；
                // 非用户主动停止的异常写一条系统提示进会话，避免对话"无声死亡"只留日志
                if (isCurrent()) {
                    val cancelled = e is CancellationException
                    AgentEventBus.publish(AgentCompletionEvent.make(
                        sessionId = taskSessionId,
                        turnId = myToken.toString(),
                        status = if (cancelled) AgentCompletionEvent.STATUS_CANCELLED else AgentCompletionEvent.STATUS_FAILED,
                        finalText = "",
                        error = e.describe,
                        toolCount = (sessionMessages[taskSessionId] ?: history).count { it.type == "tool_call" },
                        startedAt = sessionCreatedAt,
                        platform = "desktop"
                    ))
                    // 用本会话的历史，不动当前显示的 messages
                    val base = sessionMessages[taskSessionId] ?: history
                    val newList = if (e !is CancellationException) {
                        base + ChatMessage(
                            role = "system",
                            type = "system_note",
                            content = "本轮执行异常已中断：${e.describe}",
                            timestamp = System.currentTimeMillis()
                        )
                    } else base
                    // 异常可能发生在 tool_call 已推给 UI 之后、tool_result 尚未生成时。
                    // 给这些未配对的 call 补一条失败结果，工作过程不再一直转圈。
                    val newListClosed = closePendingToolCalls(newList)
                    sessionMessages = sessionMessages + (taskSessionId to newListClosed)
                    if (currentSessionId == taskSessionId) messages = newListClosed
                    persist(taskSessionId, newListClosed, taskCreatedAt, refreshList = false)
                }
            } finally {
                flusher.cancel()
                drainStream()
                drainReasoning()
                // 用本会话的历史落盘
                if (isCurrent()) {
                    val hist = sessionMessages[taskSessionId] ?: history
                    persist(taskSessionId, hist, taskCreatedAt, refreshList = false)
                    runningSessions = runningSessions - taskSessionId
                    sessionStreaming = sessionStreaming - taskSessionId
                    sessionThinking = sessionThinking - taskSessionId
                    sessionReasoning = sessionReasoning - taskSessionId
                    sessionMessages = sessionMessages - taskSessionId
                    // 注意 sessionError 不在这里清：错误要保留到用户下次发消息，
                    // 否则一闪而过看不到。下次发消息时在启动处清空。
                    // 本轮已完成：消费队首，把用户中途补充的消息作为下一轮输入。
                    val q = queuedInputs[taskSessionId]?.firstOrNull()
                    if (q != null) {
                        queuedInputs = queuedInputs + (taskSessionId to queuedInputs[taskSessionId]!!.drop(1))
                        val nextUser = ChatMessage(role = "user", content = q.content, imagePaths = q.imagePaths)
                        val nextHistory = hist + nextUser
                        messages = nextHistory
                        persist(taskSessionId, nextHistory, taskCreatedAt, refreshList = false)
                        ToastBus.info("正在发送队列中的消息")
                        runAgent(nextHistory)
                    }
                }
                // G6 竞态：只移除"自己"这个 job。用户点停止后立刻发新消息会创建
                // 新 job，旧 job 的 finally 延迟执行若无条件删 sessionJobs[sid]，
                // 会把新 job 一起删掉 → 新任务再也无法被停止。
                if (sessionJobs[taskSessionId] === coroutineContext[Job]) {
                    sessionJobs = sessionJobs - taskSessionId
                }
            }
        }
        sessionJobs = sessionJobs + (taskSessionId to job)
    }

    /** 从被中断的半句话继续：摘掉中断消息，把正文作为 prefill 注入模型。 */
    fun continueFrom(message: ChatMessage) {
        val target = net.xinkong.furagent.shared.data.MessageContinuation
            .findTarget(listOf(message)) ?: return
        val sid = currentSessionId ?: return
        if (sid in runningSessions) return
        val base = sessionMessages[sid] ?: messages
        val idx = base.indexOfLast { it.id == message.id }
        if (idx < 0) return
        // 用共享函数摘目标本体：尾部 system_note 是永久历史，不再随截断一起丢掉。
        val truncated = net.xinkong.furagent.shared.data.MessageContinuation
            .historyForContinuation(base, target)
        sessionMessages = sessionMessages + (sid to truncated)
        messages = truncated
        persist()
        runAgent(truncated, continuationPrefix = target.prefix)
    }

    fun send(attachments: List<PendingAttachment>, overrideText: String? = null) {
        val text = (overrideText ?: inputText).trim()
        if (text.isBlank() && attachments.isEmpty()) return
        // 子代理只读 子会话是 AI 派发的任务上下文，用户不能直接发消息，
        // 否则会污染子代理上下文。AI 追问走 run_sub_session 的 session_id 参数。
        if (currentSessionId?.startsWith("sub_") == true) {
            ToastBus.info("子代理会话只读，不能直接发消息")
            return
        }
        val profile = settings.currentProfile()
        if (profile == null || profile.apiKey.isBlank()) {
            currentPage = AppPage.SETTINGS
            return
        }
        val sid = currentSessionId
        // 竞态A：在 UI 线程同步登记本次发送的 epoch（早于下面的 scope.launch）。
        if (sid != null && sid !in runningSessions) {
            val ep = (sendEpochs[sid] ?: 0L) + 1
            sendEpochs[sid] = ep
        }

        // 生成中：不打断当前回复，把这条消息格式化后排进队列，等本轮结束再发。
        if (sid != null && sid in runningSessions) {
            scope.launch {
                val finalImages = withContext(Dispatchers.IO) {
                    if (!settings.imageCompress) attachments.filter { it.isImage }.map { it.path }
                    else attachments.filter { it.isImage }.mapNotNull { att ->
                        val src = File(att.path)
                        if (!src.exists()) return@mapNotNull null
                        compressImage(src, settings.imageCompressQuality, settings.imageCompressMaxDim)?.absolutePath
                            ?: att.path
                    }
                }
                val nonImages = attachments.filter { !it.isImage }
                val content = buildString {
                    append(text)
                    if (nonImages.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append("【附件】\n")
                        nonImages.forEach { append("- ${it.path}\n") }
                    }
                }.trim()
                val q = QueuedInput(content, finalImages)
                val list = (queuedInputs[sid] ?: emptyList()) + q
                queuedInputs = queuedInputs + (sid to list)
                ToastBus.info("已加入队列（第 ${list.size} 条），当前回复完成后自动发送")
            }
            inputText = ""
            return
        }

        inputText = ""

        scope.launch {
            val finalImages = withContext(Dispatchers.IO) {
                if (!settings.imageCompress) attachments.filter { it.isImage }.map { it.path }
                else attachments.filter { it.isImage }.mapNotNull { att ->
                    val src = File(att.path)
                    if (!src.exists()) return@mapNotNull null
                    compressImage(src, settings.imageCompressQuality, settings.imageCompressMaxDim)?.absolutePath
                        ?: att.path
                }
            }
            val nonImages = attachments.filter { !it.isImage }
            val content = buildString {
                append(text)
                if (nonImages.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("【附件】\n")
                    nonImages.forEach { append("- ${it.path}\n") }
                }
            }.trim()

            // 竞态A：若本次发送期间用户点了停止（epoch 被作废），不启动 AI。
            // 同时把误加进 UI 的这条 user 消息撤掉，保持界面与"已取消"一致。
            val thisEpoch = sid?.let { sendEpochs[it] } ?: 0L
            if (sid != null && thisEpoch <= (cancelledSendEpochs[sid] ?: -1L)) {
                DesktopLogger.info("Agent", "[取消] 发送期间被停止，跳过启动（epoch=$thisEpoch）")
                if (currentSessionId == sid) {
                    messages = sessionMessages[sid] ?: messages
                }
                return@launch
            }

            val userMsg = ChatMessage(role = "user", content = content, imagePaths = finalImages)
            val withUser = (sessionMessages[currentSessionId] ?: messages) + userMsg
            messages = withUser
            persist()

            runAgent(withUser)
        }
    }

    fun doExportAll() {
        // 全量包 v3：包含任何数据（全部设置 + 全部配置文件 + 会话 + 记忆）。
        val f = DesktopSessionStore.exportFull()
        if (f != null) {
            // 不自动打开：给一条可点击提示，用户决定是否查看。
            ToastBus.info("已全量导出：${f.absolutePath}", actionLabel = "打开文件夹") {
                openPathInSystem(f.parent)
            }
        } else {
            ToastBus.error("导出失败")
        }
    }

    fun doImport(file: File, replaceExisting: Boolean) {
        // 识别新格式：v3 全量包走 importFull；旧 v2 包走兼容逻辑。
        val isFull = try {
            val root = org.json.JSONObject(file.readText(Charsets.UTF_8))
            net.xinkong.furagent.shared.backup.FullBackup.isFullBackup(root)
        } catch (e: Exception) { false }
        if (isFull) {
            val strategy = if (replaceExisting)
                net.xinkong.furagent.shared.backup.FullBackup.Strategy.OVERWRITE
            else net.xinkong.furagent.shared.backup.FullBackup.Strategy.MERGE
            val result = DesktopSessionStore.importFull(file, strategy)
            if (!result.ok) {
                ToastBus.error("导入失败：${result.error ?: "未知错误"}")
                return
            }
            sessionList = DesktopSessionStore.listHistory()
            if (currentSessionId == null || sessionList.none { it.id == currentSessionId }) {
                val first = sessionList.firstOrNull()
                if (first != null) switchSession(first.id) else startNewSession()
            }
            ToastBus.info("全量导入完成：${result.sessions} 会话 · ${result.memory} 记忆 · ${result.files} 配置文件${if (result.backupDir.isNotBlank()) " · 已备份原数据" else ""}")
            return
        }
        // 旧 v2 兼容路径
        val result = DesktopSessionStore.importAll(file, replaceExisting)
        if (result.sessionCount < 0) {
            ToastBus.error("导入失败：${result.error ?: "未知错误"}")
            return
        }
        sessionList = DesktopSessionStore.listHistory()
        if (currentSessionId == null || sessionList.none { it.id == currentSessionId }) {
            val first = sessionList.firstOrNull()
            if (first != null) switchSession(first.id) else startNewSession()
        }
        if (result.settingsRestored && result.restoredSettings != null) onSettingsChange(result.restoredSettings)
        ToastBus.info("导入成功：${result.sessionCount} 个会话")
    }

    fun pickAndImport() {
        // 改用原生文件对话框
        pendingImportFile = NativeFilePicker.pickFile(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.select_furagent_backup_file"),
            extensions = listOf("json")
        ) ?: return
    }

    // 副作用

    // 多会话并发 同一会话从“跑”变“不跑”时激活窗口（任务完成提醒）。
    // 记录上次的 (会话, 是否在跑)，切会话时不误触发。
    var lastRunningSession by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(currentSessionId, isLoading) {
        if (lastRunningSession == currentSessionId && !isLoading) {
            MainWindowHolder.activate()
        }
        lastRunningSession = if (isLoading) currentSessionId else null
    }

    // 多会话并发 把运行中的会话汇总上报给 AgentRuntimeState（供悬浮窗读取）。
    // 每个会话一份快照，工具名/工具数从 sessionMessages 取（运行中的会话都有缓存）。
    LaunchedEffect(runningSessions, sessionThinking, sessionStreaming, sessionMessages, currentSessionId) {
        val map = runningSessions.associateWith { sid ->
            val meta = sessionList.firstOrNull { it.id == sid }
            val msgs = sessionMessages[sid].orEmpty()
            val tool = msgs.lastOrNull { it.type == "tool_call" }
                ?.content?.substringBefore('\n')?.trim().orEmpty()
            AgentRuntimeState.SessionRuntime(
                sessionId = sid,
                title = meta?.title ?: "会话",
                thinking = sessionThinking[sid].orEmpty(),
                streamingText = sessionStreaming[sid].orEmpty(),
                currentToolName = tool,
                toolCallCount = msgs.count { it.type == "tool_call" },
            )
        }
        AgentRuntimeState.setSessions(map, currentSessionId)
    }

    LaunchedEffect(Unit) {
        AgentControlBus.commands.collect { cmd ->
            when (cmd) {
                AgentControlBus.Command.StopAgent -> {
                    stopAgent()
                }
                AgentControlBus.Command.OpenMainWindow -> {
                    MainWindowHolder.activate()
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        HotkeyBus.events.collect { action ->
            when (action) {
                HotkeyBus.Action.NEW_CHAT -> {
                    startNewSession()
                    currentPage = AppPage.CHAT
                }
                HotkeyBus.Action.SEARCH_SESSIONS -> {
                    showSearch = true
                }
                HotkeyBus.Action.CLEAR_INPUT -> {
                    inputText = ""
                }
                HotkeyBus.Action.OPEN_SETTINGS -> {
                    currentPage = AppPage.SETTINGS
                }
                HotkeyBus.Action.TOGGLE_SIDEBAR -> {
                    sidebarExpanded = !sidebarExpanded
                }
            }
        }
    }

    // 子会话完成 → 主对话注入「子代理完成」通知（结果摘要回流）
    LaunchedEffect(Unit) {
        DesktopTools.SubSessionProgress.events.collect { e ->
            // originId 为空（桥接/悬浮窗发起、母会话已关）时此前直接丢弃通知，
            // 现在回落到最近一个主会话，至少不会让子代理结果人间蒸发。
            val target = e.originId.ifBlank {
                DesktopSessionStore.list().firstOrNull { it.parentId == null }?.id ?: ""
            }
            if (target.isBlank()) return@collect
            val decisionBlock = if (e.decisionRequests.isEmpty()) "" else
                "\n\n【子代理请求决策】以下问题由后台子代理升级给你（未打扰用户），请结合上下文决定并回复用户：\n" +
                        e.decisionRequests.joinToString("\n---\n")
            val notice = ChatMessage(
                role = "system",
                content = "【子代理完成】「${e.title}」（${e.subId}）已完成，共 ${e.msgCount} 条消息。\n" +
                        "结果摘要：\n${e.summary}$decisionBlock",
                timestamp = System.currentTimeMillis()
            )
            if (currentSessionId == target) {
                messages = messages + notice
                val title = sessionList.find { it.id == target }?.title ?: "对话"
                withContext(Dispatchers.IO) {
                    DesktopSessionStore.save(
                        Session(
                            id = target,
                            title = title,
                            createdAt = sessionCreatedAt,
                            updatedAt = System.currentTimeMillis(),
                            messages = messages
                        )
                    )
                }
            } else {
                withContext(Dispatchers.IO) {
                    val s = DesktopSessionStore.load(target) ?: return@withContext
                    DesktopSessionStore.save(
                        s.copy(
                            messages = s.messages + notice,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
    }

    // 定时任务 run_agent 写回会话 → 当前会话立即显示，侧栏列表同步刷新
    LaunchedEffect(Unit) {
        TaskScheduler.agentResults.collect { e ->
            if (currentSessionId == e.sessionId) {
                messages = messages + e.message
                persist()
            }
            sessionList = DesktopSessionStore.listHistory()
        }
    }
    // MCP / 后台操作改数据 → UI 即时刷新（会话/设置；记忆等由各页订阅）
    LaunchedEffect(Unit) {
        UiRefreshBus.events.collect { ev ->
            when (ev) {
                is UiRefreshBus.RefreshEvent.Sessions -> {
                    sessionList = withContext(Dispatchers.IO) {
                        DesktopSessionStore.listHistory()
                    }
                    val sid = ev.sessionId
                    if (sid != null && sid == currentSessionId) {
                        val s = withContext(Dispatchers.IO) { DesktopSessionStore.load(sid) }
                        if (s != null) {
                            messages = s.messages
                            sessionCreatedAt = s.createdAt
                        }
                    }
                }
                UiRefreshBus.RefreshEvent.Settings -> {
                    onSettingsChange(DesktopSettingsHolder.current)
                }
                else -> Unit // Memory / Diary / Knowledge 由各自页面订阅 refreshKey
            }
        }
    }


    // 子会话卡片/列表点击 → 打开子会话；进入前记住来路，顶部「返回」可切回主会话
    SubSessionNavigator.open = { id ->
        val enteringSub = id.startsWith("sub_")
        if (enteringSub && currentSessionId?.startsWith("sub_") != true) {
            SubSessionNavigator.originId = currentSessionId
        } else if (!enteringSub && currentSessionId?.startsWith("sub_") == true) {
            SubSessionNavigator.originId = null
        }
        switchSession(id)
    }

    LaunchedEffect(Unit) {
        // 首屏三次磁盘读取全在 IO 线程完成，避免启动瞬间卡住 Compose 首帧。
        val (list, groups, first) = withContext(Dispatchers.IO) {
            // 子会话(parentId!=null)不进历史列表：它们只是 agent 进程产生的临时子会话，
            // 应通过主会话展开查看。
            val l = DesktopSessionStore.listHistory()
            Triple(
                l,
                net.xinkong.furagent.shared.data.GroupStore.readAll(DesktopPaths.dataDir()),
                l.firstOrNull()?.let { DesktopSessionStore.load(it.id) }
            )
        }
        sessionList = list
        groupList = groups
        if (first != null) {
            currentSessionId = first.id
            sessionCreatedAt = first.createdAt
            messages = first.messages
        } else startNewSession()
    }

    // UI

    var sidebarSortMode by remember { mutableIntStateOf(0) }
    val sortedSessions = remember(sessionList, sidebarSortMode) {
        val inner = when (sidebarSortMode) {
            1 -> sessionList.sortedBy { it.updatedAt }
            2 -> sessionList.sortedBy { it.title.lowercase() }
            3 -> sessionList.sortedByDescending { it.messageCount }
            else -> sessionList.sortedByDescending { it.updatedAt }
        }
        // 置顶优先，组内沿用当前排序
        inner.sortedWith(compareByDescending<net.xinkong.furagent.shared.data.SessionMeta> { it.pinned }
            .thenByDescending { it.updatedAt })
    }

    Row(Modifier.fillMaxSize()) {
        Sidebar(
            expanded = sidebarExpanded,
            currentPage = currentPage,
            sessions = sortedSessions,
            // 全量会话（含子会话）仅用于父会话展开显示子代理；历史主列表 sessions 仍是过滤后的根会话。
            allSessions = remember(sessionList, sessionCreatedAt) { DesktopSessionStore.list() },
            currentSessionId = currentSessionId,
            runningSessions = runningSessions,
            onToggleExpand = { sidebarExpanded = !sidebarExpanded },
            onNavigate = { EditorPageBus.close(); currentPage = it; knowledgeGroup = null; memoryGroup = null },
            onNewChat = { EditorPageBus.close(); startNewSession(); currentPage = AppPage.CHAT; knowledgeGroup = null; memoryGroup = null },
            onSelectSession = { EditorPageBus.close(); switchSession(it); knowledgeGroup = null; memoryGroup = null },
            onDeleteSession = { pendingDeleteSessionId = it },
            onRenameSession = { id, title ->
                DesktopSessionStore.load(id)?.let { s ->
                    DesktopSessionStore.save(
                        s.copy(title = title, titleLocked = true, updatedAt = System.currentTimeMillis())
                    )
                }
                sessionList = DesktopSessionStore.listHistory()
            },
            onExportSession = { id, includeTools -> exportSessionDirect(id, includeTools) },
            onDuplicateSession = { id -> duplicateSession(id) },
            onImportSession = { pickAndImportSingleSession() },
            onClearAllSessions = { pendingClearAllSessions = true },
            sortMode = sidebarSortMode,
            onSortModeChange = { sidebarSortMode = it },
            onTogglePin = { id, pinned ->
                net.xinkong.furagent.desktop.data.DesktopSessionStore.setPinned(id, !pinned)
                sessionList = net.xinkong.furagent.desktop.data.DesktopSessionStore.listHistory()
            },
            groups = groupList,
            onNewGroup = { name ->
                val now = System.currentTimeMillis()
                val g = net.xinkong.furagent.shared.data.ConversationGroup(
                    id = java.util.UUID.randomUUID().toString(), name = name,
                    createdAt = now, updatedAt = now
                )
                net.xinkong.furagent.shared.data.GroupStore.upsert(DesktopPaths.dataDir(), g)
                groupList = net.xinkong.furagent.shared.data.GroupStore.readAll(DesktopPaths.dataDir())
                ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.created"))
            },
            onRenameGroup = { g, name ->
                net.xinkong.furagent.shared.data.GroupStore.upsert(
                    DesktopPaths.dataDir(), g.copy(name = name, updatedAt = System.currentTimeMillis())
                )
                groupList = net.xinkong.furagent.shared.data.GroupStore.readAll(DesktopPaths.dataDir())
            },
            onDeleteGroup = { pendingDeleteGroup = it },
            onNewChatInGroup = { gid -> startNewSession(gid); currentPage = AppPage.CHAT },
            onMoveSession = { id, gid ->
                net.xinkong.furagent.desktop.data.DesktopSessionStore.setGroup(id, gid)
                sessionList = net.xinkong.furagent.desktop.data.DesktopSessionStore.listHistory()
            },
            onConfigureGroupKnowledge = { knowledgeGroup = it },
            onConfigureGroupMemory = { memoryGroup = it },
            onBatchMoveSessions = { ids, gid ->
                ids.forEach { DesktopSessionStore.setGroup(it, gid) }
                sessionList = DesktopSessionStore.listHistory()
                ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.moved", ids.size))
            },
            onBatchExportSessions = { ids ->
                var done = 0
                ids.forEach { id ->
                    val session = DesktopSessionStore.load(id)
                    if (session != null && DesktopSessionStore.exportMarkdown(session, hideToolMessages = true) != null) done++
                }
                ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.exported", done))
            },
            onBatchDeleteSessions = { ids ->
                if (ids.isNotEmpty()) pendingBatchDeleteIds = ids
            }
        )

        Box(Modifier.width(1.dp).fillMaxHeight().background(BorderColor()))

        GlassBackground {
            // P2 #1：页面级 slide+fade 统一读 Motion 时长；减弱动效开关下 0ms。
            // 从任意页面进入 KNOWLEDGE（含日记 tab）时这段页面过渡与页内 tab 淡入叠加生效。
            val reduceMotion = LocalReducedMotion.current
            val pageEnterMs = Motion.duration(Motion.SLOW_MS, reduceMotion)
            val pageFadeInMs = Motion.duration(Motion.NORMAL_MS, reduceMotion)
            val pageExitMs = Motion.duration(Motion.NORMAL_MS, reduceMotion)
            val pageFadeOutMs = Motion.duration(Motion.QUICK_MS, reduceMotion)
            // AI 结构化问答卡片内联在对话流末尾（非模态，不遮挡背后 UI）。
            val pendingAsk by DesktopAskUserBroker.pending.collectAsState()
            when {
                EditorPageBus.current != null -> EditorPageHost()
                knowledgeGroup != null || memoryGroup != null -> GroupConfigPanel(
                    group = (knowledgeGroup ?: memoryGroup)!!,
                    groups = groupList,
                    initialTab = if (knowledgeGroup != null) 0 else 1,
                    onClose = { knowledgeGroup = null; memoryGroup = null }
                )
                else -> AnimatedContent(
                targetState = currentPage,
                transitionSpec = {
                    val forward = targetState.ordinal > initialState.ordinal
                    val enter = slideInHorizontally(
                        animationSpec = tween(pageEnterMs, easing = FastOutSlowInEasing),
                        initialOffsetX = { w -> if (forward) w / 8 else -w / 8 }
                    ) + fadeIn(tween(pageFadeInMs, easing = FastOutSlowInEasing))
                    val exit = slideOutHorizontally(
                        animationSpec = tween(pageExitMs, easing = FastOutSlowInEasing),
                        targetOffsetX = { w -> if (forward) -w / 8 else w / 8 }
                    ) + fadeOut(tween(pageFadeOutMs, easing = FastOutSlowInEasing))
                    enter togetherWith exit
                },
                label = "pageTransition"
            ) { page ->
                when (page) {
                    AppPage.CHAT -> ChatPage(
                        sessionId = currentSessionId,
                        messages = messages,
                        streamingText = streamingText,
                        thinking = thinking,
                        reasoning = reasoning,
                        errorText = errorText,
                        isLoading = isLoading,
                        inputText = inputText,
                        hasApiKey = remember(settings.currentProfileId) { settings.currentProfile()?.apiKey?.isNotBlank() == true },
                        modelName = settings.currentProfile()?.name ?: "未配置模型",
                        thinkingLevel = settings.thinkingLevel,
                        supportsThinking = settings.currentProfile()?.supportsThinking ?: true,
                        chatProfiles = settings.chatProfiles().map { it.id to it.name },
                        currentProfileId = settings.currentProfileId,
                        onThinkingLevelChange = { level ->
                            onSettingsChange(settings.copy(thinkingLevel = level))
                        },
                        onSelectProfile = { id ->
                            onSettingsChange(settings.copy(currentProfileId = id))
                            // 错误消失 切了模型，上一个模型报的 HTTP 429 已经不成立，
                            // 不该继续挂在底下吓人。当前会话的错误直接清掉。
                            val sid = currentSessionId
                            if (sid != null) sessionError = sessionError + (sid to "")
                        },
                        samplingTemperature = settings.currentProfile()?.temperature ?: 0.1,
                        samplingPresence = settings.currentProfile()?.presencePenalty ?: 0.0,
                        samplingFrequency = settings.currentProfile()?.frequencyPenalty ?: 0.0,
                        scrollToMessageId = scrollToMessageId,
                        onScrollToMessageHandled = { scrollToMessageId = null },
                        onInputChange = { inputText = it },
                        onSend = { atts -> send(atts) },
                        onQueue = { atts -> send(atts) },
                        queuedCount = queuedInputs[currentSessionId]?.size ?: 0,
                        pendingUserMessages = queuedInputs[currentSessionId]?.map { it.content } ?: emptyList(),
                        onStop = { stopAgent() },
                        askHeader = pendingAsk?.header,
                        askQuestion = pendingAsk?.question,
                        askOptions = pendingAsk?.options ?: emptyList(),
                        onAskAnswer = { answer -> DesktopAskUserBroker.answer(answer) },
                        onAskSkip = { DesktopAskUserBroker.answer("用户未回答，请按你认为最合理的方式继续。") },
                        onOpenSettings = { currentPage = AppPage.SETTINGS },
                        onOpenHistory = { currentPage = AppPage.HISTORY },
                        onCopyMessage = { msg ->
                            // 复制渲染后的纯文本，不带 ** / ``` 等 Markdown 标记。
                            val ok = SafeClipboard.setText(
                                net.xinkong.furagent.shared.util.MarkdownParser.toPlainText(msg.content)
                            )
                            if (ok) ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
                            else ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("common.copy_failed"))
                        },
                        onRegenerateMessage = { msg ->
                            if (!isLoading) {
                                val idx = messages.indexOfFirst { it.id == msg.id }
                                if (idx >= 0) {
                                    val truncated = messages.take(idx)
                                    messages = truncated
                                    persist()
                                    runAgent(truncated)
                                }
                            }
                        },
                        onEditAndRegenerate = { msg ->
                            if (!isLoading) editingMessageId = msg.id
                        },
                        editingMessageId = editingMessageId,
                        onCancelEdit = { editingMessageId = null },
                        onSaveEdit = { msg, draft ->
                            if (!isLoading && draft.isNotBlank()) {
                                val idx = messages.indexOfFirst { it.id == msg.id }
                                if (idx >= 0) {
                                    val truncated = messages.take(idx) +
                                            ChatMessage(role = "user", content = draft)
                                    messages = truncated
                                    persist()
                                    editingMessageId = null
                                    runAgent(truncated)
                                }
                            }
                        },
                        onContinueMessage = { msg -> continueFrom(msg) },
                        onReExecuteTool = { msg ->
                            if (!isLoading) {
                                scope.launch {
                                    reExecuteToolCall(
                                        msg = msg,
                                        infoCallback = { text -> ToastBus.info(text) }
                                    )
                                }
                            }
                        },
                        onDeleteMessage = { msg ->
                            val idx = messages.indexOfFirst { it.id == msg.id }
                            if (idx >= 0) {
                                val before = messages
                                messages = deleteMessagePair(messages, idx)
                                persist()
                                ToastBus.undo(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_message")) {
                                    messages = before
                                    persist()
                                }
                            }
                        },
                        onRetryError = {
                            val lastUserMsg = messages.lastOrNull { it.role == "user" }?.content
                            if (!lastUserMsg.isNullOrBlank() && !isLoading) {
                                sessionError = sessionError + ((currentSessionId ?: "") to "")
                                val userMsg = ChatMessage(role = "user", content = lastUserMsg)
                                messages = messages + userMsg
                                persist()
                                runAgent(messages)
                            }
                        }
                    )
                    // B1 三合一：DIARY/KNOWLEDGE/MEMORY 三入口收敛为 KnowledgeHub 页内分段；
                    // onOpenSession 深链沿用原 MemoryPage 分支逻辑，上提到顶层不丢。
                    AppPage.DIARY, AppPage.KNOWLEDGE, AppPage.MEMORY -> KnowledgeHub(
                        initialSection = when (currentPage) {
                            AppPage.MEMORY -> net.xinkong.furagent.shared.ui.KnowledgeSection.MEMORY
                            AppPage.DIARY -> net.xinkong.furagent.shared.ui.KnowledgeSection.DIARY
                            else -> net.xinkong.furagent.shared.ui.KnowledgeSection.DOCS
                        },
                        onOpenSession = { sid ->
                            if (sessionList.any { it.id == sid }) {
                                switchSession(sid)
                                currentPage = AppPage.CHAT
                            } else {
                                ToastBus.error("该会话已不存在")
                            }
                        }
                    )
                    AppPage.HISTORY -> HistoryPage()
                    AppPage.FEATURES -> FeaturesPage(
                        disabledTools = settings.disabledTools,
                        onDisabledToolsChange = { newSet ->
                            onSettingsChange(settings.copy(disabledTools = newSet))
                        },
                        currentSessionId = currentSessionId.orEmpty(),
                        profiles = settings.profiles.map { it.id to it.name }
                    )
                    AppPage.SCHEDULES -> SchedulesPage()
                    AppPage.STATUS -> StatusPage()
                    AppPage.LOGS -> LogsPage(settings, onSettingsChange)
                    AppPage.SETTINGS -> SettingsPage(
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        onExportAll = { doExportAll() },
                        onImport = { pickAndImport() },
                        hasUpdate = updateInfo?.hasUpdate == true,
                        onCheckUpdate = {
                            scope.launch {
                                val ver = DesktopVersion.current()
                                if (ver.isBlank()) {
                                    ToastBus.error("读取版本号失败")
                                } else {
                                    UpdateChecker.check(
                                        ver,
                                        UpdateChecker.Platform.DESKTOP,
                                        force = true
                                    )
                                        .onSuccess { info ->
                                            updateInfo = info
                                            if (info.hasUpdate) {
                                                ToastBus.info("发现新版本 ${info.latestVersion}")
                                            } else {
                                                ToastBus.info("已是最新版本 ${info.currentVersion}")
                                            }
                                        }
                                        .onFailure {
                                            ToastBus.error("检查失败，请检查网络")
                                        }
                                }
                            }
                        },
                        onDownloadUpdate = {
                            val info = updateInfo
                            val url = info?.downloadUrl
                            if (url.isNullOrBlank()) {
                                // 没有对应平台的安装包附件，退回 Release 页面让用户自己选
                                ToastBus.warn("没有找到安装包，已打开更新页面")
                                openExternalUrl(UpdateChecker.RELEASES_URL)
                            } else {
                                // 存到 ~/.furagent/downloads，文件名沿用 Release 附件名
                                val dir = DesktopPaths.receivedDir()
                                val name = url.substringAfterLast('/').ifBlank {
                                    "FurAgent-${info.latestVersion}.exe"
                                }
                                val target = File(dir, name)
                                DownloadManager.download(url, target.absolutePath)
                                ToastBus.info("开始下载 $name")
                            }
                        }
                    )
                }
            }
        }
        }
    }

    if (showSearch) {
        SearchPage(
            onDismiss = { showSearch = false },
            onJumpTo = { sessionId, messageId ->
                if (sessionId != currentSessionId) {
                    switchSession(sessionId)
                }
                currentPage = AppPage.CHAT
                scrollToMessageId = messageId
            }
        )
    }

    pendingDeleteGroup?.let { g ->
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete_confirm"),
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.group.delete"), danger = true,
            onConfirm = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        // 组内会话降级为全局（不删会话），记忆/资料同步降级，避免成为不可见孤儿。
                        DesktopSessionStore.list().filter { it.groupId == g.id }.forEach { meta ->
                            DesktopSessionStore.setGroup(meta.id, net.xinkong.furagent.shared.data.ConversationGroup.GLOBAL)
                        }
                        net.xinkong.furagent.shared.data.GroupStore.dissolve(DesktopPaths.dataDir(), g.id)
                        net.xinkong.furagent.shared.data.GroupStore.remove(DesktopPaths.dataDir(), g.id)
                    }
                    groupList = net.xinkong.furagent.shared.data.GroupStore.readAll(DesktopPaths.dataDir())
                    sessionList = DesktopSessionStore.listHistory()
                    ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.group.deleted"))
                }
                pendingDeleteGroup = null
            },
            onDismiss = { pendingDeleteGroup = null }
        )
    }

    // 体验优化 清空全部会话二次确认
    if (pendingClearAllSessions) {
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_all_conversations_2"),
            message = "将删除全部 ${sessionList.size} 个会话（不可恢复），当前会话将重置为新会话。是否继续？",
            confirmText = "清空全部", danger = true,
            onConfirm = {
                pendingClearAllSessions = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        DesktopSessionStore.list().forEach { meta ->
                            DesktopSessionStore.delete(meta.id)
                        }
                        // 会话没了，摘要状态里的孤儿脏标记一起清
                        SessionSummarizer.pruneState()
                    }
                    sessionList = DesktopSessionStore.listHistory()
                    startNewSession()
                    ToastBus.info("已清空全部会话")
                }
            },
            onDismiss = { pendingClearAllSessions = false }
        )
    }

    if (pendingBatchDeleteIds.isNotEmpty()) {
        val count = pendingBatchDeleteIds.size
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.delete"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.delete_confirm", count),
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
            danger = true,
            onConfirm = {
                val ids = pendingBatchDeleteIds
                pendingBatchDeleteIds = emptyList()
                ids.forEach { id ->
                    stopSession(id)
                    DesktopSessionStore.delete(id)
                }
                SessionSummarizer.pruneState()
                sessionList = DesktopSessionStore.listHistory()
                if (currentSessionId in ids) {
                    val next = sessionList.firstOrNull()
                    if (next != null) switchSession(next.id) else startNewSession()
                }
                ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.batch.deleted", ids.size))
            },
            onDismiss = { pendingBatchDeleteIds = emptyList() }
        )
    }

    pendingDeleteSessionId?.let { id ->
        val title = sessionList.firstOrNull { it.id == id }?.title ?: "该会话"
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_conversation"),
            message = "确定删除「$title」？此操作不可恢复。",
            confirmText = "删除", danger = true,
            onConfirm = {
                // 删会话前先停掉它的 Agent 任务。
                // 之前直接 delete，正在跑的 sessionJobs[id] 不管，
                // 导致“删了会话 AI 还在继续执行工具”。
                stopSession(id)
                DesktopSessionStore.delete(id)
                // 会话删了，它的记忆摘要和摘要状态也要一起清
                SessionSummarizer.pruneState()
                sessionList = DesktopSessionStore.listHistory()
                if (id == currentSessionId) {
                    val next = sessionList.firstOrNull()
                    if (next != null) switchSession(next.id) else startNewSession()
                }
                pendingDeleteSessionId = null
            },
            onDismiss = { pendingDeleteSessionId = null }
        )
    }

    pendingImportFile?.let { file ->
        GlassDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.import_method"),
            onDismiss = { pendingImportFile = null },
            width = 400.dp,
            content = {
                Column {
                    Text("文件：${file.name}", fontSize = 12.sp, color = TextMuted())
                    Spacer(Modifier.height(8.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.merge_import_merge_by_id_never_overwrite_newer_existing_data"), fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.overwrite_import_clear_existing_conversations"), fontSize = 13.sp, color = ErrorColor())
                }
            },
            actions = {
                TextButton(onClick = { pendingImportFile = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), color = TextSecondary()) }
                TextButton(onClick = { pendingOverwriteFile = file; pendingImportFile = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.overwrite_2"), color = ErrorColor()) }
                TextButton(onClick = {
                    pendingImportFile = null
                    doImport(file, replaceExisting = false)
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.merge"), color = AccentColor(), fontWeight = FontWeight.SemiBold) }
            }
        )
    }

    pendingOverwriteFile?.let { file ->
        ConfirmDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.overwrite"),
            message = "这会清空当前所有会话，然后从 ${file.name} 导入。此操作不可恢复。",
            confirmText = "确认覆盖", danger = true,
            onConfirm = {
                pendingOverwriteFile = null
                doImport(file, replaceExisting = true)
            },
            onDismiss = { pendingOverwriteFile = null }
        )
    }

    val pendingConfirm by DesktopConfirmation.pending.collectAsState()
    var confirmRemember by remember { mutableStateOf(false) }
    LaunchedEffect(pendingConfirm) { confirmRemember = false }
    pendingConfirm?.let { p ->
        ConfirmDialog(
            title = p.title, message = p.message,
            confirmText = "允许", dismissText = "拒绝",
            extraContent = {
                if (p.rememberKey.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = confirmRemember, onCheckedChange = { confirmRemember = it })
                        Spacer(Modifier.width(4.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.do_not_remind_again_this_session"), fontSize = 12.sp, color = TextSecondary())
                    }
                }
            },
            onConfirm = { DesktopConfirmation.resolve(true, confirmRemember) },
            onDismiss = { DesktopConfirmation.resolve(false) }
        )
    }

    // 首次运行功能导览。放在最外层，盖住所有其他 UI。
    if (showOnboardingGuide) {
        OnboardingGuideDialog(
            onFinished = {
                OnboardingStore.markGuideDone()
                showOnboardingGuide = false
            }
        )
    }
}

/** Fill tool_call messages that never got a matching tool_result (e.g. a hard Error). */
private fun closePendingToolCalls(list: List<ChatMessage>): List<ChatMessage> {
    val resultIds = list.filter { it.type == "tool_result" && it.toolCallId.isNotBlank() }
        .map { it.toolCallId }.toSet()
    val pending = list.filter {
        it.type == "tool_call" && it.toolCallId.isNotBlank() && it.toolCallId !in resultIds
    }
    if (pending.isEmpty()) return list
    return list + pending.map { call ->
        ChatMessage(
            role = "tool",
            content = net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_result_interrupted"),
            type = "tool_result",
            toolCallId = call.toolCallId,
            timestamp = System.currentTimeMillis()
        )
    }
}

private suspend fun reExecuteToolCall(
    msg: ChatMessage,
    infoCallback: (String) -> Unit
) {
    val firstLine = msg.content.substringBefore('\n').trim()
    val argsPart = msg.content.substringAfter('\n', "").trim()
    if (firstLine.isBlank()) {
        infoCallback(net.xinkong.furagent.shared.i18n.Localization.t("ui.cannot_parse_tool_call"))
        return
    }

    // 与安卓端对齐 元工具不支持再次执行：
    //   - tool_search / tool_load 是分层工具系统入口，只在本轮 tools 数组里动态下发
    //   - 反查失败后 fallback 会把显示名当工具名，导致污染 loadedToolNames
    if (firstLine == "工具搜索" || firstLine == "tool_search") {
        infoCallback(net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_search_does_not_support_re_run"))
        return
    }
    if (firstLine == "加载工具" || firstLine == "tool_load") {
        infoCallback(net.xinkong.furagent.shared.i18n.Localization.t("ui.loaded_tools_do_not_support_re_run"))
        return
    }
    if (firstLine == "再执行" || firstLine == "reexecute") {
        infoCallback(net.xinkong.furagent.shared.i18n.Localization.t("ui.reexecute_is_called_automatically_by_ai_manual_re_run_from_m"))
        return
    }
    if (firstLine == "ask_user" || firstLine == "询问用户") {
        infoCallback(net.xinkong.furagent.shared.i18n.Localization.t("ui.ask_user_does_not_support_re_run"))
        return
    }

    val toolName = DesktopTools.getToolList().firstOrNull { it.displayName == firstLine }?.name
        ?: DesktopTools.getToolList().firstOrNull { it.name == firstLine }?.name
        ?: firstLine

    val args = try {
        if (argsPart.isBlank()) JSONObject() else JSONObject(argsPart)
    } catch (e: Exception) {
        infoCallback(net.xinkong.furagent.shared.i18n.Localization.t("ui.parameter_parse_failed", e.message ?: ""))
        return
    }

    val result = try {
        withContext(Dispatchers.IO) {
            DesktopTools.execute(toolName, args.toString())
        }
    } catch (e: Exception) {
        if (e is CancellationException) {
            currentCoroutineContext().ensureActive()
        }
        DesktopLogger.error("Agent", "重执行工具 $toolName 异常：${e.message}")
        infoCallback(net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_rerun_failed", e.message ?: ""))
        return
    }

    // User-triggered re-run: execute silently, without injecting a floating
    // tool_call / tool_result row into the chat. Only a transient toast reports it.
    infoCallback(if (result.success)
        net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_rerun_done", DesktopTools.displayName(toolName))
    else net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_rerun_failed", result.output.take(200)))
}



private fun compressImage(src: File, quality: Int, maxDim: Int): File? {
    return try {
        val img = ImageIO.read(src) ?: return null
        val scale = minOf(maxDim.toFloat() / img.width, maxDim.toFloat() / img.height, 1f)
        val newW = (img.width * scale).toInt().coerceAtLeast(1)
        val newH = (img.height * scale).toInt().coerceAtLeast(1)
        val buffered = java.awt.image.BufferedImage(newW, newH, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = buffered.createGraphics()
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
            java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, 0, 0, newW, newH, null)
        g.dispose()

        // 临时文件落点 统一落 ~/.furagent/temp/，与 TOAI §21.1 一致。
        // 旧实现落 src.parentFile（用户图片目录），会在用户目录里堆 cmp_*.jpg。
        // 前缀 furagent_ 在 TempCleaner 白名单里，7 天后自动清理。
        val tmpDir = DesktopPaths.tempDir()
        val dst = File(
            tmpDir,
            "furagent_cmp_${System.currentTimeMillis()}_${src.nameWithoutExtension}.jpg"
        )
        val writers = ImageIO.getImageWritersByFormatName("jpg")
        if (writers.hasNext()) {
            val writer = writers.next()
            val ios = ImageIO.createImageOutputStream(dst)
            writer.output = ios
            val param = writer.defaultWriteParam
            param.compressionMode = ImageWriteParam.MODE_EXPLICIT
            param.compressionQuality = (quality / 100f).coerceIn(0.1f, 1f)
            writer.write(null, IIOImage(buffered, null, null), param)
            ios.close(); writer.dispose()
        } else ImageIO.write(buffered, "jpg", dst)
        if (dst.exists() && dst.length() > 0) dst else null
    } catch (_: Exception) { null }
}