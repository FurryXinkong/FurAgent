package net.xinkong.furagent.desktop.mcp

import net.xinkong.furagent.desktop.core.DesktopAgent
import net.xinkong.furagent.desktop.core.UiRefreshBus
import net.xinkong.furagent.desktop.core.UiRefreshBus.RefreshEvent
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.shared.tools.ToolCategory
import net.xinkong.furagent.shared.util.DiaryStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * FurAgent 作为 MCP Server 对外暴露的工具清单与执行器（官方 API）。
 *
 * 设计：
 *  - 全部能力开放（发消息 / 设置 / 会话 / 记忆 / 日记 / 知识库 / 通用工具执行），
 *    安全边界由 MCP Server 的 token 鉴权 + 仅绑定 127.0.0.1 兜底。
 *  - 工具名统一 furagent_ 前缀，避免和 FurAgent 自身工具、外部 MCP 工具撞名。
 *  - 执行入口单条 [call]：server 层已用 Mutex 串行化（runTurn 有跨会话全局状态）。
 */
object FurAgentMcpTools {

    data class Tool(val name: String, val description: String, val inputSchema: JSONObject)

    private fun schema(props: String, required: String = ""): JSONObject = JSONObject(
        """{"type":"object","properties":$props${if (required.isNotBlank()) ",\"required\":$required" else ""}}"""
    )

    val TOOLS: List<Tool> = listOf(
        Tool(
            "furagent_status",
            "获取 FurAgent 运行状态：版本标识、当前模型、会话数、记忆数、MCP 服务端口。用于确认连接与快速体检。",
            schema("{}")
        ),
        Tool(
            "furagent_chat",
            "给 FurAgent 发一条消息并等待它完整回复（会真正调用模型、执行工具，可能较慢）。参数 message 必填；session_id 可选，不传则新建会话；传已有会话 id 则续接该会话历史。返回 FurAgent 的最终回复文本与会话 id。",
            schema(
                """{"message":{"type":"string","description":"发给 FurAgent 的消息"},"session_id":{"type":"string","description":"可选：续接的会话 id，不传则新建会话"}}""",
                """["message"]"""
            )
        ),
        Tool(
            "furagent_list_tools",
            "列出 FurAgent 内置的全部工具名与描述（file/web/shell/记忆/子代理等）。用于决定 furagent_execute_tool 该传什么 name。",
            schema("""{"category":{"type":"string","description":"可选：按分类过滤，如 file/system/network"}}""")
        ),
        Tool(
            "furagent_execute_tool",
            "直接执行 FurAgent 的任意一个内置工具（绕过大模型，等价于 AI 调工具）。参数 name 是工具名（先用 furagent_list_tools 查），args 是参数对象。危险操作（删文件/执行命令）仍按 FurAgent 既有确认策略处理。",
            schema(
                """{"name":{"type":"string"},"args":{"type":"object","description":"工具参数对象"}}""",
                """["name"]"""
            )
        ),
        Tool(
            "furagent_get_settings",
            "读取 FurAgent 当前设置（模型配置、各类开关、路径等）。返回设置 JSON 原文（API Key 已混淆，避免泄露）。",
            schema("""{"key":{"type":"string","description":"可选：只返回某个顶层字段，如 currentProfileId"}}""")
        ),
        Tool(
            "furagent_set_setting",
            "修改 FurAgent 的一个顶层设置项并保存。参数 key 是 settings.json 的顶层字段名，value 是新的 JSON 值。修改前建议先 furagent_get_settings 看原值。注意：改完立即落盘，部分设置需重启生效。",
            schema(
                """{"key":{"type":"string"},"value":{"description":"新的 JSON 值（字符串/数字/布尔/对象/数组）"}}""",
                """["key","value"]"""
            )
        ),
        Tool(
            "furagent_list_sessions",
            "列出 FurAgent 的会话（按更新时间倒序）。返回 id、标题、消息数、更新时间。",
            schema("""{"limit":{"type":"integer","description":"最多返回条数，默认 30"}}""")
        ),
        Tool(
            "furagent_get_session",
            "读取一个会话的完整消息。参数 id 是会话 id（先用 furagent_list_sessions 查）。",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_memory_list",
            "列出 FurAgent 的长期记忆。query 可选，传了则按关键词搜索。",
            schema("""{"query":{"type":"string","description":"可选：搜索关键词"}}""")
        ),
        Tool(
            "furagent_memory_add",
            "新增一条长期记忆。参数 content 必填；inject_mode 可选；observed_at 可选（信息时点，保留原始精度如 2024-03）。",
            schema(
                """{"content":{"type":"string"},"inject_mode":{"type":"string"},"observed_at":{"type":"string"}}""",
                """["content"]"""
            )
        ),
        Tool(
            "furagent_memory_remove",
            "按 id 删除一条长期记忆。参数 id 必填（先用 furagent_memory_list 查）。",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_diary_write",
            "写一篇工作日记。参数 title、content 必填，tags 可选。",
            schema(
                """{"title":{"type":"string"},"content":{"type":"string"},"tags":{"type":"array","items":{"type":"string"}}}""",
                """["title","content"]"""
            )
        ),
        Tool(
            "furagent_diary_read",
            "读取最近 N 天的工作日记。参数 days 默认 2。",
            schema("""{"days":{"type":"integer"}}""")
        ),
        Tool(
            "furagent_kb_search",
            "检索 FurAgent 的知识库。参数 query 必填，top_k 默认 5。",
            schema("""{"query":{"type":"string"},"top_k":{"type":"integer"}}""", """["query"]""")
        ),
        Tool(
            "furagent_kb_add",
            "向知识库添加一段文本。参数 title、text 必填，tags 可选（逗号分隔）。",
            schema(
                """{"title":{"type":"string"},"text":{"type":"string"},"tags":{"type":"string"}}""",
                """["title","text"]"""
            )
        )
    )

