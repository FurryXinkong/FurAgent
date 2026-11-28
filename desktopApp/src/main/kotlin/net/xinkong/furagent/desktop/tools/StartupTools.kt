package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.startup.DesktopStartupRunner
import net.xinkong.furagent.shared.startup.StartupToolsCore
import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONObject

/** 启动项管理工具（桌面薄壳）：逻辑全在 shared StartupToolsCore。 */
object StartupTools {
    data class ToolDef(
        val name: String, val displayName: String,
        val description: String, val paramsSchema: String
    )

    val TOOLS = listOf(
        ToolDef(
            name = StartupToolsCore.TOOL_NAME,
            displayName = "启动项",
            description = StartupToolsCore.TOOL_DESCRIPTION,
            paramsSchema = StartupToolsCore.PARAMS_SCHEMA
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != StartupToolsCore.TOOL_NAME) return null
        StartupToolsCore.runNow = { _, item ->
            val r = DesktopStartupRunner.runNow(item)
            r.ok to r.output
        }
        val text = StartupToolsCore.execute(DesktopPaths.dataDir(), args)
        return if (text.startsWith("FAILED：")) ToolResult.fail(text.removePrefix("FAILED："))
               else ToolResult.ok(text.removePrefix("OK："))
    }
}
