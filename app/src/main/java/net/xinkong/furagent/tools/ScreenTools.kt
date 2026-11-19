package net.xinkong.furagent.tools

import android.content.Context
import kotlinx.coroutines.delay
import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.shared.util.*
import net.xinkong.furagent.system.ScreenAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import kotlin.time.Duration.Companion.milliseconds

/**
 * 屏幕控制工具（`ui`）。
 *
 * 把 ScreenController 抽象暴露给 LLM。所有 op 都走同一个控制器，
 * 底层自动适配 Android 无障碍 / Windows UIA。
 *
 * 设计目标：**用最少的轮次完成一次操作**。
 *
 * 之前的工作流是 `dump → 想 → action(node_id) → dump → 想 → action`，
 * 每一步都要一次完整的模型往返。十步的任务就是十几次请求，
 * 表现出来就是「慢、像残疾人」。这里补了四个直接砍轮次的能力：
 *
 *  - `op=query`：**只要值，不要树**。按条件筛出节点，再按 fields 投影成
 *    极简列表（如只取 text）。自动回复消息这类场景一次就能拿到全部消息，
 *    不必把整个微信界面 dump 出来。
 *  - `op=action` 支持**免 node_id**：直接给 `text=登录` 就能点，
 *    内部自己找第一个匹配项，省掉「先 find 拿 id」那一轮。
 *  - `op=wait`：等文字出现 / 等窗口切换 / 等界面稳定。
 *    省掉「再 dump 一次看看加载完没有」的轮次，也是自动化可靠性的关键。
 *  - `op=batch`：一次提交多步（点击→等待→输入→再点），本地顺序执行，
 *    只把最终结果回给模型。十步任务可以压成一到两轮。
 *
 * node_id 仍然可用（精确操作同一屏多个元素时更省），只在下一次 dump/find 前有效。
 */
object ScreenTools {

    val TOOLS = setOf("ui")

    private val QUERY_FIELDS = setOf(
        "text", "text_raw", "desc", "hint", "id", "class", "bounds",
        "checked", "selected", "enabled", "clickable", "editable", "package",
    )

    suspend fun execute(
        name: String, args: JSONObject, context: Context, settings: AppSettings
    ): String {
        if (name != "ui") return "未实现的屏幕工具：$name"

        val controller = ScreenControlRegistry.get()
            ?: return "失败：无障碍服务未开启。" +
                    "请到系统设置 → 无障碍 → 已安装的服务，开启 FurAgent 屏幕控制。"

        if (!controller.isAvailable()) {
            return "失败：无障碍服务当前不可用（可能被系统暂停）。"
        }

        val op = args.optString("op", "").lowercase()

        // 写类操作可加一道人工确认。默认关闭：自动化需要连续操作，
        // 逐次弹窗会让无人值守失效。dump/find/query/status/wait 是只读，永远不弹。
        // batch 整体确认一次，而不是每步一次（否则「批量」就失去意义）。
        if (settings.requireConfirmUiAction) {
            val needConfirm = op == "action" || op == "gesture" || op == "global" || op == "batch"
            if (needConfirm) {
                val detail = when (op) {
                    "action" -> "对 ${describeTarget(args)} 执行 ${args.optString("action", "")}"
                    "gesture" -> "手势 ${args.optString("type", "")} 坐标 " +
                            "(${args.optInt("x", -1)},${args.optInt("y", -1)})"
                    "batch" -> "批量执行 ${args.optJSONArray("steps")?.length() ?: 0} 步屏幕操作"
                    else -> "系统动作 ${args.optString("action", "")}"
                }
                val approved = net.xinkong.furagent.core.ConfirmationBroker.request(
                    "屏幕操作确认",
                    "AI 请求对手机屏幕执行以下操作：\n\n$detail\n\n是否允许？"
                )
                if (!approved) return "User rejected the screen action (requireConfirmUiAction is on)"
            }
        }

        return when (op) {
            "status" -> doStatus(context)
            "dump" -> doDump(args, context)
            "find" -> doFind(args)
            "query" -> doQuery(args)
            "action" -> doAction(args)
            "gesture" -> doGesture(args)
            "global" -> doGlobal(args)
            "wait" -> doWait(args)
            "batch" -> doBatch(args)
            else -> "失败：op 只能是 status / dump / find / query / action / gesture / global / wait / batch"
        }
    }

    // region 查询

