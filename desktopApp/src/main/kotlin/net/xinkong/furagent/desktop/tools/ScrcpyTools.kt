package net.xinkong.furagent.desktop.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.core.DesktopConfirmation
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.desktop.data.ScrcpyProfile
import net.xinkong.furagent.desktop.data.ScrcpyPortStore
import net.xinkong.furagent.desktop.data.ScrcpySettingsStore
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.desktop.system.native.NativeSubprocess
import net.xinkong.furagent.desktop.system.native.ScrcpyLocator
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.intIn
import net.xinkong.furagent.shared.util.lower
import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import org.json.JSONArray
import org.json.JSONObject

/**
 * scrcpy 的 Java 壳工具。
 *
 * scrcpy 是 Genymobile 的开源项目，Apache License 2.0。本工具只调用外部 scrcpy.exe，
 * 不修改、不捆绑其代码，启动的是独立子进程——即使 scrcpy 原生层崩溃也不会拖垮 FurAgent。
 *
 * 与 JNA in-process 直调的区别：这里走 [NativeSubprocess]，进程隔离是真正的崩溃边界。
 */
object ScrcpyTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "scrcpy",
            displayName = "手机投屏",
            description = "Control Android screen mirroring via scrcpy (Apache 2.0, runs as an isolated child process). " +
                    "op=start mirrors a device (options: serial, max_size, video_bit_rate, no_audio, always_on_top, " +
                    "turn_screen_off, stay_awake, tcpip, record, no_control, window_title; optional extra_args accepts only " +
                    "a whitelisted set of scrcpy CLI flags); op=stop terminates a session (id or all); " +
                    "op=status lists running sessions; op=devices lists ADB devices; op=info reports scrcpy location/version. " +
                    "Requires scrcpy.exe on PATH or placed in resources/windows-x64/scrcpy/, or configured in config/scrcpy.json.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["start","stop","status","devices","info"]},"id":{"type":"string"},"serial":{"type":"string"},"max_size":{"type":"integer"},"video_bit_rate":{"type":"string"},"no_audio":{"type":"boolean"},"always_on_top":{"type":"boolean"},"turn_screen_off":{"type":"boolean"},"stay_awake":{"type":"boolean"},"tcpip":{"type":"string"},"record":{"type":"string"},"no_control":{"type":"boolean"},"window_title":{"type":"string"},"extra_args":{"type":"string"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    /** 只放行这些 scrcpy 参数，避免 AI 拼出任意命令行。 */
    private val ALLOWED_EXTRA_FLAGS = setOf(
        "--max-fps", "--video-codec", "--audio-codec", "--hwdec", "--no-window",
        "--show-touches", "--disable-screensaver", "--fullscreen", "--borderless",
        "--rotation", "--crop", "--scid", "--display-id", "--new-display", "--start-app",
        "--keyboard", "--mouse", "--gamepad", "--print-fps", "--pause-on-exit"
    )

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name !in NAMES) return null
        return when (args.lower("op")) {
            "start" -> start(args)
            "stop" -> stop(args)
            "status" -> status()
            "devices" -> devices()
            "info" -> info()
            else -> ToolResult.fail("scrcpy: unknown op. Use start/stop/status/devices/info.")
        }
    }

    /** 把内置 FurAgent 图标交给 scrcpy 的 SDL 窗口使用。 */
    private fun iconEnv(): Map<String, String> {
        return try {
            val stream = javaClass.classLoader.getResourceAsStream("furagent-window.png") ?: return emptyMap()
            val dir = java.io.File(DesktopPaths.configDir(), "scrcpy-icon").apply { mkdirs() }
            java.io.File(dir, "scrcpy.png").outputStream().use { stream.copyTo(it) }
            mapOf("SCRCPY_ICON_DIR" to dir.absolutePath)
        } catch (_: Exception) { emptyMap() }
    }

    /** 解析 `adb mdns services` 输出：名称  _adb._tcp  IP  端口。 */
    internal fun parseMdnsServices(text: String): List<Pair<String, Int>> =
        Regex("""(\S+)\s+_adb\._tcp\s+(\S+)\s+(\d{1,5})""")
            .findAll(text)
            .mapNotNull { m ->
                val port = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
                if (port in 1..65535) m.groupValues[2] to port else null
            }
            .toList()

    /** 优先取与桥接 IP 一致的记录，避免连到同网段其它设备。 */
    private suspend fun discoverAdbTarget(adb: java.io.File, fallbackIp: String): Pair<String, Int>? {
        withContext(Dispatchers.IO) {
            NativeSubprocess.run(listOf(adb.absolutePath, "start-server"), timeoutSec = 10)
        }
        val result = withContext(Dispatchers.IO) {
            NativeSubprocess.run(listOf(adb.absolutePath, "mdns", "services"), timeoutSec = 20)
        }
        val services = parseMdnsServices(listOf(result.stdout, result.stderr).joinToString("\n"))
        return services.firstOrNull { it.first == fallbackIp } ?: services.firstOrNull()
    }

    /**
     * 从 FurAgent 内置网络已连接的设备发起 WiFi 投屏。
     *
     * 设备 IP 由内置 Bridge 的 WS 远端地址解析（PhoneTools.clientHost），用户无需手输；
     * 但仍需经 adb：scrcpy 的 video/control socket 建立在 adb tunnel 上，没有无 adb 模式。
     * 首次 WiFi 连接要求手机已开无线调试，或曾用 USB 执行过 `adb tcpip 5555`。
     *
     * @param clientId 状态面板里设备的 bridge client id
     * @param port adb 连接端口；0 表示自动通过 `adb mdns services` 发现
     *             （Android 11+ 无线调试会广播 _adb._tcp，端口是动态的）。
     */
    suspend fun mirrorByClient(
        clientId: String,
        port: Int = 0,
        profile: ScrcpyProfile = ScrcpySettingsStore.load()
    ): ToolResult {
        val ip = PhoneTools.clientHost(clientId)
            ?: return ToolResult.fail("Cannot resolve device IP from the connected bridge client.")
        val located = ScrcpyLocator.locate()
            ?: return ToolResult.fail("scrcpy not found. Install it from https://github.com/Genymobile/scrcpy/releases.")
        val adb = ScrcpyLocator.adb(located)
            ?: return ToolResult.fail("adb not found next to scrcpy or on PATH.")

        val discovered = if (port in 1..65535) null else discoverAdbTarget(adb, ip)
        val remembered = ScrcpyPortStore.load()[ip]
        val actualPort = discovered?.second
            ?: if (port in 1..65535) port
            else remembered ?: profile.fallbackPort.takeIf { it in 1..65535 } ?: 5555
        val target = "$ip:$actualPort"
        val conn = withContext(Dispatchers.IO) {
            NativeSubprocess.run(listOf(adb.absolutePath, "connect", target), timeoutSec = 10)
        }
        val connOut = listOf(conn.stdout, conn.stderr).filter { it.isNotBlank() }.joinToString(" ").trim()
        val connected = conn.exitCode == 0 &&
                connOut.contains("connected", ignoreCase = true) &&
                !connOut.contains("failed", ignoreCase = true)
        if (connected) ScrcpyPortStore.remember(ip, actualPort)
        if (!connected) {
            return ToolResult.fail(
                "adb connect $target failed: $connOut\n" +
                        "Auto-discovery via 'adb mdns services' found no _adb._tcp service for this device. " +
                        "Run 'adb tcpip 5555' over USB once, or enable Wireless debugging " +
                        "(the IP:port in 'Pair device with pairing code' is a pairing port and cannot be used here)."
            )
        }

        // UI 按钮点击本身就是明确意图，不再二次弹确认（避免模态打扰）。
        val id = NativeSubprocess.nextId("scrcpy")
        val title = Localization.t("ui.mirror_window_title")
        val args = JSONObject().apply {
            put("tcpip", target)
            put("max_size", profile.maxSize)
            put("max_fps", profile.maxFps)
            if (profile.videoBitRate.isNotBlank()) put("video_bit_rate", profile.videoBitRate)
            put("turn_screen_off", profile.turnScreenOff)
            put("stay_awake", profile.stayAwake)
            put("no_audio", profile.noAudio)
        }
        val cmd = buildCommand(located.exe.absolutePath, args, title)
        val handle = try {
            NativeSubprocess.start(id, cmd, workDir = located.exe.parentFile, env = iconEnv())
        } catch (e: Exception) {
            return ToolResult.fail("scrcpy start failed: ${e.message}")
        }
        return ToolResult.ok(
            "Mirroring $target (device ${clientId.take(8)}). id=$id pid=${handle.pid()}\n" +
                    "Use scrcpy op=stop id=$id to stop."
        )
    }

    private suspend fun start(args: JSONObject): ToolResult {
        val located = ScrcpyLocator.locate()
            ?: return ToolResult.fail(
                "scrcpy not found. Install scrcpy from https://github.com/Genymobile/scrcpy/releases and " +
                        "put scrcpy.exe on PATH or in resources/windows-x64/scrcpy/, or set path in config/scrcpy.json."
            )

        val id = NativeSubprocess.nextId("scrcpy")
        val title = args.strOr("window_title", Localization.t("ui.mirror_window_title"))
        val cmd = buildCommand(located.exe.absolutePath, args, title)

        if (DesktopSettingsHolder.current.requireConfirmPython) {
            val approved = DesktopConfirmation.request(
                "启动手机投屏确认",
                "AI 请求启动 scrcpy（独立子进程）：\n${cmd.joinToString(" ")}\n\n二进制：${located.exe.absolutePath}"
            )
            if (!approved) return ToolResult.fail("User rejected starting scrcpy")
        }

        val handle = try {
            NativeSubprocess.start(id, cmd, workDir = located.exe.parentFile, env = iconEnv())
        } catch (e: Exception) {
            return ToolResult.fail("scrcpy start failed: ${e.message}")
        }
        return ToolResult.ok(
            "scrcpy started. id=$id pid=${handle.pid()} version=${located.version}\n" +
                    "command: ${cmd.joinToString(" ")}\n" +
                    "Use scrcpy op=stop id=$id to terminate."
        )
    }

    private fun stop(args: JSONObject): ToolResult {
        val id = args.str("id")
        if (id == "all" || id.isBlank()) {
            val n = NativeSubprocess.all().count { it.id.startsWith("scrcpy-") }
            NativeSubprocess.all().filter { it.id.startsWith("scrcpy-") }.forEach { NativeSubprocess.stop(it.id) }
            return ToolResult.ok("Stopped $n scrcpy session(s).")
        }
        if (!NativeSubprocess.all().any { it.id == id }) {
            return ToolResult.fail("No scrcpy session with id=$id")
        }
        NativeSubprocess.stop(id)
        return ToolResult.ok("Stopped scrcpy session id=$id.")
    }

    private fun status(): ToolResult {
        val sessions = NativeSubprocess.all().filter { it.id.startsWith("scrcpy-") }
        if (sessions.isEmpty()) return ToolResult.ok("No running scrcpy sessions.")
        val sb = StringBuilder("Running scrcpy sessions:\n")
        sessions.forEach { h ->
            sb.append("- id=${h.id} pid=${h.pid()} alive=${h.alive()} ")
            sb.append("elapsed=${h.elapsedMs() / 1000}s ")
            if (h.lastExitCode != null) sb.append("exit=${h.lastExitCode} crash=${h.lastCrash} ")
            sb.append("cmd=${h.command.joinToString(" ")}\n")
        }
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun devices(): ToolResult = withContext(Dispatchers.IO) {
        val located = ScrcpyLocator.locate()
            ?: return@withContext ToolResult.fail("scrcpy not found; cannot locate adb.")
        val adb = ScrcpyLocator.adb(located)
            ?: return@withContext ToolResult.fail("adb not found next to scrcpy or on PATH.")
        val r = NativeSubprocess.run(listOf(adb.absolutePath, "devices", "-l"), timeoutSec = 10)
        if (r.exitCode != 0) {
            return@withContext ToolResult.fail("adb devices failed (exit=${r.exitCode}): ${r.stderr.ifBlank { r.stdout }}")
        }
        val lines = r.stdout.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.size <= 1) return@withContext ToolResult.ok("No ADB devices connected.")
        ToolResult.ok(lines.joinToString("\n"))
    }

    private fun info(): ToolResult {
        val located = ScrcpyLocator.locate()
            ?: return ToolResult.fail("scrcpy not found on PATH, in bundled resources, or in config/scrcpy.json.")
        val adb = ScrcpyLocator.adb(located)
        return ToolResult.ok(
            "scrcpy: ${located.exe.absolutePath}\n" +
                    "version: ${located.version}\n" +
                    "source: ${located.source}\n" +
                    "adb: ${adb?.absolutePath ?: "not found"}\n" +
                    "license: Apache License 2.0 (https://github.com/Genymobile/scrcpy/blob/master/LICENSE)"
        )
    }

    /** 构造 scrcpy 命令行；所有参数都是独立 token，不经 shell 解析。 */
    internal fun buildCommand(exe: String, args: JSONObject, title: String): List<String> {
        val cmd = mutableListOf(exe)
        args.str("serial").takeIf { it.isNotBlank() }?.let { cmd += listOf("--serial", it) }
        val maxSize = args.intIn("max_size", 0, 0, 4096)
        if (maxSize > 0) cmd += listOf("--max-size", maxSize.toString())
        val maxFps = args.optInt("max_fps", 0)
        if (maxFps in 1..240) cmd += listOf("--max-fps", maxFps.toString())
        args.str("video_bit_rate").takeIf { it.isNotBlank() }?.let { cmd += listOf("--video-bit-rate", it) }
        if (args.optBoolean("no_audio", false)) cmd += "--no-audio"
        if (args.optBoolean("always_on_top", false)) cmd += "--always-on-top"
        if (args.optBoolean("turn_screen_off", false)) cmd += "--turn-screen-off"
        if (args.optBoolean("stay_awake", false)) cmd += "--stay-awake"
        if (args.optBoolean("no_control", false)) cmd += "--no-control"
        args.str("tcpip").takeIf { it.isNotBlank() }?.let { cmd += listOf("--tcpip=$it") }
        args.str("record").takeIf { it.isNotBlank() }?.let { cmd += listOf("--record=$it") }
        cmd += "--window-title=$title"

        // extra_args 只接受 --flag value 形态，且 flag 必须在白名单内。
        val extra = args.str("extra_args")
        if (extra.isNotBlank()) {
            val tokens = net.xinkong.furagent.shared.util.CommandLine.parse(extra)
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t !in ALLOWED_EXTRA_FLAGS) break
                cmd += t
                // 白名单里的 flag 都是带值的（--no-window 等无值 flag 不在白名单内）。
                if (i + 1 < tokens.size && !tokens[i + 1].startsWith("--")) {
                    cmd += tokens[i + 1]
                    i++
                }
                i++
            }
        }
        return cmd
    }

    fun shutdownAll() {
        NativeSubprocess.all().filter { it.id.startsWith("scrcpy-") }.forEach { NativeSubprocess.stop(it.id) }
    }
}
