package net.xinkong.furagent.desktop.system

import net.xinkong.furagent.shared.util.describe

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import net.xinkong.furagent.desktop.system.native.Win32Native
import net.xinkong.furagent.desktop.ui.HotkeyBus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 系统级全局热键（JNA）。
 *
 * 之前 HotkeyBus 只接窗口聚焦时的按键，进程外完全无效——因为没有 JNA
 * 就无法 RegisterHotKey + 线程消息循环。现在补上这一环。
 *
 * 机制：RegisterHotKey(null, id, ...) 把热键绑定到调用线程的消息队列，
 * 因此注册与 GetMessage 必须在同一线程。这里用一个专用守护线程跑循环，
 * 注册/注销请求通过 PostThreadMessage 投递到该线程执行。
 */
object GlobalHotkeyManager {

    private const val WM_HOTKEY = 0x0312
    private const val WM_QUIT = 0x0012
    private const val WM_REGISTER = 0x0401
    private const val WM_UNREGISTER = 0x0402

    data class Binding(
        val id: Int,
        val modifiers: Int,
        val vk: Int,
        val action: HotkeyBus.Action,
        val label: String,
    )

    private val bindings = ConcurrentHashMap<Int, Binding>()
    private val registerQueue = ConcurrentHashMap<Int, Binding>()
    private val nextId = AtomicInteger(1)
    private val running = AtomicBoolean(false)
    @Volatile private var loopThreadId = 0

    val isRunning: Boolean get() = running.get()

    fun allBindings(): List<Binding> = bindings.values.sortedBy { it.id }

    /** 桌面启动早期调用；非 Windows / JNA 不可用时静默跳过。 */
    fun init() {
        if (!Win32Native.isWindows()) return
        if (!Win32Native.isAvailable) {
            DesktopLogger.warn("Hotkey", "JNA 不可用，全局热键跳过：${Win32Native.lastError()}")
            return
        }
        if (!running.compareAndSet(false, true)) return

        Thread({
            try {
                loopThreadId = Kernel32.INSTANCE.GetCurrentThreadId()
                val msg = WinUser.MSG()
                while (running.get()) {
                    val r = User32.INSTANCE.GetMessage(msg, null, 0, 0)
                    if (r <= 0) break // -1 出错 / 0 = WM_QUIT
                    when (msg.message) {
                        WM_HOTKEY -> {
                            val id = Pointer.nativeValue(msg.wParam.toPointer()).toInt()
                            val b = bindings[id]
                            if (b != null) {
                                DesktopLogger.info("Hotkey", "触发全局热键：${b.label} -> ${b.action}")
                                HotkeyBus.send(b.action)
                            }
                        }
                        WM_REGISTER -> {
                            val id = Pointer.nativeValue(msg.wParam.toPointer()).toInt()
                            val b = registerQueue.remove(id)
                            if (b != null) {
                                val ok = Win32Native.registerHotKey(id, b.modifiers, b.vk)
                                if (ok) {
                                    bindings[id] = b
                                    DesktopLogger.info("Hotkey", "已注册热键 #$id：${b.label}")
                                } else {
                                    DesktopLogger.warn("Hotkey", "注册热键 #$id 失败（可能被其它程序占用）")
                                }
                            }
                        }
                        WM_UNREGISTER -> {
                            val id = Pointer.nativeValue(msg.wParam.toPointer()).toInt()
                            Win32Native.unregisterHotKey(id)
                            bindings.remove(id)
                            DesktopLogger.info("Hotkey", "已注销热键 #$id")
                        }
                    }
                }
            } catch (e: Throwable) {
                DesktopLogger.warn("Hotkey", "消息循环异常：${e.describe}")
            } finally {
                running.set(false)
                loopThreadId = 0
            }
        }, "furagent-global-hotkey").apply { isDaemon = true; start() }
        DesktopLogger.info("Hotkey", "全局热键消息循环已启动")
    }

    /**
     * 注册系统级热键，返回 id（>0 成功，-1 失败）。
     * [modifiers] 为 Win32Native.MOD_* 组合，[vk] 为虚拟键码。
     */
    fun register(modifiers: Int, vk: Int, action: HotkeyBus.Action, label: String): Int {
        if (!running.get() || loopThreadId <= 0) {
            DesktopLogger.warn("Hotkey", "消息循环未就绪，注册被拒绝")
            return -1
        }
        val id = nextId.getAndIncrement()
        registerQueue[id] = Binding(id, modifiers, vk, action, label)
        val posted = User32.INSTANCE.PostThreadMessage(
            loopThreadId, WM_REGISTER, WinDef.WPARAM(id.toLong()), WinDef.LPARAM(0L)
        )
        if (posted == 0) {
            registerQueue.remove(id)
            DesktopLogger.warn("Hotkey", "投递注册消息失败")
            return -1
        }
        return id
    }

    fun unregister(id: Int): Boolean {
        if (!running.get() || loopThreadId <= 0) return false
        return User32.INSTANCE.PostThreadMessage(
            loopThreadId, WM_UNREGISTER, WinDef.WPARAM(id.toLong()), WinDef.LPARAM(0L)
        ) != 0
    }

    fun shutdown() {
        if (!running.compareAndSet(true, false)) return
        val tid = loopThreadId
        if (tid > 0) {
            User32.INSTANCE.PostThreadMessage(tid, WM_QUIT, WinDef.WPARAM(0L), WinDef.LPARAM(0L))
        }
        bindings.clear()
        registerQueue.clear()
        DesktopLogger.info("Hotkey", "全局热键已关闭")
    }
}
