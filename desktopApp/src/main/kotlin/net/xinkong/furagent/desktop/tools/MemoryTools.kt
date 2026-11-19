package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.MemoryStore
import net.xinkong.furagent.shared.memory.MemoryVerification
import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONObject

object MemoryTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "memory",
            displayName = "记忆",
            description = "长期记忆管理。op=save 保存一条记忆（content，可选 inject_mode=always|query、observed_at=信息时点）；op=set_mode 修改已有记忆的注入模式（需要 memory_id + inject_mode）；op=recall 按 query 检索记忆（query 为空则列出全部）；op=list 列出所有记忆（带 ID 与时间）；op=delete 按 memory_id 或 keyword 删除。inject_mode=always 表示每轮常驻提示词，query 表示只进检索索引、不常驻（更省 token）。不传时自动判断：身份/偏好/禁忌常驻，[项目]/[日志]/会话摘要仅查询。observed_at 是这条信息反映的情况发生的日期（YYYY-MM-DD，也可只给 YYYY-MM 或 YYYY），仅当内容明确指向过去某时才填，如「2024 年用过小米15」填 2024；描述当前事实时不要填。保存项目/工作区资料时以 [项目] 开头、近期工作日志以 [日志] 开头；用户明确要求「以后都这样做」的规则以 [偏好] 开头。当用户透露姓名、职业、偏好、习惯、忌讳或明确纠正你的事实时主动保存，不要等用户说\"记住\"。",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["save","set_mode","recall","list","delete"]},"content":{"type":"string"},"inject_mode":{"type":"string","enum":["always","query"]},"observed_at":{"type":"string","description":"信息时点 YYYY-MM-DD/YYYY-MM/YYYY，仅内容明确指向过去时填"},"query":{"type":"string"},"memory_id":{"type":"string"},"keyword":{"type":"string"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != "memory") return null
        val op = args.optString("op", "").lowercase()
        return when (op) {
            "save" -> doSave(args)
            "set_mode" -> doSetMode(args)
            "recall" -> doRecall(args)
            "list" -> doList()
            "delete" -> doDelete(args)
            else -> ToolResult.fail("op 只能是 save / set_mode / recall / list / delete")
        }
    }

    private fun doSave(args: JSONObject): ToolResult {
        val content = args.optString("content", "").trim()
        if (content.isBlank()) return ToolResult.fail("未提供 content")
        val mode = args.optString("inject_mode", "").trim().ifBlank { null }
        val observedStr = args.optString("observed_at", "").trim()
        // 严格校验：非法日期（如 2024-02-30）宁可丢弃也不伪造精度。
        val observedAt = if (observedStr.isEmpty()) ""
                         else net.xinkong.furagent.shared.util.DateFormats.normalizeObservedAt(observedStr) ?: ""
        val m = MemoryStore.add(content, mode, observedAt)
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        return ToolResult.ok("已记住：${m.content}（${policy.label(m.injectMode)}）")
    }

    private fun doSetMode(args: JSONObject): ToolResult {
        val id = args.optString("memory_id", "").trim()
        val mode = args.optString("inject_mode", "").trim()
        if (id.isBlank() || mode.isBlank()) return ToolResult.fail("需要 memory_id 和 inject_mode")
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        if (mode.lowercase() !in setOf(policy.MODE_ALWAYS, policy.MODE_QUERY)) {
            return ToolResult.fail("inject_mode 只能是 always 或 query")
        }
        return if (MemoryStore.setMode(id, mode)) ToolResult.ok("已改为${policy.label(mode)}")
        else {
            // setMode 返回 false 有两种原因，必须区分——旧的合并文案会被 AI 误判为失败后反复重试。
            val exists = MemoryStore.list().any { it.id == id }
            if (!exists) ToolResult.fail("没有找到 id 为 $id 的记忆（用 memory(op=list) 查正确 id）")
            else ToolResult.ok("该记忆已经是${policy.label(mode)}，无需修改（这不是失败）。提示：保存时用 save(inject_mode=...) 可直接指定，不必事后 set_mode。")
        }
    }

    private fun doRecall(args: JSONObject): ToolResult {
        val query = args.optString("query", "").trim()
        // 只返回已启用的记忆：用户在记忆页关掉的条目，AI 不该看到。
        // 之前直接调 MemoryStore.list()/search() 没过滤 enabled，
        // 导致「关掉」的记忆照样被 AI 读出来，等于开关失效。
        val verification = MemoryVerification.read(DesktopPaths.dataDir())
        val list = (if (query.isBlank()) MemoryStore.list() else MemoryStore.search(query))
            .filter { it.enabled && MemoryVerification.isCurrentFact(verification[it.id]) }
        if (list.isEmpty()) return ToolResult.ok("暂无相关记忆")
        val sb = StringBuilder("找到 ${list.size} 条记忆：\n")
        // 每条带 ID + 时间：AI 检索后能指名某条记忆（纠偏/删除的前提），
        // 也能看到信息时点判断时效。此前只有 content，拿到也引用不了。
        list.take(30).forEach { m ->
            sb.append("- ${m.content}\n")
            sb.append("   ${net.xinkong.furagent.shared.util.DateFormats.memoryRef(m.id, m.createdAt, m.observedAt)}\n")
        }
        // 明确告诉用户和 AI 被截断了，否则 100 条只显示 30 条，双方都不知道
        if (list.size > 30) {
            sb.append("\n（还有 ${list.size - 30} 条未显示，可缩小 query 范围）\n")
        }
        return ToolResult.ok(sb.toString())
    }

    private fun doList(): ToolResult {
        val verification = MemoryVerification.read(DesktopPaths.dataDir())
        val list = MemoryStore.list().filter { it.enabled && MemoryVerification.isCurrentFact(verification[it.id]) }
        if (list.isEmpty()) return ToolResult.ok("暂无记忆")
        val sb = StringBuilder("共 ${list.size} 条记忆：\n\n")
        list.forEachIndexed { i, m ->
            sb.append("${i + 1}. ${m.content}\n")
            sb.append("   ${net.xinkong.furagent.shared.util.DateFormats.memoryRef(m.id, m.createdAt, m.observedAt)}\n\n")
        }
        return ToolResult.ok(sb.toString())
    }

    private fun doDelete(args: JSONObject): ToolResult {
        val id = args.optString("memory_id", "").trim()
        val keyword = args.optString("keyword", "").trim()
        val list = MemoryStore.list()
        // keyword 删除按批量处理（与 kb op=remove 语义一致）；此前 firstOrNull 只删一条，
        // 但工具描述写的是批量，AI 以为删干净了其实还剩一堆。
        val targets = when {
            id.isNotBlank() -> list.firstOrNull { it.id == id }?.let { listOf(it) } ?: emptyList()
            keyword.isNotBlank() -> list.filter { it.content.contains(keyword, ignoreCase = true) }
            else -> emptyList()
        }
        if (targets.isEmpty()) return ToolResult.fail("未找到匹配的记忆")
        targets.forEach { MemoryStore.remove(it.id) }
        return ToolResult.ok("已删除 ${targets.size} 条记忆：\n" + targets.joinToString("\n") { "- ${it.content}" })
    }
}