    private fun ok(text: String) = JSONObject().apply {
        put("content", JSONArray().put(JSONObject().apply { put("type", "text"); put("text", text) }))
    }

    private fun err(text: String) = ok("失败：$text").apply { put("isError", true) }

    /** 执行一个工具，返回 MCP tools/call 的 result 对象。调用方负责串行化。 */
    suspend fun call(name: String, args: JSONObject, port: Int): JSONObject = try {
        when (name) {
            "furagent_status" -> ok(buildStatus(port))
            "furagent_chat" -> doChat(args)
            "furagent_list_tools" -> doListTools(args)
            "furagent_execute_tool" -> doExecuteTool(args)
            "furagent_get_settings" -> doGetSettings(args)
            "furagent_set_setting" -> doSetSetting(args)
            "furagent_list_sessions" -> doListSessions(args)
            "furagent_get_session" -> doGetSession(args)
            "furagent_memory_list" -> doMemoryList(args)
            "furagent_memory_add" -> doMemoryAdd(args)
            "furagent_memory_remove" -> doMemoryRemove(args)
            "furagent_diary_write" -> doDiaryWrite(args)
            "furagent_diary_read" -> doDiaryRead(args)
            "furagent_kb_search" -> doKbSearch(args)
            "furagent_kb_add" -> doKbAdd(args)
            else -> err("未知工具 $name")
        }
    } catch (e: Throwable) {
        err("${e.javaClass.simpleName}: ${e.message ?: "无错误信息"}")
    }

    private fun buildStatus(port: Int): String {
        val s = DesktopSettingsHolder.current
        return buildString {
            appendLine("FurAgent MCP Server 运行中（端口 $port）")
            appendLine("当前模型：${s.currentProfile()?.name ?: "未配置"} (${s.currentProfile()?.model ?: "-"})")
            appendLine("会话数：${DesktopSessionStore.list().size}")
            appendLine("长期记忆数：${MemoryStore.list().size}")
            append("工具数：${TOOLS.size}（MCP 对外） / ${DesktopTools.TOOLS.size}（内置）")
        }
    }

