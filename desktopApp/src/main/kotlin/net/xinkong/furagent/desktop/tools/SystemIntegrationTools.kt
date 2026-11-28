package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.intIn
import net.xinkong.furagent.shared.util.lower

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.desktop.system.DesktopPlatform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.system.DesktopNotifier
import net.xinkong.furagent.desktop.system.SmtcController
import net.xinkong.furagent.desktop.system.native.Win32Native
import net.xinkong.furagent.desktop.system.GlobalHotkeyManager
import net.xinkong.furagent.desktop.ui.SafeClipboard
import net.xinkong.furagent.desktop.ui.HotkeyBus
import com.sun.jna.platform.win32.WinReg
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.formatFileSize
import org.json.JSONObject
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * 系统集成工具（system）。
 *
 * 从原 SystemIntegrationTools 拆分而来，只保留 system 工具。
 * apps / screenshot 已拆到 AppTools / ScreenshotTools。
 *
 * 临时文件策略
 *  - PowerShell 脚本固定落 ~/.furagent/temp/furagent_sys.ps1
 *    （避免 File.createTempFile 落到系统 %TEMP% 导致 TempCleaner 无法清理）
 *  - 用 synchronized 串行保护 + try-finally 删除
 */
object SystemIntegrationTools {

    data class ToolDef(
        val name: String, val displayName: String,
        val description: String, val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            "system", "System",
            "System integration (Windows/macOS/Linux)." +
                    "op=info read system information (OS/CPU/memory/GPU/motherboard/disk); " +
                    "op=volume volume control (action=up/down/mute, optional step); " +
                    "op=media media control (action=play_pause/next/prev/stop/play; Windows prefers SMTC, falls back to key events); " +
                    "op=media_info read currently playing media (title/artist/album/source app/progress/duration; Windows SMTC only); " +
                    "op=window window control (action=list/activate/minimize/maximize/close/always_on_top/opacity; all except list require match; always_on_top uses on_top=true/false, opacity uses alpha=0..255; always-on-top/opacity use native JNA); " +
                    "op=power power control (action=shutdown/reboot/hibernate/sleep/logout/cancel, optional delay_seconds); " +
                    "op=lock lock the screen; " +
                    "op=notify show a system notification (title, content); " +
                    "op=clipboard_read read the clipboard; " +
                    "op=clipboard_write write to the clipboard (text); " +
                    "op=registry read-only Windows registry (action=get/list_keys/list_values, root=HKLM/HKCU/HKCR/HKU/HKCC, path=key path, name=value name; Windows only, native JNA); " +
                    "op=hotkey system-wide global hotkeys (action=register/unregister/list; register needs combo like ctrl+alt+k, target=NEW_CHAT/SEARCH_SESSIONS/CLEAR_INPUT/OPEN_SETTINGS/TOGGLE_SIDEBAR, optional label; Windows only, native JNA).",
            """{"type":"object","properties":{"op":{"type":"string","enum":["info","volume","media","media_info","window","power","lock","notify","clipboard_read","clipboard_write","registry","hotkey"]},"action":{"type":"string","description":"Operation-specific: window=list/activate/minimize/maximize/close/always_on_top/opacity; volume=up/down/mute; media=play_pause/play/next/prev/stop; power=shutdown/reboot/hibernate/sleep/logout/cancel(set delay_seconds); registry=get/list_keys/list_values; hotkey=register/unregister/list"},"on_top":{"type":"boolean"},"alpha":{"type":"integer"},"step":{"type":"integer"},"match":{"type":"string"},"delay_seconds":{"type":"integer"},"title":{"type":"string"},"content":{"type":"string"},"text":{"type":"string"},"path":{"type":"string"},"root":{"type":"string","enum":["HKLM","HKCU","HKCR","HKU","HKCC"]},"name":{"type":"string"},"combo":{"type":"string"},"target":{"type":"string","enum":["NEW_CHAT","SEARCH_SESSIONS","CLEAR_INPUT","OPEN_SETTINGS","TOGGLE_SIDEBAR"]},"id":{"type":"integer"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != "system") return null
        return doSystem(args)
    }

    private val os: String get() = DesktopPlatform.nameLower
    private val isWin: Boolean get() = os.contains("win")
    private val isMac: Boolean get() = os.contains("mac")

    private suspend fun doSystem(args: JSONObject): ToolResult {
        val op = args.str("op").lowercase()
        return when (op) {
            "info" -> systemInfo()
            "volume" -> doAudioVolume(args)
            "media" -> doMediaControl(args)
            "media_info" -> doMediaInfo()
            "window" -> {
                val a = args.str("action").lowercase()
                if (isWin && (a == "always_on_top" || a == "opacity")) windowJna(args)
                else doWindowControl(args)
            }
            "power" -> doPowerControl(args)
            "lock" -> doLockScreen()
            "notify" -> doNotify(args)
            "clipboard_read" -> doClipboardRead()
            "clipboard_write" -> doClipboardWrite(args)
            "registry" -> doRegistry(args)
            "hotkey" -> doHotkey(args)
            else -> ToolResult.fail("op must be info / volume / media / media_info / window / power / lock / notify / clipboard_read / clipboard_write / registry / hotkey")
        }
    }

    // 系统级全局热键（JNA）——之前 HotkeyBus 只接窗口内按键，进程外无效。

    /** 把 "ctrl+alt+k" 形式的组合键解析为 (modifiers, vk)。 */
    private fun parseCombo(combo: String): Pair<Int, Int>? {
        val parts = combo.lowercase().split("+").map { it.trim() }.filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        var mods = 0
        var key: Int? = null
        for (p in parts) {
            when (p) {
                "ctrl", "control" -> mods = mods or Win32Native.MOD_CONTROL
                "alt" -> mods = mods or Win32Native.MOD_ALT
                "shift" -> mods = mods or Win32Native.MOD_SHIFT
                "win", "meta", "super" -> mods = mods or Win32Native.MOD_WIN
                else -> {
                    val vk = virtualKeyOf(p) ?: return null
                    key = vk
                }
            }
        }
        val k = key ?: return null
        return Pair(mods or Win32Native.MOD_NOREPEAT, k)
    }

    /** 常见键名 -> Win32 VK；支持单字母、数字、功能键。 */
    private fun virtualKeyOf(name: String): Int? {
        if (name.length == 1) {
            val c = name[0].uppercaseChar()
            if (c in 'A'..'Z') return c.code
            if (c in '0'..'9') return c.code
        }
        return when (name) {
            "space" -> 0x20
            "enter", "return" -> 0x0D
            "esc", "escape" -> 0x1B
            "tab" -> 0x09
            "backspace" -> 0x08
            "up" -> 0x26
            "down" -> 0x28
            "left" -> 0x25
            "right" -> 0x27
            "f1" -> 0x70; "f2" -> 0x71; "f3" -> 0x72; "f4" -> 0x73
            "f5" -> 0x74; "f6" -> 0x75; "f7" -> 0x76; "f8" -> 0x77
            "f9" -> 0x78; "f10" -> 0x79; "f11" -> 0x7A; "f12" -> 0x7B
            else -> null
        }
    }

    private fun doHotkey(args: JSONObject): ToolResult {
        if (!isWin) return ToolResult.fail("System-wide hotkeys are Windows-only")
        if (!GlobalHotkeyManager.isRunning) {
            return ToolResult.fail("Global hotkey manager is not running (JNA unavailable or init failed)")
        }
        return when (args.strOr("action", "list").lowercase()) {
            "register" -> {
                val combo = args.str("combo")
                val (mods, vk) = parseCombo(combo)
                    ?: return ToolResult.fail("Cannot parse combo; example: ctrl+alt+k / win+shift+s")
                val target = args.str("target")
                val action = try {
                    HotkeyBus.Action.valueOf(target.uppercase())
                } catch (_: Exception) {
                    return ToolResult.fail("target must be NEW_CHAT / SEARCH_SESSIONS / CLEAR_INPUT / OPEN_SETTINGS / TOGGLE_SIDEBAR")
                }
                val label = args.str("label").ifBlank { "$combo -> $action" }
                val id = GlobalHotkeyManager.register(mods, vk, action, label)
                if (id > 0) ToolResult.ok("Registered global hotkey #$id: $combo -> $action (works even when FurAgent is unfocused)")
                else ToolResult.fail("Registration failed: message loop not ready or post failed")
            }
            "unregister" -> {
                val id = args.optInt("id", 0)
                if (id <= 0) return ToolResult.fail("No valid id provided (use op=hotkey action=list)")
                if (GlobalHotkeyManager.unregister(id)) ToolResult.ok("Unregistered hotkey #$id")
                else ToolResult.fail("Unregister failed (post message failed)")
            }
            "list" -> {
                val list = GlobalHotkeyManager.allBindings()
                if (list.isEmpty()) ToolResult.ok("No global hotkeys registered")
                else ToolResult.ok(
                    "Registered ${list.size} global hotkeys:\n" +
                        list.joinToString("\n") { "  #${it.id}  ${it.label}  -> ${it.action} (mods=${it.modifiers}, vk=${it.vk})" }
                )
            }
            else -> ToolResult.fail("action must be register / unregister / list")
        }
    }

    // 注册表只读（JNA）—— 之前因无 JNA 完全没做，列应用只能扫 .lnk。

    private fun registryRoot(name: String): WinReg.HKEY? = when (name.uppercase()) {
        "HKLM", "HKEY_LOCAL_MACHINE" -> WinReg.HKEY_LOCAL_MACHINE
        "HKCU", "HKEY_CURRENT_USER" -> WinReg.HKEY_CURRENT_USER
        "HKCR", "HKEY_CLASSES_ROOT" -> WinReg.HKEY_CLASSES_ROOT
        "HKU", "HKEY_USERS" -> WinReg.HKEY_USERS
        "HKCC", "HKEY_CURRENT_CONFIG" -> WinReg.HKEY_CURRENT_CONFIG
        else -> null
    }

    private fun doRegistry(args: JSONObject): ToolResult {
        if (!isWin) return ToolResult.fail("Registry access is Windows-only")
        if (!Win32Native.isAvailable) {
            return ToolResult.fail("JNA unavailable: ${Win32Native.lastError() ?: "unknown reason"}")
        }
        val action = args.strOr("action", "get").lowercase()
        val rootName = args.strOr("root", "HKLM")
        val root = registryRoot(rootName)
            ?: return ToolResult.fail("root must be HKLM / HKCU / HKCR / HKU / HKCC")
        val path = args.str("path")
        if (path.isBlank()) return ToolResult.fail("path is required (registry key path)")

        return when (action) {
            "get" -> {
                val name = args.str("name")
                if (name.isBlank()) return ToolResult.fail("action=get requires name (value name)")
                val s = Win32Native.registryGetString(root, path, name)
                val i = if (s == null) Win32Native.registryGetInt(root, path, name) else null
                val v = s ?: i?.toString()
                if (v == null) ToolResult.fail("Value not found: $name at $rootName\$path")
                else ToolResult.ok("$rootName\\$path  $name = $v")
            }
            "list_keys" -> {
                val keys = Win32Native.registryGetKeys(root, path)
                if (keys.isEmpty()) ToolResult.ok("No subkeys under $rootName\$path")
                else ToolResult.ok("Subkeys of $rootName\$path:\n" + keys.joinToString("\n") { "  $it" })
            }
            "list_values" -> {
                val values = Win32Native.registryGetValues(root, path)
                if (values.isEmpty()) ToolResult.ok("No values under $rootName\$path")
                else ToolResult.ok(
                    "Values of $rootName\$path:\n" +
                        values.entries.joinToString("\n") { "  ${it.key} = ${it.value}" }
                )
            }
            else -> ToolResult.fail("action must be get / list_keys / list_values")
        }
    }

    // 媒体

    private suspend fun doMediaControl(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val action = args.str("action").lowercase()
        if (action.isBlank()) return@withContext ToolResult.fail("action is required")

        if (isWin && SmtcController.isAvailable()) {
            val smtcAction = when (action) {
                "play_pause", "toggle" -> "toggle"
                "play" -> "play"
                "pause" -> "pause"
                "next" -> "next"
                "prev", "previous" -> "prev"
                "stop" -> "stop"
                else -> null
            }
            if (smtcAction != null) {
                val outcome = SmtcController.controlWithFallback(smtcAction)
                if (outcome.ok) {
                    val methodNote = if (outcome.method != smtcAction) {
                        "（降级为 ${outcome.method}）"
                    } else ""
                    val statusNote = if (outcome.after.isNotBlank()) {
                        "，当前Status: ${statusText(outcome.after)}"
                    } else ""
                    return@withContext ToolResult.ok("Media control executed (SMTC)$methodNote$statusNote")
                }
            }
        }

        val ok = when {
            isWin -> sendMediaKeyWindows(action)
            isMac -> sendMediaKeyMac(action)
            else -> sendMediaKeyLinux(action)
        }
        if (ok) ToolResult.ok("Media control executed (key events):$action")
        else ToolResult.fail("Media control failed:$action")
    }

    private suspend fun doMediaInfo(): ToolResult = withContext(Dispatchers.IO) {
        if (!isWin) {
            return@withContext ToolResult.fail("media_info is Windows-only")
        }
        if (!SmtcController.isAvailable()) {
            return@withContext ToolResult.fail(
                "当前系统不支持 SMTC（需要 Windows 10 1809+）"
            )
        }
        val np = SmtcController.nowPlaying()
            ?: return@withContext ToolResult.ok("No media is currently playing")

        val sb = StringBuilder()
        if (np.app.isNotBlank()) sb.append("Source app: ").append(np.app).append("\n")
        if (np.status.isNotBlank()) sb.append("Status: ").append(statusText(np.status)).append("\n")
        if (np.title.isNotBlank()) sb.append("Title: ").append(np.title).append("\n")
        if (np.artist.isNotBlank()) sb.append("Artist: ").append(np.artist).append("\n")
        if (np.album.isNotBlank()) sb.append("Album: ").append(np.album).append("\n")
        if (np.durationMs > 0) {
            sb.append("Duration: ").append(fmtMs(np.durationMs)).append("\n")
            val pct = (np.positionMs.toDouble() / np.durationMs * 100).toInt()
            sb.append("Progress: ").append(fmtMs(np.positionMs))
                .append("（").append(pct).append("%）\n")
        }
        ToolResult.ok(sb.toString().trim())
    }

    private fun statusText(raw: String): String = when (raw.lowercase()) {
        "playing" -> "playing"
        "paused" -> "paused"
        "stopped" -> "stopped"
        "closed" -> "closed"
        "opened" -> "opened"
        "changing" -> "changing"
        else -> raw
    }

    private fun fmtMs(ms: Long): String {
        if (ms <= 0) return "-"
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun sendMediaKeyWindows(action: String): Boolean {
        val vk = when (action) {
            "play_pause", "toggle", "play" -> 0xB3
            "next" -> 0xB0
            "prev", "previous" -> 0xB1
            "stop" -> 0xB2
            else -> return false
        }
        // JNA 进程内直调：不再 spawn PowerShell 现场编译 C# P/Invoke。
        return Win32Native.isAvailable && Win32Native.keyDown(vk) && Win32Native.keyUp(vk)
    }

    private fun sendMediaKeyMac(action: String): Boolean {
        val key = when (action) {
            "play_pause", "toggle", "play" -> 16
            "next" -> 17
            "prev", "previous" -> 18
            else -> return false
        }
        return runProcess(listOf("osascript", "-e", "tell application \"System Events\" to key code $key"), 8) != null
    }

    private fun sendMediaKeyLinux(action: String): Boolean {
        val pcAction = when (action) {
            "play_pause", "toggle" -> "play-pause"
            "next" -> "next"
            "prev", "previous" -> "previous"
            "stop" -> "stop"
            "play" -> "play"
            else -> return false
        }
        if (runProcess(listOf("playerctl", pcAction), 5) != null) return true
        val key = when (pcAction) {
            "play-pause" -> "XF86AudioPlay"
            "next" -> "XF86AudioNext"
            "previous" -> "XF86AudioPrev"
            "stop" -> "XF86AudioStop"
            else -> return false
        }
        return runProcess(listOf("xdotool", "key", key), 5) != null
    }

    // 音量

    private suspend fun doAudioVolume(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val action = args.str("action").lowercase()
        val step = args.intIn("step", 1, 1, 50)
        when (action) {
            "up" -> {
                val ok = sendVolumeKeys(action, step)
                if (ok) ToolResult.ok("Volume increased by $step")
                else ToolResult.fail("Failed to increase volume")
            }
            "down" -> {
                val ok = sendVolumeKeys(action, step)
                if (ok) ToolResult.ok("Volume decreased by $step")
                else ToolResult.fail("Failed to decrease volume")
            }
            "mute" -> {
                val ok = sendVolumeKeys(action, 1)
                if (ok) ToolResult.ok("Mute toggled")
                else ToolResult.fail("Failed to toggle mute")
            }
            else -> ToolResult.fail("action must be up / down / mute")
        }
    }

    private fun sendVolumeKeys(action: String, count: Int): Boolean {
        val n = count.coerceIn(1, 50)
        return when {
            isWin -> {
                if (!Win32Native.isAvailable) return false
                val vk = when (action) { "up" -> 0xAF; "down" -> 0xAE; "mute" -> 0xAD; else -> return false }
                repeat(n) {
                    Win32Native.keyDown(vk)
                    Win32Native.keyUp(vk)
                }
                true
            }
            isMac -> {
                val key = when (action) { "up" -> 72; "down" -> 73; "mute" -> 74; else -> return false }
                val script = """
                    tell application "System Events"
                        repeat $n times
                            key code $key
                        end repeat
                    end tell
                """.trimIndent()
                runProcess(listOf("osascript", "-e", script), 15) != null
            }
            else -> {
                val k = when (action) {
                    "up" -> "XF86AudioRaiseVolume"
                    "down" -> "XF86AudioLowerVolume"
                    "mute" -> "XF86AudioMute"
                    else -> return false
                }
                val keys = List(n) { k }
                if (runProcess(buildList {
                        addAll(listOf("xdotool"))
                        addAll(listOf("key"))
                        addAll(keys)
                    }, 10) != null) return true
                runProcess(listOf("amixer", "-q", "sset", "Master", "toggle"), 5) != null
            }
        }
    }

    // 剪贴板

    private suspend fun doClipboardRead(): ToolResult = withContext(Dispatchers.IO) {
        // 复用 SafeClipboard 已有的文本/文件/图片能力——之前工具层只读 stringFlavor，
        // 导致剪贴板里是文件或图片时误报"剪贴板为空"，这是接线遗漏不是能力缺失。
        val parts = mutableListOf<String>()

        SafeClipboard.getText()?.takeIf { it.isNotBlank() }?.let {
            parts.add("文本：\n$it")
        }
        val files = SafeClipboard.getFiles()
        if (files.isNotEmpty()) {
            parts.add("文件（${files.size} 个）：\n" + files.joinToString("\n") { "  $it" })
        }
        if (SafeClipboard.getImage() != null) {
            parts.add("图片：剪贴板中含位图（可用 screenshot 类工具或粘贴到应用查看）")
        }

        // HTML / RTF：AWT DataFlavor 即可读，无需 JNA。
        try {
            val cb = Toolkit.getDefaultToolkit().systemClipboard
            for ((flavor, label) in listOf(
                "text/html" to "HTML",
                "text/rtf" to "RTF",
            )) {
                try {
                    val df = DataFlavor(flavor, label)
                    if (cb.isDataFlavorAvailable(df)) {
                        val s = when (val v = cb.getData(df)) {
                            is java.io.InputStream -> v.bufferedReader(Charsets.UTF_8).use { it.readText() }
                            is String -> v
                            else -> null
                        }
                        if (!s.isNullOrBlank()) parts.add("$label：\n${s.take(2000)}")
                    }
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }

        if (parts.isEmpty()) ToolResult.ok("Clipboard is empty or contains only unsupported formats")
        else ToolResult.ok("Clipboard contents:\n\n" + parts.joinToString("\n\n"))
    }

    private suspend fun doClipboardWrite(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val text = args.str("text")
            if (text.isBlank()) return@withContext ToolResult.fail("clipboard_write requires text")
            if (!SafeClipboard.setText(text))
                return@withContext ToolResult.fail("Failed to write clipboard (after 3 retries)")
            ToolResult.ok("Wrote ${text.length} chars to clipboard")
        } catch (e: Exception) { ToolResult.fail("Clipboard write failed: ${e.message}") }
    }

    // 锁屏 / 电源 / 通知

    private suspend fun doLockScreen(): ToolResult = withContext(Dispatchers.IO) {
        try {
            when {
                isWin -> {
                    if (!Win32Native.lockWorkstation())
                        return@withContext ToolResult.fail("Lock failed (JNA unavailable or rejected by OS)")
                }
                isMac -> ProcessBuilder("osascript", "-e",
                    "tell application \"System Events\" to keystroke \"q\" using {command down, control down}").start()
                else -> {
                    if (runProcess(listOf("loginctl", "lock-session"), 5) == null) {
                        runProcess(listOf("xdg-screensaver", "lock"), 5)
                    }
                }
            }
            ToolResult.ok("Screen locked")
        } catch (e: Exception) { ToolResult.fail("Lock failed: ${e.message}") }
    }

    private suspend fun doPowerControl(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val action = args.str("action").lowercase()
        val delay = args.intIn("delay_seconds", 0, 0, 600)
        try {
            when (action) {
                "shutdown" -> {
                    when {
                        isWin -> {
                            // 延迟关军用系统 shutdown /t（ExitWindowsEx 没有延迟参数）；
                            // 立即关机走 JNA 以拿到真实失败结果。
                            if (delay > 0) ProcessBuilder("shutdown", "/s", "/t", delay.toString()).start()
                            else if (!Win32Native.shutdown(false)) return@withContext ToolResult.fail("Shutdown request denied")
                        }
                        isMac -> ProcessBuilder("osascript", "-e",
                            "tell app \"System Events\" to shut down").start()
                        else -> ProcessBuilder("systemctl", "poweroff").start()
                    }
                    ToolResult.ok("Shutdown scheduled in ${delay}s")
                }
                "reboot" -> {
                    when {
                        isWin -> {
                            if (delay > 0) ProcessBuilder("shutdown", "/r", "/t", delay.toString()).start()
                            else if (!Win32Native.shutdown(true)) return@withContext ToolResult.fail("Reboot request denied")
                        }
                        isMac -> ProcessBuilder("osascript", "-e",
                            "tell app \"System Events\" to restart").start()
                        else -> ProcessBuilder("systemctl", "reboot").start()
                    }
                    ToolResult.ok("Reboot scheduled in ${delay}s")
                }
                "hibernate" -> {
                    when {
                        isWin -> { if (!Win32Native.suspend(true)) return@withContext ToolResult.fail("Hibernate request denied") }
                        isMac -> return@withContext ToolResult.fail("Scripted hibernate is unsupported on macOS")
                        else -> ProcessBuilder("systemctl", "hibernate").start()
                    }
                    ToolResult.ok("Hibernate requested")
                }
                "sleep" -> {
                    when {
                        isWin -> { if (!Win32Native.suspend(false)) return@withContext ToolResult.fail("Sleep request denied") }
                        isMac -> ProcessBuilder("pmset", "sleepnow").start()
                        else -> ProcessBuilder("systemctl", "suspend").start()
                    }
                    ToolResult.ok("Sleep requested")
                }
                "logout" -> {
                    when {
                        isWin -> { if (!Win32Native.logout()) return@withContext ToolResult.fail("Logout request denied") }
                        isMac -> ProcessBuilder("osascript", "-e",
                            "tell app \"System Events\" to log out").start()
                        else -> ProcessBuilder("loginctl", "terminate-user", "").start()
                    }
                    ToolResult.ok("Logout requested")
                }
                "cancel" -> {
                    if (!isWin) return@withContext ToolResult.fail("Cancel is Windows-only")
                    if (!Win32Native.abortShutdown()) return@withContext ToolResult.fail("Failed to cancel shutdown")
                    ToolResult.ok("Cancelled scheduled shutdown/reboot")
                }
                else -> ToolResult.fail("action must be shutdown / reboot / hibernate / sleep / logout / cancel")
            }
        } catch (e: Exception) { ToolResult.fail("Power operation failed: ${e.message}") }
    }

    private fun doNotify(args: JSONObject): ToolResult {
        val title = args.strOr("title", "FurAgent").ifBlank { "FurAgent" }
        val content = args.str("content")
        if (content.isBlank()) return ToolResult.fail("content is required")
        DesktopNotifier.notify(title, content)
        return ToolResult.ok("Notification sent: $title")
    }

    /** 窗口置顶 / 透明度：JNA 原生，之前完全缺失的能力。 */
    private fun windowJna(args: JSONObject): ToolResult {
        if (!Win32Native.isAvailable) {
            return ToolResult.fail("JNA unavailable: ${Win32Native.lastError() ?: "unknown reason"}")
        }
        val action = args.str("action").lowercase()
        val match = args.str("match")
        if (match.isBlank()) return ToolResult.fail("match is required (window title substring)")
        val hwnd = Win32Native.findWindowByTitle(match)
            ?: return ToolResult.fail("No visible window whose title contains '$match'")
        val title = Win32Native.windowTitle(hwnd)
        val ok = if (action == "always_on_top") {
            Win32Native.setAlwaysOnTop(hwnd, args.optBoolean("on_top", true))
        } else {
            Win32Native.setWindowOpacity(hwnd, args.intIn("alpha", 200, 0, 255))
        }
        return if (ok) ToolResult.ok("Executed $action on window '$title'")
        else ToolResult.fail("Failed to execute $action on window '$title'")
    }

    // 窗口控制

    private suspend fun doWindowControl(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val action = args.str("action").lowercase()
        val match = args.str("match")
        when {
            isWin -> windowControlWindows(action, match)
            isMac -> windowControlMac(action, match)
            else -> windowControlLinux(action, match)
        }
    }

    private fun windowControlWindows(action: String, match: String): ToolResult {
        if (!Win32Native.isAvailable) {
            return ToolResult.fail("JNA unavailable: ${Win32Native.lastError() ?: "unknown reason"}")
        }
        if (action == "list") {
            val windows = Win32Native.listWindows()
            if (windows.isEmpty()) return ToolResult.ok("No visible windows")
            val sb = StringBuilder("当前窗口（${windows.size} 个）：\n")
            windows.take(100).forEach {
                sb.append("  ${it.title}  [${it.className}]\n")
            }
            if (windows.size > 100) sb.append("  ...(${windows.size - 100} more)\n")
            return ToolResult.ok(sb.toString().trimEnd())
        }
        if (match.isBlank()) return ToolResult.fail("match is required except for list")

        // 用与 windowJna 相同的标题匹配，但支持更多动作。
        val hwnd = Win32Native.findWindowByTitle(match)
            ?: return ToolResult.fail("No visible window whose title contains '$match'")
        val title = Win32Native.windowTitle(hwnd)
        val ok = when (action) {
            "activate" -> Win32Native.activateWindow(hwnd)
            "minimize" -> Win32Native.minimizeWindow(hwnd)
            "maximize" -> Win32Native.maximizeWindow(hwnd)
            "close" -> Win32Native.closeWindow(hwnd)
            else -> return ToolResult.fail("Unsupported action: $action")
        }
        return if (ok) ToolResult.ok("Executed: $action $title")
        else ToolResult.fail("Failed: $action $title")
    }

    private fun windowControlMac(action: String, match: String): ToolResult {
        if (action == "list") {
            val out = runProcess(listOf("osascript", "-e",
                "tell application \"System Events\" to get name of every process whose background only is false"), 10)
                ?: return ToolResult.fail("Enumeration failed")
            return ToolResult.ok("Current apps:\n$out")
        }
        if (match.isBlank()) return ToolResult.fail("match is required except for list")
        val esc = match.replace("\"", "\\\"")
        val script = when (action) {
            "activate" -> "tell application \"$esc\" to activate"
            "close" -> "tell application \"$esc\" to quit"
            "minimize" -> "tell application \"$esc\" to set miniaturized of window 1 to true"
            else -> return ToolResult.fail("Unsupported on macOS: $action")
        }
        runProcess(listOf("osascript", "-e", script), 8)
        return ToolResult.ok("Executed: $action $match")
    }

    private fun windowControlLinux(action: String, match: String): ToolResult {
        if (action == "list") {
            val out = runProcess(listOf("wmctrl", "-l"), 8) ?: return ToolResult.fail("wmctrl is not installed")
            return ToolResult.ok("Current windows:\n$out")
        }
        if (match.isBlank()) return ToolResult.fail("match is required except for list")
        val cmd = when (action) {
            "activate" -> listOf("wmctrl", "-a", match)
            "close" -> listOf("wmctrl", "-c", match)
            "minimize" -> return ToolResult.fail("wmctrl does not support minimize")
            "maximize" -> listOf("wmctrl", "-r", match, "-b", "add,maximized_vert,maximized_horz")
            else -> return ToolResult.fail("Unsupported action: $action")
        }
        runProcess(cmd, 8) ?: return ToolResult.fail("Execution failed")
        return ToolResult.ok("Executed: $action $match")
    }


    // 系统信息

    private suspend fun systemInfo(): ToolResult = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        try {
            sb.append("=== System ===\n")
            sb.append("OS: ").append(System.getProperty("os.name"))
                .append(" ").append(System.getProperty("os.version"))
                .append(" (").append(System.getProperty("os.arch")).append(")\n")
            sb.append("User: ").append(System.getProperty("user.name")).append("\n")
            sb.append("Host: ").append(getHostname()).append("\n")

            sb.append("\n=== CPU ===\n")
            sb.append(getCpuInfo())

            sb.append("\n=== Memory ===\n")
            sb.append(getMemoryInfo())

            sb.append("\n=== GPU ===\n")
            sb.append(getGpuInfo())

            sb.append("\n=== Motherboard ===\n")
            sb.append(getMotherboardInfo())

            sb.append("\n=== Disk ===\n")
            sb.append(getDiskInfo())
        } catch (e: Exception) {
            sb.append("\nRead error: ${e.message}")
        }
        ToolResult.ok(sb.toString().trim())
    }

    private fun getHostname(): String = try {
        java.net.InetAddress.getLocalHost().hostName
    } catch (_: Exception) { "unknown" }

    private fun getCpuInfo(): String {
        val sb = StringBuilder()
        val cores = Runtime.getRuntime().availableProcessors()
        sb.append("Cores: ").append(cores).append("\n")

        val model = when {
            isWin -> Win32Native.registryGetString(
                WinReg.HKEY_LOCAL_MACHINE,
                "HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0",
                "ProcessorNameString",
            )?.trim()
            isMac -> runProcess(listOf("sysctl", "-n", "machdep.cpu.brand_string"), 5)?.trim()
            else -> runProcess(listOf("sh", "-c",
                "grep -m1 'model name' /proc/cpuinfo | cut -d: -f2"), 5)?.trim()
        }
        if (!model.isNullOrBlank()) sb.append("Model: ").append(model).append("\n")

        val usage = getCpuUsagePercent()
        if (usage != null) {
            sb.append("Current usage: ").append(String.format(Locale.US, "%.1f%%", usage)).append("\n")
        }
        return sb.toString()
    }

    private fun getCpuUsagePercent(): Double? {
        return try {
            val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
            val cls = Class.forName("com.sun.management.OperatingSystemMXBean")
            val method = cls.getMethod("getCpuLoad")
            val v = method.invoke(osBean) as? Double ?: return null
            if (v.isNaN() || v < 0) null else v * 100.0
        } catch (_: Throwable) { null }
    }

    private fun getMemoryInfo(): String {
        val sb = StringBuilder()
        try {
            val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
            val cls = Class.forName("com.sun.management.OperatingSystemMXBean")

            val totalMem = try {
                cls.getMethod("getTotalMemorySize").invoke(osBean) as? Long
            } catch (_: Throwable) { null }
            val freeMem = try {
                cls.getMethod("getFreeMemorySize").invoke(osBean) as? Long
            } catch (_: Throwable) { null }
            val committed = try {
                cls.getMethod("getCommittedVirtualMemorySize").invoke(osBean) as? Long
            } catch (_: Throwable) { null }

            if (totalMem != null && totalMem > 0) {
                sb.append("Total physical memory: ").append(formatFileSize(totalMem)).append("\n")
                if (freeMem != null) {
                    val used = totalMem - freeMem
                    val pct = used * 100.0 / totalMem
                    sb.append("Used: ").append(formatFileSize(used))
                        .append("（").append(String.format(Locale.US, "%.1f%%", pct)).append("）\n")
                    sb.append("Free: ").append(formatFileSize(freeMem)).append("\n")
                }
            }
            if (committed != null && committed > 0) {
                sb.append("Committed virtual memory: ").append(formatFileSize(committed)).append("\n")
            }
        } catch (e: Throwable) {
            sb.append("(Failed to read memory info: ${e.message})\n")
        }
        return sb.toString()
    }

    private suspend fun getGpuInfo(): String {
        val sb = StringBuilder()
        try {
            when {
                isWin -> {
                    val out = runPowerShell(
                        "Get-CimInstance Win32_VideoController | Select-Object Name,AdapterRAM,DriverVersion | Format-List",
                        15
                    )
                    if (!out.isNullOrBlank()) sb.append(out.trim()).append("\n")
                    else sb.append("(GPU info unavailable)\n")
                }
                isMac -> {
                    val out = runProcess(listOf("sh", "-c",
                        "system_profiler SPDisplaysDataType | grep -E 'Chipset Model|VRAM|Vendor'"), 15)
                    if (!out.isNullOrBlank()) sb.append(out.trim()).append("\n")
                    else sb.append("(GPU info unavailable)\n")
                }
                else -> {
                    val out = runProcess(listOf("sh", "-c",
                        "lspci 2>/dev/null | grep -iE 'vga|3d|display'"), 8)
                    if (!out.isNullOrBlank()) sb.append(out.trim()).append("\n")
                    else sb.append("(GPU info unavailable)\n")
                }
            }
        } catch (e: Throwable) {
            sb.append("(Failed to read GPU info: ${e.message})\n")
        }
        return sb.toString()
    }

    private suspend fun getMotherboardInfo(): String {
        val sb = StringBuilder()
        try {
            when {
                isWin -> {
                    val out = runPowerShell(
                        "Get-CimInstance Win32_BaseBoard | Select-Object Manufacturer,Product,SerialNumber | Format-List",
                        10
                    )
                    if (!out.isNullOrBlank()) sb.append(out.trim()).append("\n")
                    else sb.append("(Motherboard info unavailable)\n")
                }
                isMac -> {
                    val out = runProcess(listOf("sh", "-c",
                        "system_profiler SPHardwareDataType | grep -E 'Model Identifier|Chip|Serial'"), 15)
                    if (!out.isNullOrBlank()) sb.append(out.trim()).append("\n")
                    else sb.append("(Motherboard info unavailable)\n")
                }
                else -> {
                    val out = runProcess(listOf("sh", "-c",
                        "cat /sys/devices/virtual/dmi/id/board_vendor /sys/devices/virtual/dmi/id/board_name 2>/dev/null"), 5)
                    if (!out.isNullOrBlank()) sb.append(out.trim()).append("\n")
                    else sb.append("(Motherboard info unavailable)\n")
                }
            }
        } catch (e: Throwable) {
            sb.append("(Failed to read motherboard info: ${e.message})\n")
        }
        return sb.toString()
    }

    private fun getDiskInfo(): String {
        val sb = StringBuilder()
        try {
            File.listRoots().forEach { root ->
                val total = root.totalSpace
                val free = root.usableSpace
                val used = total - free
                if (total > 0) {
                    sb.append(root.absolutePath)
                        .append(" total ").append(formatFileSize(total))
                        .append(" · used ").append(formatFileSize(used))
                        .append(" · free ").append(formatFileSize(free))
                        .append("\n")
                }
            }
        } catch (_: Exception) { }
        return sb.toString().ifBlank { "(no disk info)\n" }
    }

    // PowerShell / Process 辅助

    /**
     * 固定名脚本文件（~/.furagent/temp/furagent_sys.ps1）。
     *
     * 为什么要固定名
     * 旧实现用 File.createTempFile("furagent_", ".ps1")，落在系统 %TEMP%，
     * TempCleaner 根本不扫那个目录，导致 PS 脚本永远残留。
     */
    private val psLock = Mutex()
    private val psScriptFile: File by lazy {
        File(DesktopPaths.tempDir(), "furagent_sys.ps1")
    }

    /**
     * 执行 PowerShell 脚本。
     *
     * 用 Mutex 而非 synchronized：synchronized 会阻塞线程，在协程里
     * 卡住调度器（Dispatchers.IO 线程池被占满时整个 Agent 循环停摆）。
     * Mutex 挂起协程而不占线程。
     *
     * 串行是必须的：所有调用共用一个 psScriptFile，并发写会互相覆盖。
     */
    private suspend fun runPowerShell(script: String, timeoutSec: Int): String? {
        if (!isWin) return null
        return psLock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    psScriptFile.parentFile?.mkdirs()
                    psScriptFile.outputStream().use { out ->
                        out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                        out.write(("[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\r\n$script").toByteArray(Charsets.UTF_8))
                    }
                    try {
                        val p = ProcessBuilder(
                            "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                            "-File", psScriptFile.absolutePath
                        ).redirectErrorStream(true).start()
                        val finished = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
                        if (!finished) { p.destroyForcibly(); return@withContext null }
                        p.inputStream.bufferedReader(Charsets.UTF_8).readText()
                    } finally {
                        try { psScriptFile.delete() } catch (_: Exception) { }
                    }
                } catch (_: Exception) { null }
            }
        }
    }

    private fun runProcess(cmd: List<String>, timeoutSec: Int): String? {
        return try {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val finished = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) { p.destroyForcibly(); return null }
            p.inputStream.bufferedReader().readText()
        } catch (_: Exception) { null }
    }
}