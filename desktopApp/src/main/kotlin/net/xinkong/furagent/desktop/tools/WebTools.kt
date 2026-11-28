package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.WebToolExecutor
import org.json.JSONObject

/**
 * 联网搜索工具（web）。
 * 双端共用 shared 的 WebSearchEngine，桌面端只需提供工具入口。
 */
object WebTools {

    data class ToolDef(
        val name: String, val displayName: String,
        val description: String, val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            "web", "联网",
            "联网工具。op=search 搜索（最多 8 条结果，可 page 翻页；可选 engine=bing/baidu/360 指定搜索源，不填按 360→百度→必应 顺序自动回退）；op=fetch 抓取指定 URL 的网页正文（可 max_length 控制长度，默认 8000，支持传 selector 用 CSS 选择器精准提取网页节点）；op=research 对主题做深度调研（query 传调研主题）。用户提供 URL 且要求总结或查看内容时，直接用 fetch 抓正文，不要只依赖搜索摘要。",
            """{"type":"object","properties":{"op":{"type":"string","enum":["search","fetch","research"]},"query":{"type":"string"},"page":{"type":"integer"},"engine":{"type":"string","enum":["bing","baidu","360"]},"url":{"type":"string"},"max_length":{"type":"integer"},"selector":{"type":"string","description":"For op=fetch, a CSS selector to precisely extract web page nodes"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != "web") return null
        return wrapResult(WebToolExecutor.execute(args))
    }

    private fun wrapResult(out: String): ToolResult {
        return if (out.startsWith("失败")) {
            ToolResult.fail(out.removePrefix("失败："))
        } else {
            ToolResult.ok(out)
        }
    }
}