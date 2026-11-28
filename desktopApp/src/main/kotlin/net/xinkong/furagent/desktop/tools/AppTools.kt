package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.intIn
import net.xinkong.furagent.shared.util.lower

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.desktop.system.DesktopPlatform

import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.desktop.system.native.Win32Native
import com.sun.jna.platform.win32.WinReg
import org.json.JSONObject
import java.io.File
import java.util.*

/**
 * 应用管理工具（apps）。
 * 从原 SystemIntegrationTools 拆出。
 */
object AppTools {

    data class ToolDef(
        val name: String, val displayName: String,
        val description: String, val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            "apps", "应用",
            "应用管理。op=list 列出电脑上已安装的图形应用（可 keyword 过滤，limit 控制数量）；op=open 打开应用/文件/文件夹/URL（path，可选 args）。",
            """{"type":"object","properties":{"op":{"type":"string","enum":["list","open"]},"keyword":{"type":"string"},"limit":{"type":"integer"},"path":{"type":"string"},"args":{"type":"string"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    private val isWin: Boolean get() = DesktopPlatform.isWindows
    private val isMac: Boolean get() = DesktopPlatform.isMac

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != "apps") return null
        val op = args.str("op").lowercase()
        return when (op) {
            "list" -> doListApps(args)
            "open" -> doOpenApp(args)
            else -> ToolResult.fail("op 只能是 list / open")
        }
    }

    private suspend fun doListApps(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val keyword = args.str("keyword")
        val limit = args.intIn("limit", 100, 1, 500)
        data class AppEntry(val name: String, val path: String)
        val found = mutableListOf<AppEntry>()
        var scanError: String? = null

        try {
            when {
                isWin -> {
                    // 注册表 Uninstall 键是权威来源：含 DisplayName 与真实安装路径，
                    // 补上 .lnk 扫描漏掉的"无快捷方式"应用。JNA 不可用则退回 .lnk 扫描。
                    if (Win32Native.isAvailable) {
                        for (root in listOf(WinReg.HKEY_LOCAL_MACHINE, WinReg.HKEY_CURRENT_USER)) {
                            for (hive in listOf(
                                "SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall",
                                "SOFTWARE\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall",
                            )) {
                                for (sub in Win32Native.registryGetKeys(root, hive)) {
                                    val key = "$hive\\$sub"
                                    val name = Win32Native.registryGetString(root, key, "DisplayName") ?: continue
                                    if (name.isBlank() || name.startsWith("@")) continue
                                    if (Win32Native.registryGetInt(root, key, "SystemComponent") == 1) continue
                                    val icon = Win32Native.registryGetString(root, key, "DisplayIcon") ?: ""
                                    val install = Win32Native.registryGetString(root, key, "InstallLocation") ?: ""
                                    val path = install.ifBlank { icon.substringBefore(",", icon) }
                                    if (keyword.isBlank() || name.contains(keyword, true))
                                        found.add(AppEntry(name, path))
                                }
                            }
                        }
                        // App Paths：覆盖命令行可启动但无 Uninstall 键的程序。
                        for (root in listOf(WinReg.HKEY_LOCAL_MACHINE, WinReg.HKEY_CURRENT_USER)) {
                            val hive = "SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths"
                            for (sub in Win32Native.registryGetKeys(root, hive)) {
                                val name = sub.substringBefore(".exe")
                                val path = Win32Native.registryGetString(root, "$hive\\$sub", "") ?: continue
                                if (name.isBlank()) continue
                                if (keyword.isBlank() || name.contains(keyword, true))
                                    found.add(AppEntry(name, path))
                            }
                        }
                    }
                    val dirs = listOf(
                        "C:\\ProgramData\\Microsoft\\Windows\\Start Menu\\Programs",
                        System.getenv("APPDATA") + "\\Microsoft\\Windows\\Start Menu\\Programs"
                    )
                    for (d in dirs) {
                        val dir = File(d)
                        if (!dir.exists()) continue
                        dir.walkTopDown()
                            .filter { it.isFile && it.name.endsWith(".lnk", true) }
                            .take(2000)
                            .forEach { f ->
                                val n = f.nameWithoutExtension
                                if (keyword.isBlank() || n.contains(keyword, true))
                                    found.add(AppEntry(n, f.absolutePath))
                            }
                    }
                }
                isMac -> {
                    val dir = File("/Applications")
                    if (dir.isDirectory) {
                        dir.listFiles()?.forEach { f ->
                            val n = f.nameWithoutExtension
                            if (keyword.isBlank() || n.contains(keyword, true))
                                found.add(AppEntry(n, f.absolutePath))
                        }
                    }
                }
                else -> {
                    val dirs = listOf(
                        "/usr/share/applications",
                        "/usr/local/share/applications",
                        System.getProperty("user.home") + "/.local/share/applications"
                    )
                    for (d in dirs) {
                        val dir = File(d)
                        if (!dir.isDirectory) continue
                        dir.listFiles()?.filter { it.name.endsWith(".desktop") }?.forEach { f ->
                            val lines = f.readLines()
                            val nameLine = lines.firstOrNull { it.startsWith("Name=") }
                            val execLine = lines.firstOrNull { it.startsWith("Exec=") }
                            val n = nameLine?.removePrefix("Name=")?.trim() ?: f.nameWithoutExtension
                            val exec = execLine?.removePrefix("Exec=")?.trim()?.substringBefore(" ") ?: ""
                            if (keyword.isBlank() || n.contains(keyword, true))
                                found.add(AppEntry(n, exec))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            scanError = "${e.describe}"
        }

        val uniq = found.distinctBy { it.name.lowercase() }.sortedBy { it.name.lowercase() }
        if (uniq.isEmpty()) return@withContext ToolResult.ok(buildString {
            append(if (keyword.isBlank()) "未找到已安装的图形应用" else "未找到匹配 \"$keyword\" 的应用")
            // 扫描抛错却报「没装应用」会骗过 AI：必须把失败原因带出来。
            if (scanError != null) append("（扫描失败：$scanError，结果可能不完整）")
        })
        val shown = uniq.take(limit)
        val sb = StringBuilder("共 ${uniq.size} 个应用，显示前 ${shown.size} 个：\n\n")
        shown.forEach { sb.append("${it.name}  ->  ${it.path}\n") }
        if (uniq.size > shown.size) sb.append("\n...(还有 ${uniq.size - shown.size} 个未显示)")
        ToolResult.ok(sb.toString())
    }

    private suspend fun doOpenApp(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val path = args.str("path")
        val extraArgs = args.str("args")
        if (path.isBlank()) return@withContext ToolResult.fail("未提供 path")
        try {
            when {
                isWin -> {
                    if (Win32Native.isAvailable) {
                        if (!Win32Native.shellExecute(path, extraArgs))
                            return@withContext ToolResult.fail("打开失败：$path（ShellExecuteEx 拒绝）")
                    } else {
                        // JNA 不可用时退回原命令方式。
                        if (extraArgs.isNotBlank())
                            ProcessBuilder("cmd.exe", "/c", "start", "\"\"", "\"$path\"", extraArgs).start()
                        else ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", path).start()
                    }
                }
                isMac -> if (extraArgs.isNotBlank())
                    ProcessBuilder("open", "-a", path, "--args", extraArgs).start()
                else ProcessBuilder("open", path).start()
                else -> ProcessBuilder("xdg-open", path).start()
            }
            ToolResult.ok("已打开：$path")
        } catch (e: Exception) { ToolResult.fail("打开失败：${e.message}") }
    }
}