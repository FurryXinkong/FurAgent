package net.xinkong.furagent.desktop.system.native

import net.xinkong.furagent.desktop.system.DesktopPlatform

import net.xinkong.furagent.shared.util.describe

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinReg
import net.xinkong.furagent.desktop.system.DesktopLogger

/**
 * Windows 原生能力直调层（JNA）。
 *
 * 设计原则：
 *  - 进程内直调，不 spawn PowerShell —— 彻底摆脱"PowerShell 被策略拦截就全废"。
 *  - 非 Windows / JNA 加载失败时优雅降级，绝不让应用起不来。
 *  - keybd_event/mouse_event：jna-platform 的 User32 没直接暴露这两个函数，
 *    这里按 PowerShell 脚本里 DllImport 的签名原样声明，保证行为等价。
 *  - 注册表用 jna-platform 的 Advapi32Util（已验证存在 registryGetStringValue 等）。
 */
object Win32Native {

    /** 与 furagent_uia.ps1 里 UiaNative 的 keybd_event/mouse_event 完全一致。 */
    private interface User32Direct : Library {
        fun keybd_event(bVk: Byte, bScan: Byte, dwFlags: Int, dwExtraInfo: Long)
        fun mouse_event(dwFlags: Int, dx: Int, dy: Int, dwData: Int, dwExtraInfo: Long)
        fun SetCursorPos(X: Int, Y: Int): Boolean
        fun GetSystemMetrics(nIndex: Int): Int
        fun RegisterHotKey(hWnd: WinDef.HWND?, id: Int, fsModifiers: Int, vk: Int): Boolean
        fun UnregisterHotKey(hWnd: WinDef.HWND?, id: Int): Boolean
    }

    /** PowrProf.SetSuspendState 在 jna-platform 中未声明，自定义。 */
    private interface PowrProfDirect : Library {
        fun SetSuspendState(hibernate: Boolean, force: Boolean, disableWakeEvent: Boolean): Boolean
    }

    /** Advapi32.AbortSystemShutdownW 在 jna-platform 中未声明，自定义。 */
    private interface Advapi32Direct : Library {
        fun AbortSystemShutdownW(machineName: String?): Boolean
    }

    // 键盘事件标志
    const val KEYEVENTF_KEYUP = 0x0002
    // 鼠标事件标志
    const val MOUSEEVENTF_LEFTDOWN = 0x0002
    const val MOUSEEVENTF_LEFTUP = 0x0004
    const val MOUSEEVENTF_RIGHTDOWN = 0x0008
    const val MOUSEEVENTF_RIGHTUP = 0x0010
    const val MOUSEEVENTF_MOVE = 0x0001
    // 屏幕指标
    private const val SM_CXSCREEN = 0
    private const val SM_CYSCREEN = 1

    // 热键修饰键
    const val MOD_ALT = 0x0001
    const val MOD_CONTROL = 0x0002
    const val MOD_SHIFT = 0x0004
    const val MOD_WIN = 0x0008
    const val MOD_NOREPEAT = 0x4000

    // 关机 EWX
    private const val EWX_LOGOFF = 0x00000000
    private const val EWX_SHUTDOWN = 0x00000001
    private const val EWX_REBOOT = 0x00000002
    private const val EWX_FORCEIFHUNG = 0x00000010

    @Volatile private var lib: User32Direct? = null
    @Volatile private var powrLib: PowrProfDirect? = null
    @Volatile private var advLib: Advapi32Direct? = null
    @Volatile private var initError: String? = null
    @Volatile private var checked = false

    val isAvailable: Boolean
        get() = ensureLoaded() != null

    fun lastError(): String? = initError

