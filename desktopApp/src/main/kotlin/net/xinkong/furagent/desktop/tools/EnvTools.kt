package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.desktop.system.EnvDetector
import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONObject

/**
 * 环境查询工具（`env`）：让 AI 知道用户机器上装了什么开发工具、路径在哪，
 * 并在用户同意后帮忙安装缺失的工具。只桌面端提供（Android 无本地开发环境）。
 *
 * 所有给 AI 的文本均为英文（项目协议约定）。
 */
object EnvTools {

    const val TOOL_NAME = "env"

    val TOOLS = listOf(
        ToolDef(
            name = TOOL_NAME,
            displayName = "Environment",
            description = "Discover development tools installed on the user's machine and install missing ones. " +
                    "Use this when you need to know whether Java/JDK, Node, Python, pip, uv, Git, .NET, Go, Rust, GCC, " +
                    "CMake, Maven, Gradle, Docker, PHP, Ruby, PowerShell or ffmpeg is available, and where its executable lives. " +
                    "op=list returns all detected tools (only installed ones are shown); " +
                    "op=find with key returns details including every detected version and path; " +
                    "op=install with key installs a missing tool using the platform package manager (long-running). " +
                    "Multiple installations of one tool (e.g. several JDKs) are all reported. " +
                    "Only call install after the user agrees.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["list","find","install"]},"key":{"type":"string","description":"tool key, e.g. java, node, python, uv, git. See op=list for detected keys."}},"required":["op"]}""",
        )
    )

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String,
    )

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != TOOL_NAME) return null
        return when (args.str("op").lowercase()) {
            "list" -> {
                val detected = EnvDetector.detectedOnly()
                if (detected.isEmpty()) {
                    ToolResult.ok("No development tools detected on this machine.")
                } else {
                    val sb = StringBuilder("Detected development tools (${detected.size}):\n")
                    detected.forEach { s ->
                        sb.append("- ").append(s.key).append(": ").append(s.displayName)
                        if (s.version.isNotBlank()) sb.append(" ").append(s.version)
                        sb.append(" @ ").append(s.path)
                        if (s.installations.size > 1) sb.append(" (").append(s.installations.size).append(" installs)")
                        sb.append("\n")
                    }
                    sb.append("\nUse op=find with a key for full details.")
                    ToolResult.ok(sb.toString().trim())
                }
            }
            "find" -> {
                val key = args.str("key").lowercase()
                if (key.isBlank()) return ToolResult.fail("Missing 'key'")
                val status = EnvDetector.detect(key)
                if (!status.detected) {
                    val def = EnvDetector.TOOLS.firstOrNull { it.key == key }
                    return ToolResult.ok(
                        if (def == null) "Unknown tool key: $key"
                        else "${def.displayName} is not detected. Install command: ${status.installCommand.ifBlank { "(none available)" }}"
                    )
                }
                val sb = StringBuilder("${status.displayName} (${status.key})\n")
                sb.append("description: ${status.description}\n")
                sb.append("installations: ${status.installations.size}\n")
                status.installations.forEachIndexed { i, inst ->
                    sb.append("  [${i + 1}] ${inst.path}\n")
                    sb.append("      version: ${inst.version.ifBlank { "(unknown)" }}  source: ${inst.source}\n")
                }
                ToolResult.ok(sb.toString().trim())
            }
            "install" -> {
                val key = args.str("key").lowercase()
                if (key.isBlank()) return ToolResult.fail("Missing 'key'")
                val def = EnvDetector.TOOLS.firstOrNull { it.key == key }
                    ?: return ToolResult.fail("Unknown tool key: $key")
                val output = StringBuilder()
                val (ok, tail) = EnvDetector.install(key) { line -> output.append(line).append("\n") }
                val full = (output.toString() + tail).takeLast(3000)
                if (ok) ToolResult.ok("Installed ${def.displayName}.\n\n$full")
                else ToolResult.fail("Failed to install ${def.displayName}.\n\n$full")
            }
            else -> ToolResult.fail("Unknown op. Use list / find / install")
        }
    }
}