    private fun buildQuery(args: JSONObject): UiQuery = UiQuery(
        text = args.optString("text", "").trim(),
        textExact = args.optBoolean("text_exact", false),
        textRegex = args.optString("regex", "").trim(),
        className = args.optString("class_name", "").trim(),
        resourceId = args.optString("resource_id", "").trim(),
        clickable = args.optBooleanOrNull("clickable"),
        editable = args.optBooleanOrNull("editable"),
        scrollable = args.optBooleanOrNull("scrollable"),
        enabled = args.optBooleanOrNull("enabled"),
        packageName = args.optString("package_name", "").trim(),
        maxResults = args.optInt("max_results", 50).coerceIn(1, 500),
    )

    private fun doStatus(context: Context): String {
        val dm = context.resources.displayMetrics
        val enabled = ScreenAccessibilityService.isEnabledInSettings(context)
        val running = ScreenAccessibilityService.isRunning()
        return buildString {
            append("无障碍服务：")
            append(
                when {
                    running -> "已开启且正在运行"
                    enabled -> "已在系统设置中开启，但服务未 bind（可能刚开启还没生效）"
                    else -> "未开启"
                }
            )
            append("\n")
            append("屏幕尺寸：${dm.widthPixels}x${dm.heightPixels}\n")
            append("密度：${dm.densityDpi}dpi\n")
            append("系统版本：Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
        }
    }

    private suspend fun doDump(args: JSONObject, context: Context): String {
        val controller = ScreenControlRegistry.get() ?: return "失败：无障碍服务未开启"
        val maxDepth = args.optInt("max_depth", 30).coerceIn(1, 60)
        // 默认 4000：复杂屏幕（微信聊天页、电商详情页）常超 2000 节点，
        // 被截断后 AI 只能看到前半部分，看不到底部操作栏。
        // 上限 8000 防 AI 传入超大值导致整棵 UI 树被 dump 成几十万 token 灌进上下文。
        val maxNodes = args.optInt("max_nodes", 4000).coerceIn(1, 8000)
        val dump = controller.dumpScreen(maxDepth, maxNodes)

        val head = buildString {
            append("当前窗口：").append(dump.packageName.ifBlank { "未知" })
            val label = appLabel(context, dump.packageName)
            if (label.isNotBlank()) append("（").append(label).append("）")
            if (dump.packageName.isNotBlank() && dump.packageName == context.packageName) {
                append("\n⚠ 当前前台是 FurAgent 自己。要操作别的应用，先用 app(op=open) 切过去，" +
                        "否则读到的是自己的界面。")
            }
            append("\n节点 ").append(dump.totalNodes)
            if (dump.truncated) append("（已截断，可提高 max_nodes）")
            append("\n")
        }
        return head + UiTreeFormatter.toText(dump)
    }

    private suspend fun doFind(args: JSONObject): String {
        val controller = ScreenControlRegistry.get() ?: return "失败：无障碍服务未开启"
        val query = buildQuery(args)
        if (query.isEmpty) {
            return "失败：至少需要一个查询条件（text / regex / class_name / resource_id / clickable / editable / scrollable / enabled）"
        }
        val results = controller.findNodes(query)
        if (results.isEmpty()) {
            return "未找到匹配节点（条件：${UiTreeFormatter.describeQuery(query)}）。\n" +
                    "提示：先用 op=dump 看完整结构，或放宽条件（改用 text 非精确匹配、去掉 id 限制）。"
        }
        val sb = StringBuilder()
        sb.append("找到 ${results.size} 个匹配节点（条件：${UiTreeFormatter.describeQuery(query)}）：\n\n")
        results.forEach { node ->
            sb.append(UiTreeFormatter.describeNode(node)).append("\n")
        }
        sb.append("\n用 op=action node_id=<上面的 id> 对目标元素操作。")
        return sb.toString().trim()
    }

    /**
     * 精准取值：只要值，不要树。
     *
     * 这是「少轮次」最有效的一招。典型场景——自动回复消息：
     *   query(resource_id="com.tencent.mm:id/xxx", fields=["text"], max_results=20)
     * 一次就拿到最近 20 条消息文本，而不是 dump 整个聊天页（几千节点、几万 token）。
     *
     * fields 不传默认只取 text（展示文本，text 为空时退 contentDesc / hint）。
     * with_id=true 时附带 node_id，方便后续对同一批元素做 action。
     */
    private suspend fun doQuery(args: JSONObject): String {
        val controller = ScreenControlRegistry.get() ?: return "失败：无障碍服务未开启"
        val query = buildQuery(args)
        if (query.isEmpty) {
            return "失败：query 至少需要一个定位条件（text / regex / resource_id / class_name / clickable / editable / scrollable）"
        }
        val fields = parseFields(args)
        val nodes = controller.findNodes(query)
        if (nodes.isEmpty()) {
            return "未找到匹配节点（条件：${UiTreeFormatter.describeQuery(query)}）。" +
                    "可先用 op=dump 确认页面上到底有什么。"
        }
        val withId = args.optBoolean("with_id", false)
        val sb = StringBuilder()
        sb.append("${nodes.size} 条（条件：${UiTreeFormatter.describeQuery(query)}；字段：")
            .append(fields.joinToString(",")).append("）\n")
        nodes.forEachIndexed { i, n ->
            sb.append(i + 1).append(". ")
            fields.forEachIndexed { fi, f ->
                if (fi > 0) sb.append(" | ")
                sb.append(fieldValue(n, f))
            }
            if (withId) sb.append(" | #").append(n.id)
            sb.append("\n")
        }
        return sb.toString().trim()
    }

    private fun parseFields(args: JSONObject): List<String> {
        val arr: JSONArray? = args.optJSONArray("fields")
        val raw = if (arr == null) {
            args.optString("fields", "").split(',')
        } else {
            (0 until arr.length()).map { arr.optString(it, "") }
        }
        val picked = raw.map { it.trim().lowercase() }.filter { it in QUERY_FIELDS }
        return picked.ifEmpty { listOf("text") }
    }

    private fun fieldValue(n: UiNode, field: String): String = when (field) {
        "text" -> n.displayText
        "text_raw" -> n.text
        "desc" -> n.contentDesc
        "hint" -> n.hintText
        "id" -> n.resourceId.substringAfterLast('/').ifBlank { n.resourceId }
        "class" -> n.shortClassName
        "bounds" -> n.bounds.toString()
        "checked" -> n.checked.toString()
        "selected" -> n.selected.toString()
        "enabled" -> n.enabled.toString()
        "clickable" -> n.clickable.toString()
        "editable" -> n.editable.toString()
        "package" -> n.packageName
        else -> n.displayText
    }

    // endregion

    // region 动作

    /**
     * 对元素执行动作。
     *
     * 支持两种定位方式：
     *  1. `node_id`（dump/find/query 拿到，最精确，同一屏操作多个元素时最省）；
     *  2. 直接用查询条件（`text=登录` / `resource_id=...`），内部取第一个匹配。
     *     省掉「先 find 拿 id 再 action」的那一轮模型往返。
     */
    private suspend fun doAction(args: JSONObject): String {
        val controller = ScreenControlRegistry.get() ?: return "失败：无障碍服务未开启"

        val actionStr = args.optString("action", "").trim()
        if (actionStr.isBlank()) return "失败：未提供 action"
        val action = UiAction.parse(actionStr)
            ?: return "失败：未知动作 \"$actionStr\"。可用：${
                UiAction.entries.joinToString(", ") { it.name.lowercase() }
            }"

        val text = args.optString("text", "")
        // SET_TEXT 时 text 是「要输入的文本」，此时不能用 text 做定位条件，
        // 否则会去找「内容等于要输入的文本」的元素，永远找不到。
        val nodeId = resolveNodeId(args, excludeTextForSetText = action == UiAction.SET_TEXT)
            ?: return "失败：action 需要 node_id，或至少一个定位条件（text / resource_id / class_name / clickable / editable）。" +
                    "SET_TEXT 时定位请用 resource_id / class_name / clickable，text 参数留给要输入的内容。"

        if (action == UiAction.SET_TEXT && text.isEmpty()) {
            return "失败：SET_TEXT 需要 text 参数"
        }

        val result = controller.performAction(nodeId, action, text)
        return if (result.success) {
            result.message.ifBlank { "已执行 $action" }
        } else {
            "失败：${result.message}"
        }
    }

