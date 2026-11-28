package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.intIn
import net.xinkong.furagent.shared.util.lower

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.*
import org.json.JSONObject

/**
 * 屏幕控制工具（`ui`）。桌面端实现。
 *
 * 底层走 UiaScreenController，通过 PowerShell 桥接 Windows UI Automation。
 *
 * 不截断
 *  UI 树的文本量本身不大，不设上限。
 */
object ScreenTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String,
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "ui",
            displayName = "屏幕控制",
            description = "Screen control. Directly read and operate the on-screen UI element tree, without relying on screenshots,"  +
                    "Token 消耗低，坐标不受窗口移动影响。底层使用 Windows UI Automation。" +
                    "op=status 查服务状态；op=windows 列出顶层窗口（标题/进程/句柄）；" +
                    "op=target 选择后续操作针对哪个窗口（传 title/pid/class_name/hwnd 之一或组合；不传参数则清除，回到前台窗口）；" +
                    "op=dump 获取 UI 树；op=find 按条件查找元素（AND 语义）；op=action 对元素操作（需 node_id）；" +
                    "op=gesture 手势；op=global 系统动作。各 op 的参数见 parameters。" +
                    "node_id 只在下一次 dump/find 之前有效，UI 变化后需重新获取。" +
                    "Desktop supports these 8 ops: status/windows/target/dump/find/action/gesture/global — query/wait/batch are phone-only and NOT available here. Use dump/find then action instead. First call may take a few hundred ms to warm up." +
                    "UI 树中标记 (invisible) 的元素当前不可见，不要直接对它执行 action。" +
                    "标记 {gN} 表示这几个节点来自同一个被压平的父容器，同一组内节点有并列关系。",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["status","windows","target","dump","find","action","gesture","global"]},"title":{"type":"string","description":"target: window title substring"},"title_exact":{"type":"boolean","description":"target: exact title match"},"pid":{"type":"integer","description":"target: process id"},"class_name":{"type":"string","description":"target: window class substring (also used by find)"},"hwnd":{"type":"string","description":"target: window handle from op=windows"},"max_depth":{"type":"integer"},"max_nodes":{"type":"integer"},"text":{"type":"string"},"text_exact":{"type":"boolean"},"regex":{"type":"string"},"resource_id":{"type":"string"},"clickable":{"type":"boolean"},"editable":{"type":"boolean"},"scrollable":{"type":"boolean"},"enabled":{"type":"boolean"},"max_results":{"type":"integer"},"node_id":{"type":"string","description":"Target node id. Optional: you can locate the target directly with text/resource_id/class_name/regex/clickable etc (must match exactly one node)"},"action":{"type":"string"},"type":{"type":"string"},"x":{"type":"integer"},"y":{"type":"integer"},"start_x":{"type":"integer"},"start_y":{"type":"integer"},"end_x":{"type":"integer"},"end_y":{"type":"integer"},"duration_ms":{"type":"integer"}},"required":["op"]}""",
        ),
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != "ui") return null

        val controller = ScreenControlRegistry.get()
            ?: return ToolResult.fail(
                "屏幕控制不可用：控制器未初始化。可能系统不是 Windows，" +
                        "或 JNA / UIA 组件不可用。"
            )

        if (!controller.isAvailable()) {
            return ToolResult.fail(
                "屏幕控制不可用：JNA 与 UIA 组件均未就绪。" +
                        "请确认系统是 Windows 10+。"
            )
        }

        val op = args.str("op").lowercase()
        return when (op) {
            "status" -> doStatus()
            "windows" -> doWindows(controller)
            "target" -> doTarget(args, controller)
            "dump" -> doDump(args, controller)
            "find" -> doFind(args, controller)
            "action" -> doAction(args, controller)
            "gesture" -> doGesture(args, controller)
            "global" -> doGlobal(args, controller)
            else -> ToolResult.fail("op 只能是 status / dump / find / action / gesture / global（桌面端不支持 query/wait/batch，那是手机端专属；请用 dump/find + action 代替）")
        }
    }

    private fun doStatus(): ToolResult {
        val os = System.getProperty("os.name") + " " + System.getProperty("os.version")
        return ToolResult.ok(
            buildString {
                val jnaInput = net.xinkong.furagent.desktop.system.JnaScreenController.inputByJna
                append("屏幕控制：Windows\n")
                append("系统：$os\n")
                append("输入注入：${if (jnaInput) "JNA 直调（进程内，无需 PowerShell）" else "UIA/PowerShell 降级"}\n")
                append("UI 树：Windows UI Automation（dump / find / action）")
            }
        )
    }

    private suspend fun doWindows(controller: ScreenController): ToolResult {
        val windows = controller.listWindows()
        if (windows.isEmpty()) {
            return ToolResult.ok("No top-level windows found (target selection unavailable on this platform).")
        }
        val sb = StringBuilder("Top-level windows (${windows.size}):\n\n")
        windows.forEach { w ->
            sb.append("hwnd=${w.hwnd}  pid=${w.pid}  process=${w.processName}\n")
            sb.append("  title=${w.title}\n")
            sb.append("  class=${w.className}  visible=${w.visible}\n")
        }
        sb.append("\nUse op=target with hwnd / pid / title / class_name to select one.")
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun doTarget(
        args: JSONObject,
        controller: ScreenController,
    ): ToolResult {
        val target = WindowTarget(
            hwnd = args.str("hwnd"),
            pid = args.optInt("pid", 0),
            title = args.str("title"),
            titleExact = args.optBoolean("title_exact", false),
            className = args.str("class_name"),
        )
        val r = controller.selectTarget(if (target.isEmpty) null else target)
        return if (r.success) ToolResult.ok(r.message.ifBlank { "target set" })
        else ToolResult.fail(r.message)
    }

    private suspend fun doDump(
        args: JSONObject,
        controller: ScreenController,
    ): ToolResult {
        val maxDepth = args.optInt("max_depth", 30)
        val maxNodes = args.optInt("max_nodes", 2000)
        val dump = controller.dumpScreen(maxDepth, maxNodes)
        return ToolResult.ok(UiTreeFormatter.toText(dump))
    }

    /** 从工具参数构造节点查询条件；find 与 action 的免 node_id 定位共用。 */
    private fun buildUiQuery(args: JSONObject): UiQuery = UiQuery(
        text = args.str("text"),
        textExact = args.optBoolean("text_exact", false),
        textRegex = args.str("regex"),
        className = args.str("class_name"),
        resourceId = args.str("resource_id"),
        clickable = args.optBooleanOrNull("clickable"),
        editable = args.optBooleanOrNull("editable"),
        scrollable = args.optBooleanOrNull("scrollable"),
        enabled = args.optBooleanOrNull("enabled"),
        maxResults = args.intIn("max_results", 50, 1, 500),
    )

    private suspend fun doFind(
        args: JSONObject,
        controller: ScreenController,
    ): ToolResult {
        val query = buildUiQuery(args)

        if (query.isEmpty) {
            return ToolResult.fail(
                "至少需要一个查询条件（text / regex / class_name / resource_id / " +
                        "clickable / editable / scrollable / enabled）"
            )
        }

        val results = controller.findNodes(query)
        if (results.isEmpty()) {
            return ToolResult.ok(
                "未找到匹配节点（条件：${UiTreeFormatter.describeQuery(query)}）。\n" +
                        "提示：先用 op=dump 看完整结构，或放宽条件。"
            )
        }

        val sb = StringBuilder()
        sb.append("找到 ${results.size} 个匹配节点（条件：${UiTreeFormatter.describeQuery(query)}）：\n\n")
        results.forEach { sb.append(UiTreeFormatter.describeNode(it)).append("\n") }
        sb.append("\n用 op=action node_id=<上面的 id> 对目标元素操作。")
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun doAction(
        args: JSONObject,
        controller: ScreenController,
    ): ToolResult {
        var nodeId = args.str("node_id")
        // 免 node_id 定位：与手机端一致，直接用 text/resource_id/class_name/clickable 等
        // 条件定位目标节点，省掉 find → action 的一次模型往返。
        // 仅在唯一匹配时自动执行；0 匹配或多匹配都返回提示，让 AI 补条件，避免误点。
        if (nodeId.isBlank()) {
            val query = buildUiQuery(args)
            if (query.isEmpty) {
                return ToolResult.fail(
                    "未提供 node_id，也没有任何定位条件。" +
                            "传 node_id，或提供 text / resource_id / class_name / regex 等条件直接定位。"
                )
            }
            val matches = controller.findNodes(query)
            if (matches.isEmpty()) {
                return ToolResult.fail(
                    "没有节点匹配定位条件（${UiTreeFormatter.describeQuery(query)}）。" +
                            "先用 op=dump 看结构，或放宽条件。"
                )
            }
            if (matches.size > 1) {
                val preview = matches.take(5).joinToString("\n") { UiTreeFormatter.describeNode(it) }
                return ToolResult.fail(
                    "定位条件匹配到 ${matches.size} 个节点，无法唯一定位；请补充条件（text_exact / resource_id / clickable 等）或用 node_id 指定：\n$preview"
                )
            }
            nodeId = matches[0].id
        }

        val actionStr = args.str("action")
        if (actionStr.isBlank()) return ToolResult.fail("未提供 action")

        val action = UiAction.parse(actionStr)
            ?: return ToolResult.fail(
                "未知动作 \"$actionStr\"。可用：${
                    UiAction.entries.joinToString(", ") { it.name.lowercase() }
                }"
            )

        val text = args.str("text")
        if (action == UiAction.SET_TEXT && text.isEmpty()) {
            return ToolResult.fail("SET_TEXT 需要 text 参数")
        }

        val r = controller.performAction(nodeId, action, text)
        return if (r.success) {
            ToolResult.ok(r.message.ifBlank { "已执行 $action" })
        } else {
            ToolResult.fail(r.message)
        }
    }

    private suspend fun doGesture(
        args: JSONObject,
        controller: ScreenController,
    ): ToolResult {
        val type = args.str("type").lowercase()
        if (type !in listOf("tap", "long_press", "swipe")) {
            return ToolResult.fail("type 只能是 tap / long_press / swipe")
        }

        val coords: IntArray = when (type) {
            "swipe" -> {
                val sx = args.optInt("start_x", -1)
                val sy = args.optInt("start_y", -1)
                val ex = args.optInt("end_x", -1)
                val ey = args.optInt("end_y", -1)
                if (sx < 0 || sy < 0 || ex < 0 || ey < 0) {
                    return ToolResult.fail(
                        "swipe 需要 start_x / start_y / end_x / end_y（屏幕像素）"
                    )
                }
                intArrayOf(sx, sy, ex, ey)
            }
            else -> {
                val x = args.optInt("x", -1)
                val y = args.optInt("y", -1)
                if (x < 0 || y < 0) {
                    return ToolResult.fail("$type 需要 x / y（屏幕像素）")
                }
                intArrayOf(x, y, x, y)
            }
        }

        val gesture = UiGesture(
            type = type,
            startX = coords[0],
            startY = coords[1],
            endX = coords[2],
            endY = coords[3],
            durationMs = args.optLong(
                "duration_ms",
                when (type) {
                    "long_press" -> 800L
                    "swipe" -> 300L
                    else -> 100L
                },
            ),
        )

        val r = controller.dispatchGesture(gesture)
        return if (r.success) ToolResult.ok(r.message.ifBlank { "已执行 $type" })
        else ToolResult.fail(r.message)
    }

    private suspend fun doGlobal(
        args: JSONObject,
        controller: ScreenController,
    ): ToolResult {
        val actionStr = args.str("action")
        if (actionStr.isBlank()) return ToolResult.fail("未提供 action")

        val action = GlobalAction.parse(actionStr)
            ?: return ToolResult.fail(
                "未知全局动作 \"$actionStr\"。可用：${
                    GlobalAction.entries.joinToString(", ") { it.name.lowercase() }
                }"
            )

        val r = controller.globalAction(action)
        return if (r.success) ToolResult.ok(r.message.ifBlank { "已执行 $action" })
        else ToolResult.fail(r.message)
    }
}