    private fun ensureLoaded(): User32Direct? {
        if (checked) return lib
        synchronized(this) {
            if (checked) return lib
            checked = true
            if (!isWindows()) {
                initError = "非 Windows 平台，JNA 原生能力不可用"
                return null
            }
            lib = try {
                Native.load("user32", User32Direct::class.java)
            } catch (e: Throwable) {
                initError = "加载 user32 失败：${e.describe}"
                DesktopLogger.warn("JNA", initError!!)
                null
            }
            // 这两个库加载失败不影响核心能力，单独 try 掉。
            powrLib = try { Native.load("powrprof", PowrProfDirect::class.java) } catch (_: Throwable) { null }
            advLib = try { Native.load("advapi32", Advapi32Direct::class.java) } catch (_: Throwable) { null }
            return lib
        }
    }

    fun isWindows(): Boolean =
        DesktopPlatform.isWindows

    // ===== 输入注入 =====

    fun keyDown(vk: Int): Boolean = runCatching {
        ensureLoaded()?.keybd_event(vk.toByte(), 0, 0, 0L) ?: return false
        true
    }.getOrElse { false }

    fun keyUp(vk: Int): Boolean = runCatching {
        ensureLoaded()?.keybd_event(vk.toByte(), 0, KEYEVENTF_KEYUP, 0L) ?: return false
        true
    }.getOrElse { false }

    /** 按下修饰键 + 主键，再反向释放。与脚本 PressCombo 等价。 */
    fun keyCombo(mods: IntArray, key: Int): Boolean {
        if (ensureLoaded() == null) return false
        return runCatching {
            for (m in mods) { keyDown(m); Thread.sleep(20) }
            keyDown(key); Thread.sleep(50)
            keyUp(key)
            for (m in mods.reversed()) { Thread.sleep(20); keyUp(m) }
            true
        }.getOrElse { false }
    }

    fun setCursorPos(x: Int, y: Int): Boolean = runCatching {
        ensureLoaded()?.SetCursorPos(x, y) ?: return false
    }.getOrElse { false }