    private suspend fun resolveNodeId(args: JSONObject, excludeTextForSetText: Boolean): String? {
        val explicit = args.optString("node_id", "").trim()
        if (explicit.isNotBlank()) return explicit
        val controller = ScreenControlRegistry.get() ?: return null
        val probe = JSONObject(args.toString())
        if (excludeTextForSetText) probe.remove("text")
        val q = buildQuery(probe)
        if (q.isEmpty) return null
        val nodes = controller.findNodes(q.copy(maxResults = 1))
        return nodes.firstOrNull()?.id
    }

    private suspend fun doGesture(args: JSONObject): String {
        val controller = ScreenControlRegistry.get() ?: return "失败：无障碍服务未开启"

        val type = args.optString("type", "").trim().lowercase()
        if (type !in listOf("tap", "long_press", "swipe")) {
            return "失败：type 只能是 tap / long_press / swipe"
        }

        val coords: IntArray = when (type) {
            "swipe" -> {
                val sx = args.optInt("start_x", -1)
                val sy = args.optInt("start_y", -1)
                val ex = args.optInt("end_x", -1)
                val ey = args.optInt("end_y", -1)
                if (sx < 0 || sy < 0 || ex < 0 || ey < 0) {
                    return "失败：swipe 需要 start_x / start_y / end_x / end_y（屏幕像素）"
                }
                intArrayOf(sx, sy, ex, ey)
            }
            else -> {
                val x = args.optInt("x", -1)
                val y = args.optInt("y", -1)
                if (x < 0 || y < 0) {
                    return "失败：$type 需要 x / y（屏幕像素）"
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

        val result = controller.dispatchGesture(gesture)
        return if (result.success) {
            result.message.ifBlank { "已执行 $type" }
        } else {
            "失败：${result.message}"
        }
    }

    private suspend fun doGlobal(args: JSONObject): String {
        val controller = ScreenControlRegistry.get() ?: return "失败：无障碍服务未开启"
        val actionStr = args.optString("action", args.optString("action_name", "")).trim()
        if (actionStr.isBlank()) return "失败：未提供 action"

        val action = GlobalAction.parse(actionStr)
            ?: return "失败：未知全局动作 \"$actionStr\"。可用：${
                GlobalAction.entries.joinToString(", ") { it.name.lowercase() }
            }"

        val result = controller.globalAction(action)
        return if (result.success) {
            result.message.ifBlank { "已执行 $action" }
        } else {
            "失败：${result.message}"
        }
    }

    // endregion

    // region 等待

    /**
     * 等待条件满足。
     *
     * 三种条件可组合（都满足才返回）：
     *  - `text`：页面上出现（或 `gone=true` 时消失）该文本；
     *  - `package_name`：当前活动窗口切到该包名；
     *  - `stable_ms`：界面连续 N 毫秒没有结构变化（转场动画结束、列表加载完）。
     *
     * 为什么比「sleep 一下再 dump」重要：
     *   固定 sleep 要么不够（页面没加载完就点，点空），要么浪费（等 2 秒实际 200ms 就好）。
     *   条件等待让 AI 用一次调用表达「等登录页出来」，而不是反复 dump 试探。
     */
    private suspend fun doWait(args: JSONObject): String {
        val controller = ScreenControlRegistry.get() ?: return "失败：无障碍服务未开启"
        val timeoutMs = args.optInt("timeout_ms", 8000).coerceIn(300, 60_000)
        val interval = args.optInt("interval_ms", 250).coerceIn(80, 2000)
        val text = args.optString("text", "").trim()
        val pkg = args.optString("package_name", "").trim()
        val stableMs = args.optInt("stable_ms", 0).coerceIn(0, 10_000)
        val gone = args.optBoolean("gone", false)

        if (text.isBlank() && pkg.isBlank() && stableMs <= 0) {
            return "失败：wait 需要 text / package_name / stable_ms 至少一个条件"
        }

        val start = android.os.SystemClock.elapsedRealtime()
        var lastSig = ""
        var stableSince = 0L

        while (android.os.SystemClock.elapsedRealtime() - start < timeoutMs) {
            val now = android.os.SystemClock.elapsedRealtime()
            val elapsed = now - start

            if (text.isNotBlank()) {
                val found = controller.findNodes(
                    UiQuery(text = text, maxResults = 1)
                ).isNotEmpty()
                if (found != gone) {
                    return if (gone) "已满足：「$text」已消失（${elapsed}ms）"
                    else "已满足：「$text」已出现（${elapsed}ms）"
                }
            }
            if (pkg.isNotBlank()) {
                val dump = controller.dumpScreen(maxDepth = 2, maxNodes = 40)
                if (dump.packageName == pkg) {
                    return "已切换到 $pkg（${elapsed}ms）"
                }
            }
            if (stableMs > 0) {
                val dump = controller.dumpScreen(maxDepth = 8, maxNodes = 500)
                val sig = dump.nodes.joinToString("|") { "${it.className}:${it.displayText}" }
                if (sig == lastSig) {
                    if (stableSince == 0L) stableSince = now
                    if (now - stableSince >= stableMs) {
                        return "界面已稳定 ${stableMs}ms（${elapsed}ms 后满足）"
                    }
                } else {
                    lastSig = sig
                    stableSince = 0L
                }
            }
            delay(interval.toLong().milliseconds)
        }

        return buildString {
            append("等待超时（${timeoutMs}ms）：")
            if (text.isNotBlank()) append("「$text」${if (gone) "未消失" else "未出现"} ")
            if (pkg.isNotBlank()) append("未切换到 $pkg ")
            if (stableMs > 0) append("界面未稳定 ")
            append("。建议 op=dump 看当前状态再决定下一步，或调大 timeout_ms。")
        }
    }

    // endregion

    // region 批量

    /**
     * 批量执行多步操作，只返回汇总结果。
     *
     * 每步是一个对象，`action` 指定类型：
     *  - 节点动作：`{"action":"click","text":net.xinkong.furagent.shared.i18n.Localization.t("ui.sign_in")}` / `{"action":"set_text","resource_id":"...","text":"你好"}`
     *  - 等待：`{"action":"wait","text":"首页","timeout_ms":5000}`
     *  - 系统动作：`{"action":"global","action_name":"back"}`
     *  - 停顿：`{"action":"sleep","ms":400}`
     *
     * 默认「遇错即停」（`continue_on_error=false`），因为后续步骤通常依赖前面成功；
     * 需要硬着头皮往下走时传 `continue_on_error=true`。
     * 单次最多 30 步，防止模型一次塞入无限长脚本。
     */
    private suspend fun doBatch(args: JSONObject): String {
        val steps = args.optJSONArray("steps")
            ?: return "失败：batch 需要 steps 数组"
        if (steps.length() == 0) return "失败：steps 为空"
        if (steps.length() > 30) {
            return "失败：单次 batch 最多 30 步（当前 ${steps.length()}），请拆成多次"
        }

        val continueOnError = args.optBoolean("continue_on_error", false)
        val sb = StringBuilder()
        var okCount = 0
        var failCount = 0
        var stopped = false

        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            val kind = step.optString("action", step.optString("op", "")).trim().lowercase()
            if (kind.isBlank()) {
                sb.append("${i + 1}. 跳过（缺少 action）\n"); continue
            }

            val result = try {
                when (kind) {
                    "sleep" -> {
                        val ms = step.optLong("ms", 300).coerceIn(0, 10_000)
                        delay(ms.milliseconds)
                        "已等待 ${ms}ms"
                    }
                    "wait" -> doWait(step)
                    "global", "back", "home", "recents" -> {
                        val probe = JSONObject(step.toString())
                        if (kind != "global") probe.put("action", kind)
                        doGlobal(probe)
                    }
                    "gesture", "tap", "swipe", "long_press" -> {
                        val probe = JSONObject(step.toString())
                        if (kind != "gesture") probe.put("type", kind)
                        doGesture(probe)
                    }
                    else -> {
                        // 节点动作：保留原对象（含 text / resource_id / node_id 等定位条件）
                        val probe = JSONObject(step.toString())
                        probe.put("action", kind)
                        doAction(probe)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                "失败：${e.message ?: e.javaClass.simpleName}"
            }

            val failed = net.xinkong.furagent.shared.util.isToolFailure(result) ||
                    net.xinkong.furagent.shared.util.isUserRejected(result) ||
                    result.startsWith("等待超时") || result.startsWith("未找到")
            if (failed) {
                failCount++
                sb.append("${i + 1}. [$kind] ✗ $result\n")
                if (!continueOnError) {
                    stopped = true
                    sb.append("已在第 ${i + 1} 步停止（continue_on_error=false）。\n")
                    break
                }
            } else {
                okCount++
                sb.append("${i + 1}. [$kind] ✓ $result\n")
            }
        }

        val head = "批量执行：成功 $okCount / 失败 $failCount" +
                (if (stopped) "（中途停止）" else "") + "\n"
        val tail = if (failCount > 0 && !stopped) {
            "\n有步骤失败。建议 op=dump 确认当前界面，再决定重试哪一步。"
        } else ""
        return head + sb.toString().trimEnd() + tail
    }

    // endregion

    // region 辅助

    private fun describeTarget(args: JSONObject): String {
        val id = args.optString("node_id", "").trim()
        if (id.isNotBlank()) return "节点 $id"
        val t = args.optString("text", "").trim()
        if (t.isNotBlank()) return "文本「${t.take(30)}」"
        val rid = args.optString("resource_id", "").trim()
        if (rid.isNotBlank()) return "控件 $rid"
        return "未指定元素"
    }

    private fun appLabel(context: Context, pkg: String): String = try {
        if (pkg.isBlank()) "" else {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }
    } catch (_: Exception) {
        ""
    }

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        return when (val v = opt(key)) {
            null -> null
            is Boolean -> v
            is String -> when (v.trim().lowercase()) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
            is Number -> v.toInt() != 0
            else -> null
        }
    }

    // endregion
}