    private suspend fun doChat(args: JSONObject): JSONObject {
        val message = args.optString("message", "").trim()
        if (message.isBlank()) return err("message 不能为空")
        val sessionId = args.optString("session_id", "").trim()
        val settings = DesktopSettingsHolder.current
        val session = if (sessionId.isNotBlank()) {
            DesktopSessionStore.load(sessionId) ?: return err("找不到会话 $sessionId")
        } else {
            DesktopSessionStore.newSession()
        }
        val history = session.messages + ChatMessage(role = "user", content = message)
        val finalText = StringBuilder()
        val result = try {
            DesktopAgent.runTurn(
                settings = settings,
                history = history,
                sessionId = session.id,
                onUpdate = {},
                onThinking = {},
                onReasoning = {},
                onStream = { chunk -> finalText.append(chunk) },
                onStreamCommit = {}
            )
        } catch (e: Throwable) {
            return err("runTurn 失败：${e.message ?: e.javaClass.simpleName}")
        }
        // 落盘：用 runTurn 返回的完整历史（含 assistant 回复）
        DesktopSessionStore.save(session.copy(messages = result, title = session.title))
        UiRefreshBus.post(RefreshEvent.Sessions(session.id))
        val reply = result.lastOrNull { it.role == "assistant" && it.type == "text" }?.content
            ?: finalText.toString().ifBlank { "（FurAgent 未产生文本回复）" }
        return ok("会话ID：${session.id}\n\n$reply")
    }

    private fun doListTools(args: JSONObject): JSONObject {
        val category = args.optString("category", "").trim()
        val list = if (category.isBlank()) {
            DesktopTools.TOOLS
        } else {
            DesktopTools.TOOLS.filter { ToolCategory.categorize(it.name) == category }
        }
        if (list.isEmpty()) return ok("没有匹配的工具。可用分类见 furagent_list_tools 不带参数调用的结果。")
        return ok(list.joinToString("\n") { t -> "${t.name} — ${t.description.take(120)}" })
    }

    private suspend fun doExecuteTool(args: JSONObject): JSONObject {
        val name = args.optString("name", "").trim()
        if (name.isBlank()) return err("name 不能为空")
        val toolArgs = args.optJSONObject("args")?.toString() ?: "{}"
        val result = DesktopTools.execute(name, toolArgs)
        return if (result.success) ok(result.output) else err(result.output.removePrefix("失败："))
    }

    private fun settingsJson(): JSONObject = try {
        JSONObject(java.io.File(DesktopPaths.configDir(), "settings.json").readText(Charsets.UTF_8))
    } catch (e: Throwable) {
        err("读取 settings.json 失败：${e.message}").let { JSONObject() }
    }

    private fun doGetSettings(args: JSONObject): JSONObject {
        val o = settingsJson()
        if (o.length() == 0) return err("设置文件为空或不存在")
        val key = args.optString("key", "").trim()
        return ok(if (key.isNotBlank()) {
            if (o.has(key)) "$key = ${o.get(key)}" else "没有字段 $key"
        } else {
            o.toString(2)
        })
    }

    private fun doSetSetting(args: JSONObject): JSONObject {
        val key = args.optString("key", "").trim()
        if (key.isBlank()) return err("key 不能为空")
        if (!args.has("value")) return err("value 不能为空")
        val o = settingsJson()
        if (o.length() == 0) return err("设置文件为空或不存在")
        val old = if (o.has(key)) o.get(key).toString() else "（不存在）"
        o.put(key, args.get("value"))
        return try {
            val dir = DesktopPaths.configDir()
            if (!dir.exists()) dir.mkdirs()
            java.io.File(dir, "settings.json").writeText(o.toString(2), Charsets.UTF_8)
            // 同步内存副本，避免运行中的旧值覆盖
            DesktopSettingsHolder.current = DesktopSettings.load()
            UiRefreshBus.post(RefreshEvent.Settings)
            ok("已设置 $key：$old → ${o.get(key)}（部分设置需重启生效）")
        } catch (e: Throwable) {
            err("写入失败：${e.message}")
        }
    }

