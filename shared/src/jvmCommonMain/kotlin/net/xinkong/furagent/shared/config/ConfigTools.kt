package net.xinkong.furagent.shared.config

import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 配置同步工具（双端共用）。
 *
 * 只提供一个工具名 `config_sync`，不进 CORE（低频操作），
 * AI 需要时用 tool_search 加载完整定义。
 */
object ConfigTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "config_sync",
            displayName = "配置同步",
            description = "Transfer memories / work diaries / knowledge base materials / custom scripts / MCP config between phone and PC." +
                    "op=export 把本机配置打成一个 JSON 包（path 可省略，默认存到 exports/ 下）；" +
                    "op=preview 查看某个配置包内容；" +
                    "op=import 导入（path 必填；默认只做预览，确认无误后必须再传 confirm=true 才真正写入，merge=true 按 id 与时间戳合并、永不覆盖较新数据，改动前自动备份）。" +
                    "op=list 列出本机已有的配置包；op=discover 自动扫描下载 / 桌面 / 文档等常见目录里的配置包；" +
                    "op=history 查看最近的导出 / 导入记录。" +
                    "【双端同步流程】A 端 op=export 得到文件路径 → 用 phone_send_file / pc send_file / 文件传输把该 JSON 发到 B 端 → B 端先 op=discover 找到它，再 op=preview，最后 op=import(confirm=true)。" +
                    "sections 可限定只导出 memory/diary/kb/mcp/scripts 中的几类。" +
                    "注意：配置包可能含 MCP 服务器 headers / token 等凭据，是明文文件，只在你自己的两台设备间传输，不要外发。",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["export","preview","import","list","discover","history"]},"path":{"type":"string","description":"Config bundle path; optional for export"},"confirm":{"type":"boolean","description":"Must be true for import to actually write to disk"},"merge":{"type":"boolean","description":"Defaults to true, merge by id/timestamp; false only fills locally missing files"},"sections":{"type":"array","items":{"type":"string"},"description":"Optional, restrict export categories: memory/diary/kb/mcp/scripts"}},"required":["op"]}"""
        )
    )


    private fun defaultOut(paths: ConfigBundle.Paths): File =
        File(paths.exportsDir, "furagent-bundle-${System.currentTimeMillis()}.json")

    private fun expand(raw: String): File {
        val p = raw.trim()
        return if (p.startsWith("~")) {
            File(System.getProperty("user.home") ?: "", p.removePrefix("~").trimStart('/', '\\'))
        } else File(p)
    }

    /** 双端统一执行入口。device 只用于写进包里的来源标记。 */
    fun execute(name: String, args: JSONObject, paths: ConfigBundle.Paths, device: String): ToolResult? {
        if (name != "config_sync") return null
        // op 是 schema 的 required 字段：漏传时明确报错，不要静默当 list 执行，
        // 否则 AI 以为自己在导出/导入，实际只列了目录还以为成功。
        val op = args.optString("op", "").trim().lowercase()
        if (op.isBlank()) return ToolResult.fail("config_sync 需要 op 参数（export/preview/import/list）")
        return try {
            when (op) {
                "export" -> {
                    val sections = mutableSetOf<String>()
                    val arr: JSONArray? = args.optJSONArray("sections")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val s = arr.optString(i, "").trim().lowercase()
                            if (s.isNotBlank()) sections.add(s)
                        }
                    }
                    val raw = args.optString("path", "").trim()
                    val out = if (raw.isBlank()) defaultOut(paths) else expand(raw)
                    val b = ConfigBundle.export(paths, device, out, sections)
                    val kinds = b.items.groupingBy { it.kind }.eachCount()
                        .entries.joinToString("、") { "${it.key}=${it.value}" }
                    ToolResult.ok(
                        "已导出配置包：${out.absolutePath}\n" +
                                "共 ${b.items.size} 个文件（$kinds），${out.length()} 字节。\n" +
                                "把这个 JSON 文件传到另一端后，用 config_sync(op=preview, path=...) 查看，再 op=import(confirm=true) 合并。\n" +
                                "⚠ 注意：配置包可能包含 MCP 服务器 headers / token 等凭据，属明文文件，只在你自己的两台设备间传输，不要外发。"
                    )
                }
                "preview" -> {
                    val raw = args.optString("path", "").trim()
                    if (raw.isBlank()) ToolResult.fail("op=preview 需要 path（可先用 op=list 查看）")
                    else ToolResult.ok(ConfigBundle.preview(expand(raw)))
                }
                "import" -> {
                    val raw = args.optString("path", "").trim()
                    if (raw.isBlank()) ToolResult.fail("op=import 需要 path（可先用 op=list 查看）")
                    else {
                        val confirm = args.optBoolean("confirm", false)
                        val merge = args.optBoolean("merge", true)
                        val report = ConfigBundle.import(paths, expand(raw), confirm, merge)
                        ToolResult.ok(
                            report.render() +
                                    if (!confirm && (report.added + report.updated) > 0) {
                                        "\n\n确认无误后重跑：config_sync(op=import, path=\"$raw\", confirm=true, merge=$merge)"
                                    } else ""
                        )
                    }
                }
                "discover" -> {
                    val files = ConfigBundle.discover(paths.root)
                    if (files.isEmpty()) ToolResult.ok(
                        "没有在本机常见目录（exports / 下载 / 桌面 / 文档）里找到 FurAgent 配置包。\n" +
                                "请先让另一端 op=export，再把生成的 JSON 传到本机；也可以直接用 op=preview + 绝对路径。"
                    ) else ToolResult.ok(buildString {
                        appendLine("发现 ${files.size} 个配置包（新 → 旧）：")
                        files.take(20).forEach {
                            appendLine("- ${it.absolutePath} (${it.length()} 字节)")
                        }
                        appendLine("用 op=preview(path=...) 查看内容，再 op=import(confirm=true) 合并。")
                    }.trim())
                }
                "history" -> {
                    val lines = ConfigBundle.history(paths.root, 20)
                    if (lines.isEmpty()) ToolResult.ok("还没有导出 / 导入记录。")
                    else ToolResult.ok(buildString {
                        appendLine("最近的配置同步记录（新 → 旧）：")
                        lines.forEach { appendLine("- $it") }
                    }.trim())
                }
                "list" -> {
                    val files = ConfigBundle.listBundles(paths.root)
                    if (files.isEmpty()) ToolResult.ok("本机还没有配置包，先 op=export 生成一个。")
                    else ToolResult.ok(buildString {
                        appendLine("本机配置包（新 → 旧）：")
                        files.take(30).forEach {
                            appendLine("- ${it.absolutePath} (${it.length()} 字节)")
                        }
                    }.trim())
                }
                else -> ToolResult.fail(
                    "op 只能是 export / preview / import / list / discover / history"
                )
            }
        } catch (e: Exception) {
            ToolResult.fail("配置同步失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
