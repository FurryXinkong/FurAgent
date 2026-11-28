package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.MemoryStore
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
            description = "Long-term memory management. op=save saves a memory (content, optional inject_mode=always|query and observed_at=information time point; pass memory_id to overwrite that entry instead of creating a new one, fails if the id does not exist); op=set_mode changes the injection mode of an existing memory (requires memory_id + inject_mode); op=recall searches memories by query (empty query lists all); op=list lists all memories (with ID and time); op=review marks a memory as stale (verdict=stale, exits injection without deleting) or current (verdict=current, restores it) — use this when you find an injected memory is outdated; op=delete deletes by memory_id or keyword. inject_mode=always means resident in every round's prompt; query means indexed for retrieval only, not resident (saves tokens). When omitted, auto-detects: identity/preferences/taboos are resident, [project]/[log]/session summaries are query-only. observed_at is the date when the situation reflected by this information occurred (YYYY-MM-DD, or just YYYY-MM or YYYY); fill it only when the content clearly refers to a past time (e.g. 'used Xiaomi 15 in 2024' -> 2024), do not fill for current facts. Start project/workspace materials with [project], recent work logs with [log], and rules the user explicitly requests as 'always do this from now on' with [preference]. Proactively save when the user reveals their name, occupation, preferences, habits, taboos, or explicitly corrects your facts; do not wait for the user to say 'remember'. Memories are scoped to the current conversation group by default; pass scope=global to store a fact shared across all groups (e.g. stable user preferences). recall/list/delete only see the current group plus global memories.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["save","set_mode","recall","list","review","delete"]},"content":{"type":"string"},"inject_mode":{"type":"string","enum":["always","query"]},"observed_at":{"type":"string","description":"Information time point YYYY-MM-DD/YYYY-MM/YYYY, fill only when the content clearly refers to the past"},"query":{"type":"string"},"memory_id":{"type":"string"},"keyword":{"type":"string"},"scope":{"type":"string","enum":["group","global"],"description":"group (default) stores in the current conversation group; global stores a fact visible in all groups"},"verdict":{"type":"string","enum":["stale","current"],"description":"For op=review: stale marks the memory outdated and exits injection; current restores it"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    fun execute(name: String, args: JSONObject, currentGroupId: String = ""): ToolResult? {
        if (name != "memory") return null
        val op = args.str("op").lowercase()
        return when (op) {
            "save" -> doSave(args, currentGroupId)
            "set_mode" -> doSetMode(args)
            "recall" -> doRecall(args, currentGroupId)
            "list" -> doList(currentGroupId)
            "review" -> doReview(args)
            "delete" -> doDelete(args, currentGroupId)
            else -> ToolResult.fail("op 只能是 save / set_mode / recall / list / review / delete")
        }
    }

    /**
     * 过时闭环：AI 在 injected memory 里看到 [id]，发现矛盾/过期就用 op=review 标记。
     * 只切 lifecycle，不删数据、不改用户许可，随时可恢复。
     */
    private fun doReview(args: JSONObject): ToolResult {
        val id = args.str("memory_id")
        if (id.isBlank()) return ToolResult.fail("需要 memory_id（注入文本里的 [id]）")
        val verdict = args.str("verdict").lowercase()
        if (verdict !in setOf("stale", "current")) {
            return ToolResult.fail("verdict 只能是 stale 或 current")
        }
        val lifecycle = if (verdict == "stale")
            net.xinkong.furagent.shared.memory.MemoryRecord.LIFECYCLE_DISPUTED
        else net.xinkong.furagent.shared.memory.MemoryRecord.LIFECYCLE_ACTIVE
        if (!MemoryStore.setLifecycle(id, lifecycle)) {
            return ToolResult.fail("没有找到 id 为 $id 的记忆")
        }
        return ToolResult.ok(if (verdict == "stale")
            "已标记 $id 过时：退出后续注入，但内容保留、可随时恢复。"
        else "已恢复 $id 为当前事实：后续会重新注入。")
    }

    private fun doSave(args: JSONObject, currentGroupId: String = ""): ToolResult {
        val content = args.str("content")
        if (content.isBlank()) return ToolResult.fail("未提供 content")
        val mode = args.str("inject_mode").ifBlank { null }
        val observedStr = args.str("observed_at")
        // 严格校验：非法日期（如 2024-02-30）宁可丢弃也不伪造精度。
        val observedAt = if (observedStr.isEmpty()) ""
                         else net.xinkong.furagent.shared.util.DateFormats.normalizeObservedAt(observedStr) ?: ""
        val id = args.str("memory_id")
        val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
        if (id.isNotBlank()) {
            // 带 id 就是覆盖，绝不新建——否则用户「改这条」会得到重复条目。
            if (!MemoryStore.updateById(id, content, mode, observedAt))
                return ToolResult.fail("没有找到 id 为 $id 的记忆（用 memory(op=list) 查正确 id）")
            val updated = MemoryStore.list().first { it.id == id }
            return ToolResult.ok("已更新记忆 ${id.take(8)}（${policy.label(updated.injectMode)}）：${updated.content}")
        }
        // scope=global 存为全局（所有分组可见）；默认存当前组（组私有）。
        val scope = args.str("scope").lowercase()
        val saveGroupId = if (scope == "global") "" else currentGroupId
        // 写入冲突提示：新内容若在推翻已有记忆，返回提示让 AI 用 memory_id 覆盖，
        // 而不是追加一条矛盾条目。只提示、绝不自动改数据——符合「记忆是用户资产」红线。
        val conflictHint = detectSaveConflict(content, currentGroupId)
        val m = MemoryStore.add(content, mode, observedAt, saveGroupId)
        val where = if (saveGroupId.isEmpty()) "全局" else "本分组"
        val suffix = if (conflictHint.isBlank()) ""
                     else "\n\n[可能推翻已有记忆] $conflictHint\n若确为更新，用 memory(op=save, memory_id=..., content=...) 覆盖那条，不要留两条矛盾记忆。"
        return ToolResult.ok("已记住（$where）：${m.content}（${policy.label(m.injectMode)}）$suffix")
    }

    /**
     * 本地规则检测「这条新记忆是否在推翻已有记忆」。
     * 复用 MemoryHub 的变化线索词与 Jaccard 重合口径，零 LLM、只出提示。
     */
    private fun detectSaveConflict(content: String, currentGroupId: String): String {
        val cues = listOf("不再", "改成", "改为", "不要", "取消", "现在用", "换成", "已改为", "停用")
        val hasCue = cues.any { content.contains(it) }
        if (!hasCue) return ""
        val visible = MemoryStore.list().filter {
            net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, currentGroupId)
        }
        // 找内容前半段高度重合的旧记忆（同一主题被改写）
        val tokens = content.filter { !it.isWhitespace() }.toSet()
        if (tokens.isEmpty()) return ""
        val candidate = visible.firstOrNull { old ->
            val oldTokens = old.content.filter { !it.isWhitespace() }.toSet()
            if (oldTokens.isEmpty()) false
            else {
                val inter = tokens.count { it in oldTokens }
                inter.toDouble() / maxOf(tokens.size, oldTokens.size) >= 0.45
            }
        } ?: return ""
        return "已有记忆 ${candidate.id.take(8)}（${net.xinkong.furagent.shared.util.DateFormats.memoryRef(candidate.id, candidate.createdAt, candidate.observedAt)}）：${candidate.content.take(120)}"
    }

    private fun doSetMode(args: JSONObject): ToolResult {
        val id = args.str("memory_id")
        val mode = args.str("inject_mode")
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

    private fun doRecall(
        args: JSONObject, currentGroupId: String = ""
    ): ToolResult {
        val query = args.str("query")
        // 只返回已启用的记忆：用户在记忆页关掉的条目，AI 不该看到。
        // 之前直接调 MemoryStore.list()/search() 没过滤 enabled，
        // 导致「关掉」的记忆照样被 AI 读出来，等于开关失效。
        val list = (if (query.isBlank()) MemoryStore.list() else MemoryStore.search(query))
            .filter { it.enabled }
            .filter { net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, currentGroupId) }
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

    private fun doList(currentGroupId: String = ""): ToolResult {
        val list = MemoryStore.list().filter { it.enabled }
            .filter { net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, currentGroupId) }
        if (list.isEmpty()) return ToolResult.ok("暂无记忆")
        val sb = StringBuilder("共 ${list.size} 条记忆：\n\n")
        list.forEachIndexed { i, m ->
            sb.append("${i + 1}. ${m.content}\n")
            sb.append("   ${net.xinkong.furagent.shared.util.DateFormats.memoryRef(m.id, m.createdAt, m.observedAt)}\n\n")
        }
        return ToolResult.ok(sb.toString())
    }

    private fun doDelete(args: JSONObject, currentGroupId: String = ""): ToolResult {
        val id = args.str("memory_id")
        val keyword = args.str("keyword")
        val list = MemoryStore.list()
        // keyword 删除按批量处理（与 kb op=remove 语义一致）；此前 firstOrNull 只删一条，
        // 但工具描述写的是批量，AI 以为删干净了其实还剩一堆。
        val visible = list.filter { net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, currentGroupId) }
        val targets = when {
            id.isNotBlank() -> visible.firstOrNull { it.id == id }?.let { listOf(it) } ?: emptyList()
            keyword.isNotBlank() -> visible.filter { it.content.contains(keyword, ignoreCase = true) }
            else -> emptyList()
        }
        if (targets.isEmpty()) return ToolResult.fail("未找到匹配的记忆")
        targets.forEach { MemoryStore.remove(it.id) }
        // 在线端即时广播删除；离线则由墓碑在下次同步补删。
        val sync = net.xinkong.furagent.desktop.bridge.DesktopMemoryDeleteBroadcast.broadcast(
            targets.map { it.id }
        )
        return ToolResult.ok("已删除 ${targets.size} 条记忆$sync：\n" + targets.joinToString("\n") { "- ${it.content}" })
    }
}