    private fun doListSessions(args: JSONObject): JSONObject {
        val limit = args.optInt("limit", 30).coerceIn(1, 200)
        val list = DesktopSessionStore.list().take(limit)
        if (list.isEmpty()) return ok("暂无会话")
        return ok(list.joinToString("\n") { m ->
            "${m.id} | ${m.title} | ${m.updatedAt}"
        })
    }

    private fun doGetSession(args: JSONObject): JSONObject {
        val id = args.optString("id", "").trim()
        if (id.isBlank()) return err("id 不能为空")
        val s = DesktopSessionStore.load(id) ?: return err("找不到会话 $id")
        val body = s.messages.joinToString("\n") { m -> "[${m.role}] ${m.content}" }
        return ok("会话 ${s.id}「${s.title}」共 ${s.messages.size} 条：\n${body.take(8000)}")
    }

    private fun doMemoryList(args: JSONObject): JSONObject {
        val query = args.optString("query", "").trim()
        val list = if (query.isNotBlank()) MemoryStore.search(query) else MemoryStore.list()
        if (list.isEmpty()) return ok("暂无记忆")
        return ok(list.joinToString("\n") { m ->
            "${m.id} | ${m.content.take(160)}"
        })
    }

    private fun doMemoryAdd(args: JSONObject): JSONObject {
        val content = args.optString("content", "").trim()
        if (content.isBlank()) return err("content 不能为空")
        val m = MemoryStore.add(
            content = content,
            injectMode = args.optString("inject_mode", "").ifBlank { null },
            observedAt = args.optString("observed_at", "")
        )
        UiRefreshBus.post(RefreshEvent.Memory)
        return ok("已新增记忆 ${m.id}")
    }

    private fun doMemoryRemove(args: JSONObject): JSONObject {
        val id = args.optString("id", "").trim()
        if (id.isBlank()) return err("id 不能为空")
        val removed = MemoryStore.remove(id)
        if (removed) UiRefreshBus.post(RefreshEvent.Memory)
        return if (removed) ok("已删除记忆 $id") else err("删除失败：找不到记忆 $id")
    }

    private fun doDiaryWrite(args: JSONObject): JSONObject {
        val title = args.optString("title", "").trim()
        val content = args.optString("content", "").trim()
        if (title.isBlank() || content.isBlank()) return err("title 和 content 不能为空")
        val tags = args.optJSONArray("tags")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        } ?: emptyList()
        val r = DiaryStore.write(DesktopPaths.dataDir(), title, content, tags)
        UiRefreshBus.post(RefreshEvent.Diary)
        return ok("已写入日记：${r.path}")
    }

    private fun doDiaryRead(args: JSONObject): JSONObject {
        val days = args.optInt("days", 2).coerceIn(1, 90)
        val text = DiaryStore.recentForPrompt(DesktopPaths.dataDir(), days = days)
        return ok(if (text.isBlank()) "最近 $days 天没有日记" else text.take(8000))
    }

    private fun doKbSearch(args: JSONObject): JSONObject {
        val query = args.optString("query", "").trim()
        if (query.isBlank()) return err("query 不能为空")
        val topK = args.optInt("top_k", 5).coerceIn(1, 20)
        val rows = KnowledgeAdmin.search(DesktopPaths.dataDir(), query, topK, "all")
        if (rows.isEmpty()) return ok("知识库没有匹配内容")
        return ok(rows.joinToString("\n") { r -> "${r.title} | ${r.snippet.take(200)}" })
    }

    private fun doKbAdd(args: JSONObject): JSONObject {
        val title = args.optString("title", "").trim()
        val text = args.optString("text", "").trim()
        if (title.isBlank() || text.isBlank()) return err("title 和 text 不能为空")
        val tags = args.optString("tags", "")
        val id = KnowledgeAdmin.addText(DesktopPaths.dataDir(), title, text, tags)
        UiRefreshBus.post(RefreshEvent.Knowledge)
        return ok("已加入知识库：$id")
    }
}