    fun mouseDown(): Boolean = runCatching {
        ensureLoaded()?.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0L) ?: return false
        true
    }.getOrElse { false }

    fun mouseUp(): Boolean = runCatching {
        ensureLoaded()?.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0L) ?: return false
        true
    }.getOrElse { false }

    fun rightDown(): Boolean = runCatching {
        ensureLoaded()?.mouse_event(MOUSEEVENTF_RIGHTDOWN, 0, 0, 0, 0L) ?: return false
        true
    }.getOrElse { false }

    fun rightUp(): Boolean = runCatching {
        ensureLoaded()?.mouse_event(MOUSEEVENTF_RIGHTUP, 0, 0, 0, 0L) ?: return false
        true
    }.getOrElse { false }

    fun screenWidth(): Int = runCatching {
        ensureLoaded()?.GetSystemMetrics(SM_CXSCREEN) ?: 0
    }.getOrElse { 0 }

    fun screenHeight(): Int = runCatching {
        ensureLoaded()?.GetSystemMetrics(SM_CYSCREEN) ?: 0
    }.getOrElse { 0 }

    fun clampX(v: Int): Int {
        val w = screenWidth(); return if (w <= 0) v else v.coerceIn(0, w - 1)
    }

    fun clampY(v: Int): Int {
        val h = screenHeight(); return if (h <= 0) v else v.coerceIn(0, h - 1)
    }

    // ===== 全局热键 =====

    fun registerHotKey(id: Int, modifiers: Int, vk: Int): Boolean = runCatching {
        // hWnd = null 表示热键与调用线程的消息队列关联。
        ensureLoaded()?.RegisterHotKey(null, id, modifiers, vk) ?: return false
    }.getOrElse { false }

    fun unregisterHotKey(id: Int): Boolean = runCatching {
        ensureLoaded()?.UnregisterHotKey(null, id) ?: return false
    }.getOrElse { false }

    // ===== 电源 / Shell 打开 =====

    fun lockWorkstation(): Boolean = runCatching {
        User32.INSTANCE.LockWorkStation().booleanValue()
    }.getOrElse { false }

    /** 注销。EXIT 权限一般用户即有。 */
    fun logout(): Boolean = runCatching {
        User32.INSTANCE.ExitWindowsEx(
            WinDef.UINT(EWX_LOGOFF.toLong()),
            WinDef.DWORD(0L),
        ).booleanValue()
    }.getOrElse { false }

    /** 关机 / 重启。需要 SE_SHUTDOWN_NAME 特权（多数桌面用户有）。 */
    fun shutdown(reboot: Boolean): Boolean = runCatching {
        val flags = (if (reboot) EWX_REBOOT else EWX_SHUTDOWN) or EWX_FORCEIFHUNG
        User32.INSTANCE.ExitWindowsEx(
            WinDef.UINT(flags.toLong()),
            WinDef.DWORD(0L),
        ).booleanValue()
    }.getOrElse { false }

    /** 睡眠 / 休眠。powrprof 不可用时返回 false。 */
    fun suspend(hibernate: Boolean): Boolean = runCatching {
        ensureLoaded() ?: return false
        (powrLib ?: return false).SetSuspendState(hibernate, true, false)
    }.getOrElse { false }

    /** 取消排定的关机（shutdown /a 的原生等价）。 */
    fun abortShutdown(): Boolean = runCatching {
        ensureLoaded() ?: return false
        (advLib ?: return false).AbortSystemShutdownW(null)
    }.getOrElse { false }

    /**
     * ShellExecuteExW：打开应用 / 文件 / URL，返回是否成功。
     * 比 cmd /c start 更规范：支持动词、参数、可拿到 hProcess。
     */
    fun shellExecute(target: String, params: String = ""): Boolean = runCatching {
        if (!isWindows()) return false
        val info = com.sun.jna.platform.win32.ShellAPI.SHELLEXECUTEINFO()
        info.lpVerb = "open"
        info.lpFile = target
        info.lpParameters = params.ifBlank { null }
        info.nShow = 5 // SW_SHOW
        info.fMask = 0  // 不请求 hProcess，避免句柄泄漏
        info.cbSize = info.size()
        com.sun.jna.platform.win32.Shell32.INSTANCE.ShellExecuteEx(info)
    }.getOrElse { false }

    data class WindowInfo(val hwnd: Long, val title: String, val className: String)

    /** 枚举所有可见且有标题的顶层窗口。 */
    fun listWindows(): List<WindowInfo> {
        if (ensureLoaded() == null) return emptyList()
        val u = User32.INSTANCE
        val out = mutableListOf<WindowInfo>()
        try {
            u.EnumWindows(
                object : WinUser.WNDENUMPROC {
                    override fun callback(hwnd: WinDef.HWND, data: Pointer?): Boolean {
                        if (!u.IsWindowVisible(hwnd)) return true
                        val len = u.GetWindowTextLength(hwnd)
                        if (len <= 0) return true
                        val buf = CharArray(len + 1)
                        u.GetWindowText(hwnd, buf, buf.size)
                        val title = String(buf).trim('\u0000')
                        if (title.isBlank()) return true
                        val clsBuf = CharArray(256)
                        val clsLen = u.GetClassName(hwnd, clsBuf, clsBuf.size)
                        val cls = if (clsLen > 0) String(clsBuf, 0, clsLen) else ""
                        out.add(WindowInfo(Pointer.nativeValue(hwnd.pointer), title, cls))
                        return true
                    }
                },
                null,
            )
        } catch (_: Exception) { }
        return out
    }

    fun hwndFromPointer(value: Long): WinDef.HWND =
        WinDef.HWND(Pointer(value))

    fun activateWindow(hwnd: WinDef.HWND): Boolean = runCatching {
        User32.INSTANCE.SetForegroundWindow(hwnd)
    }.getOrElse { false }

    fun minimizeWindow(hwnd: WinDef.HWND): Boolean = runCatching {
        User32.INSTANCE.ShowWindow(
            hwnd, WinUser.SW_MINIMIZE
        )
    }.getOrElse { false }

    fun maximizeWindow(hwnd: WinDef.HWND): Boolean = runCatching {
        User32.INSTANCE.ShowWindow(
            hwnd, WinUser.SW_MAXIMIZE
        )
    }.getOrElse { false }

    /** 温和关闭：PostMessage(WM_CLOSE)，给窗口保存数据的机会。 */
    fun closeWindow(hwnd: WinDef.HWND): Boolean = runCatching {
        // PostMessage 在 jna-platform 中返回 void：未抛异常即视为投递成功。
        User32.INSTANCE.PostMessage(
            hwnd, WinUser.WM_CLOSE,
            WinDef.WPARAM(0L),
            WinDef.LPARAM(0L),
        )
        true
    }.getOrElse { false }

    // ===== 窗口截图（PrintWindow，可抓后台/被遮挡窗口） =====

    data class CapturedWindow(val image: java.awt.image.BufferedImage, val title: String)

    /**
     * 抓取指定窗口图像，即使它在后台或被其他窗口遮挡也能抓到。
     * 用 PrintWindow(PW_RENDERFULLCONTENT) 让窗口自行重绘到内存 DC，
     * 再用 GetDIBits 取 32bpp BGRA 像素转成 BufferedImage。
     *
     * 局限：少数纯 DirectComposition / 硬件覆盖层窗口（部分浏览器、视频）
     * 可能抓出黑框——这是 PrintWindow 的固有限制，非代码 bug。
     *
     * @param match 窗口标题子串（大小写不敏感）
     * @return 图像与标题；窗口未找到或抓取失败返回 null
     */
    fun captureWindow(match: String): CapturedWindow? {
        if (match.isBlank()) return null
        val u = User32.INSTANCE
        val hwnd = findWindowByTitle(match) ?: return null
        val title = windowTitle(hwnd)
        val rect = WinDef.RECT()
        if (!u.GetWindowRect(hwnd, rect)) return null
        val w = rect.right - rect.left
        val h = rect.bottom - rect.top
        if (w <= 0 || h <= 0) return null

        val gdi = com.sun.jna.platform.win32.GDI32.INSTANCE
        val screenDc = u.GetDC(null)
        if (screenDc == null || screenDc.pointer == Pointer.NULL) return null
        val memDc = gdi.CreateCompatibleDC(screenDc)
        val bmp = gdi.CreateCompatibleBitmap(screenDc, w, h)
        if (memDc == null || bmp == null) {
            if (bmp != null) gdi.DeleteObject(bmp)
            if (memDc != null) gdi.DeleteDC(memDc)
            u.ReleaseDC(null, screenDc)
            return null
        }
        val oldBmp = gdi.SelectObject(memDc, bmp)
        try {
            // PW_RENDERFULLCONTENT=0x2：抓取 DirectComposition 内容。
            val ok = u.PrintWindow(hwnd, memDc, 0x00000002)
            if (!ok) return null

            val bi = com.sun.jna.platform.win32.WinGDI.BITMAPINFO(40)
            bi.bmiHeader.biSize = 40
            bi.bmiHeader.biWidth = w
            bi.bmiHeader.biHeight = -h // 负值 = 自上而下，省去垂直翻转
            bi.bmiHeader.biPlanes = 1
            bi.bmiHeader.biBitCount = 32
            bi.bmiHeader.biCompression = com.sun.jna.platform.win32.WinGDI.BI_RGB

            val pixels = com.sun.jna.Memory(w.toLong() * h.toLong() * 4L)
            val lines = gdi.GetDIBits(memDc, bmp, 0, h, pixels, bi,
                com.sun.jna.platform.win32.WinGDI.DIB_RGB_COLORS)
            if (lines <= 0) return null

            val img = java.awt.image.BufferedImage(
                w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB
            )
            val buf = pixels.getByteArray(0, w * h * 4)
            var idx = 0
            // GDI GetDIBits 的 32bpp alpha 字节对不透明窗口通常是 0，
            // 直接用会让整张图全透明。这里强制 alpha=255（全不透明）。
            val opaque = 0xFF000000.toInt()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val b = buf[idx].toInt() and 0xFF
                    val g = buf[idx + 1].toInt() and 0xFF
                    val r = buf[idx + 2].toInt() and 0xFF
                    img.setRGB(x, y, opaque or (r shl 16) or (g shl 8) or b)
                    idx += 4
                }
            }
            return CapturedWindow(img, title)
        } catch (_: Throwable) {
            return null
        } finally {
            if (oldBmp != null) gdi.SelectObject(memDc, oldBmp)
            gdi.DeleteObject(bmp)
            gdi.DeleteDC(memDc)
            u.ReleaseDC(null, screenDc)
        }
    }

    // ===== 窗口管理（置顶 / 透明度） =====

    /** 按标题子串匹配窗口（大小写不敏感），返回第一个匹配的 HWND。 */
    fun findWindowByTitle(match: String): WinDef.HWND? {
        if (match.isBlank()) return null
        val u = User32.INSTANCE
        val needle = match.lowercase()
        val found = arrayOfNulls<WinDef.HWND>(1)
        u.EnumWindows(
            object : WinUser.WNDENUMPROC {
                override fun callback(hwnd: WinDef.HWND, data: Pointer?): Boolean {
                    if (!u.IsWindowVisible(hwnd)) return true
                    val len = u.GetWindowTextLength(hwnd)
                    if (len <= 0) return true
                    val buf = CharArray(len + 1)
                    u.GetWindowText(hwnd, buf, buf.size)
                    val title = String(buf).trim('\u0000')
                    if (title.lowercase().contains(needle)) {
                        found[0] = hwnd
                        return false // 停止枚举
                    }
                    return true
                }
            },
            null,
        )
        return found[0]
    }

    /** 置顶 / 取消置顶。Win32 约定 HWND_TOPMOST=-1, HWND_NOTOPMOST=-2（伪句柄）。 */
    fun setAlwaysOnTop(hwnd: WinDef.HWND, onTop: Boolean): Boolean = runCatching {
        val flags = WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE or WinUser.SWP_NOACTIVATE
        val pseudo = if (onTop) -1L else -2L
        val z = WinDef.HWND(Pointer(pseudo))
        User32.INSTANCE.SetWindowPos(hwnd, z, 0, 0, 0, 0, flags)
    }.getOrElse { false }

    /**
     * 设置窗口整体不透明度（0..255）。
     * 需要先给窗口加 WS_EX_LAYERED 样式；若已 layered 则直接改 alpha。
     */
    fun setWindowOpacity(hwnd: WinDef.HWND, alpha: Int): Boolean = runCatching {
        val u = User32.INSTANCE
        val a = alpha.coerceIn(0, 255)
        val exStyle = Pointer.nativeValue(u.GetWindowLongPtr(hwnd, WinUser.GWL_EXSTYLE).toPointer())
        if (exStyle and WinUser.WS_EX_LAYERED.toLong() == 0L) {
            u.SetWindowLongPtr(hwnd, WinUser.GWL_EXSTYLE,
                Pointer(exStyle or WinUser.WS_EX_LAYERED.toLong())
            )
        }
        u.SetLayeredWindowAttributes(hwnd, 0, a.toByte(), WinUser.LWA_ALPHA)
    }.getOrElse { false }

    fun windowTitle(hwnd: WinDef.HWND): String {
        val u = User32.INSTANCE
        val len = u.GetWindowTextLength(hwnd)
        if (len <= 0) return ""
        val buf = CharArray(len + 1)
        u.GetWindowText(hwnd, buf, buf.size)
        return String(buf).trim('\u0000')
    }

    // ===== 注册表（jna-platform Advapi32Util） =====

    fun registryGetString(root: WinReg.HKEY, path: String, name: String): String? = runCatching {
        if (!isWindows()) return null
        Advapi32Util.registryGetStringValue(root, path, name)
    }.getOrNull()

    fun registryGetInt(root: WinReg.HKEY, path: String, name: String): Int? = runCatching {
        if (!isWindows()) return null
        Advapi32Util.registryGetIntValue(root, path, name)
    }.getOrNull()

    fun registryKeyExists(root: WinReg.HKEY, path: String): Boolean = runCatching {
        if (!isWindows()) return false
        Advapi32Util.registryKeyExists(root, path)
    }.getOrElse { false }

    fun registryValueExists(root: WinReg.HKEY, path: String, name: String): Boolean = runCatching {
        if (!isWindows()) return false
        Advapi32Util.registryValueExists(root, path, name)
    }.getOrElse { false }

    fun registryGetKeys(root: WinReg.HKEY, path: String): List<String> = runCatching {
        if (!isWindows()) return emptyList()
        Advapi32Util.registryGetKeys(root, path).toList()
    }.getOrElse { emptyList() }

    fun registryGetValues(root: WinReg.HKEY, path: String): Map<String, Any> = runCatching {
        if (!isWindows()) return emptyMap()
        Advapi32Util.registryGetValues(root, path).toMap()
    }.getOrElse { emptyMap() }

    // ===== 用户活动与前台窗口（作息引擎用，纯进程内直调，不起外部进程）=====

    /** 距离上一次键鼠输入过了多少秒。非 Windows / 取不到返回 -1。 */
    fun idleSeconds(): Long = runCatching {
        if (!isWindows()) return -1L
        val info = WinUser.LASTINPUTINFO()
        if (!User32.INSTANCE.GetLastInputInfo(info)) return -1L
        // dwTime 是 32 位毫秒计数，开机超过 24.8 天会回绕成负数。
        // 统一按 32 位无符号做差值，避免"开机久了的机器上用户永远显示为空闲"。
        val now = Kernel32.INSTANCE.GetTickCount64() and 0xFFFFFFFFL
        val last = info.dwTime.toLong() and 0xFFFFFFFFL
        val diff = (now - last) and 0xFFFFFFFFL
        if (diff > 0x7FFFFFFFL) 0L else diff / 1000L
    }.getOrElse { -1L }

    data class ForegroundWindow(val title: String, val process: String)

    /** 当前前台窗口的标题与进程名（如 chrome.exe）。 */
    fun foregroundWindow(): ForegroundWindow? = runCatching {
        if (!isWindows()) return null
        val hwnd = User32.INSTANCE.GetForegroundWindow() ?: return null
        val len = User32.INSTANCE.GetWindowTextLength(hwnd)
        val buf = CharArray(len + 2)
        User32.INSTANCE.GetWindowText(hwnd, buf, buf.size)
        val title = String(buf).trimEnd('\u0000').trim()
        val pidRef = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, pidRef)
        ForegroundWindow(title, processName(pidRef.value))
    }.getOrNull()

    /** 前台窗口是否占满整个屏幕（全屏游戏 / 放映）。近似判断，够作息引擎用。 */
    fun isForegroundFullscreen(): Boolean = runCatching {
        if (!isWindows()) return false
        val hwnd = User32.INSTANCE.GetForegroundWindow() ?: return false
        val rect = WinDef.RECT()
        if (!User32.INSTANCE.GetWindowRect(hwnd, rect)) return false
        val w = rect.right - rect.left
        val h = rect.bottom - rect.top
        val sw = User32.INSTANCE.GetSystemMetrics(0)
        val sh = User32.INSTANCE.GetSystemMetrics(1)
        sw > 0 && sh > 0 && w >= sw && h >= sh
    }.getOrElse { false }

    private fun processName(pid: Int): String = runCatching {
        val handle = Kernel32.INSTANCE.OpenProcess(WinNT.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
            ?: return ""
        try {
            val buf = CharArray(1024)
            val sizeRef = IntByReference(buf.size)
            if (Kernel32.INSTANCE.QueryFullProcessImageName(handle, 0, buf, sizeRef)) {
                java.io.File(String(buf, 0, sizeRef.value)).name
            } else ""
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle)
        }
    }.getOrElse { "" }
}

