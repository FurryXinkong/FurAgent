package net.xinkong.furagent.desktop.mcp

import net.xinkong.furagent.desktop.core.DesktopAgent
import net.xinkong.furagent.desktop.core.UiRefreshBus
import net.xinkong.furagent.desktop.core.UiRefreshBus.RefreshEvent
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.desktop.workbench.WorkbenchApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.ContextUsageStore
import net.xinkong.furagent.shared.ContextTraceStore
import net.xinkong.furagent.shared.SecretCodec
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.shared.tools.ToolCategory
import net.xinkong.furagent.shared.util.DiaryStore
import net.xinkong.furagent.shared.util.SettingsContract
import net.xinkong.furagent.shared.events.AgentEventBus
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

    /**
     * 外部入口（MCP）单轮允许的工具循环上限。
     *
     * 唤醒用 2（后台自说，越少越好）；外部入口是真人发起的任务，
     * 需要多轮工具才能真正干完活，但不能像 settings.maxToolCallLoops(99) 那样无界。
     */
    private const val MAX_LOOPS_EXTERNAL = 12

    data class Tool(val name: String, val description: String, val inputSchema: JSONObject)

    private fun schema(props: String, required: String = ""): JSONObject = JSONObject(
        """{"type":"object","properties":$props${if (required.isNotBlank()) ",\"required\":$required" else ""}}"""
    )

    val TOOLS: List<Tool> = listOf(
        Tool(
            "furagent_status",
            "Get FurAgent runtime status: version, current model, session count, memory count, MCP port. Use to confirm connectivity and do a quick health check.",
            schema("{}")
        ),
        Tool(
            "furagent_chat",
            "Send a message to FurAgent and wait for its full reply (really calls the model and runs tools, may be slow). message is required; session_id is optional (omit to create a new session, pass an existing id to continue that session). Returns the final reply text and session id.",
            schema(
                """{"message":{"type":"string","description":"The message to send to FurAgent"},"session_id":{"type":"string","description":"Optional: existing session id to continue; omit to create a new session"},"allow_tools":{"type":"boolean","description":"Optional, default true. Set false to run this turn with NO tools at all (pure text answer). Untrusted channels must pass false so the model cannot read files, run commands or control the screen."},"allow_memory":{"type":"boolean","description":"Optional, default true. Set false to run this turn WITHOUT any of the user's memory: no long-term memories, no user/project profile, no memory map, no knowledge base retrieval, no playbook. Shared channels (QQ group chats) must pass false so the user's private details never leak into a conversation other people can read."}}""",
                """["message"]"""
            )
        ),
        Tool(
            "furagent_new_session",
            "Create a brand-new empty session and return its id. Use it when an external channel (QQ group / private chat) needs its OWN conversation history, so messages never fall back into the primary session. Returns '会话ID：<id>'.",
            schema("""{"title":{"type":"string","description":"Optional title, e.g. [QQ群] xxx"}}""")
        ),
        // ── 会话 CRUD 补齐 ──
        Tool(
            "furagent_session_info",
            "Read one session in detail: title, message count, created/updated time, session-level system prompt, and its messages. tail limits how many recent messages to include (0 = all). Prefer this over furagent_get_session when you only need the latest messages of a long session.",
            schema(
                """{"id":{"type":"string"},"tail":{"type":"integer","description":"Only return the last N messages; 0 or omit = all"}}""",
                """["id"]"""
            )
        ),
        Tool(
            "furagent_session_rename",
            "Rename a session and lock the title so auto titling never overwrites it. Use it to label external channels like '[QQ群] xxx'.",
            schema("""{"id":{"type":"string"},"title":{"type":"string"}}""", """["id","title"]""")
        ),
        Tool(
            "furagent_session_delete",
            "Delete a session and all its messages. Irreversible. Pass confirm_title (a prefix of its current title) to avoid deleting the wrong one; the call is refused when the prefix does not match.",
            schema(
                """{"id":{"type":"string"},"confirm_title":{"type":"string","description":"Must be a prefix of the session's current title; the call is refused otherwise"}}""",
                """["id"]"""
            )
        ),
        Tool(
            "furagent_session_duplicate",
            "Copy a session into a new one (same messages, same settings). Useful to checkpoint before letting the agent keep working.",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_session_clear",
            "Clear all messages of a session while keeping the session itself (title, system prompt and sampling settings stay). Use to recycle a session without losing its configuration.",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_session_set_prompt",
            "Set the session-level system prompt (appended to FurAgent's global prompt for this session only). Pass an empty string to clear it.",
            schema("""{"id":{"type":"string"},"prompt":{"type":"string"}}""", """["id","prompt"]""")
        ),
        Tool(
            "furagent_session_search",
            "Search sessions by title or message content. Returns id, title, whether the title or content matched, message count and a snippet. Use it to find a past conversation without listing everything.",
            schema(
                """{"query":{"type":"string"},"limit":{"type":"integer","description":"Max hits, default 20"}}""",
                """["query"]"""
            )
        ),
        Tool(
            "furagent_session_set_policy",
            "Persistently set a session's capability switches (shown in the app's session settings dialog). Unlike the per-call allow_tools/allow_memory flags of furagent_chat, this applies to EVERY turn of that session from every client, including messages the user sends in the app. Omit a field to leave it unchanged.",
            schema(
                """{"id":{"type":"string"},"allow_tools":{"type":"boolean","description":"false = this session never gets tools"},"allow_memory":{"type":"boolean","description":"false = this session never gets any memory injection"}}""",
                """["id"]"""
            )
        ),
        Tool(
            "furagent_list_tools",
            "List all built-in FurAgent tool names and descriptions (file/web/shell/memory/sub-agent, etc.). Use it to decide which name to pass to furagent_execute_tool.",
            schema("""{"category":{"type":"string","description":"Optional: filter by category, e.g. file/system/network"}}""")
        ),
        Tool(
            "furagent_execute_tool",
            "Execute any built-in FurAgent tool directly (bypasses the LLM, same as an AI tool call). name is the tool name (look it up with furagent_list_tools first); args is the arguments object. Dangerous operations (file deletion/command execution) still follow FurAgent's existing confirmation policy.",
            schema(
                """{"name":{"type":"string"},"args":{"type":"object","description":"Tool arguments object"}}""",
                """["name"]"""
            )
        ),
        Tool(
            "furagent_get_settings",
            "Read current FurAgent settings (model config, toggles, paths, etc.). Returns raw settings JSON (API keys are masked to avoid leakage).",
            schema("""{"key":{"type":"string","description":"Optional: return only one top-level field, e.g. currentProfileId"}}""")
        ),
        Tool(
            "furagent_set_setting",
            "Change and save one top-level FurAgent setting. key is a top-level field name in settings.json; value is the new JSON value. Call furagent_get_settings first to inspect the old value. Note: changes are persisted immediately; some settings require a restart.",
            schema(
                """{"key":{"type":"string"},"value":{"description":"New JSON value (string/number/boolean/object/array)"}}""",
                """["key","value"]"""
            )
        ),
        Tool(
            "furagent_list_sessions",
            "List FurAgent sessions (newest first). Returns id, title, message count, update time.",
            schema("""{"limit":{"type":"integer","description":"Maximum number of results, default 30"}}""")
        ),
        Tool(
            "furagent_get_session",
            "Read the full messages of a session. id is the session id (look it up with furagent_list_sessions first).",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_memory_list",
            "List long-term memories with id, inject mode, information time and content. query filters by keyword; inject_mode filters by 'always' (injected every turn) or 'query' (search only). Use it to find the id before editing or deleting.",
            schema(
                """{"query":{"type":"string","description":"Optional: search keyword"},"inject_mode":{"type":"string","description":"Optional: always / query"},"limit":{"type":"integer","description":"Max items, default 100"}}"""
            )
        ),
        Tool(
            "furagent_memory_update",
            "Edit one existing memory in place (content / inject_mode / observed_at). Any field left empty is not changed. Use this instead of delete+add so the id and creation time survive.",
            schema(
                """{"id":{"type":"string"},"content":{"type":"string"},"inject_mode":{"type":"string"},"observed_at":{"type":"string"}}""",
                """["id"]"""
            )
        ),
        Tool(
            "furagent_memory_set_enabled",
            "Enable or disable one memory. A disabled memory is not injected into the prompt but remains searchable, so it can be revived later.",
            schema("""{"id":{"type":"string"},"enabled":{"type":"boolean"}}""", """["id","enabled"]""")
        ),
        Tool(
            "furagent_memory_remove_batch",
            "Delete several memories at once. All ids must exist, otherwise nothing is deleted (all-or-nothing), so a typo never causes a partial wipe.",
            schema("""{"ids":{"type":"array","items":{"type":"string"}}}""", """["ids"]""")
        ),
        Tool(
            "furagent_memory_add",
            "Add a long-term memory. content is required; inject_mode and observed_at (information time point, keep original precision e.g. 2024-03) are optional.",
            schema(
                """{"content":{"type":"string"},"inject_mode":{"type":"string"},"observed_at":{"type":"string"}}""",
                """["content"]"""
            )
        ),
        Tool(
            "furagent_memory_remove",
            "Delete a long-term memory by id. id is required (look it up with furagent_memory_list first).",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_diary_write",
            "Write a work diary entry. title and content are required; tags are optional.",
            schema(
                """{"title":{"type":"string"},"content":{"type":"string"},"tags":{"type":"array","items":{"type":"string"}}}""",
                """["title","content"]"""
            )
        ),
        Tool(
            "furagent_diary_read",
            "Read work diary entries. Give date for one specific day; give keyword to filter the last `days` days by section; give neither to read the last `days` days. max_chars caps the output, default 20000.",
            schema("""{"date":{"type":"string","description":"yyyy-MM-dd; optional"},"keyword":{"type":"string","description":"Optional: only return sections containing it"},"days":{"type":"integer"},"max_chars":{"type":"integer"}}""")
        ),
        Tool(
            "furagent_diary_days",
            "List the dates that actually have diary entries, with entry count and the first heading of each day. Use it to jump straight to a specific day instead of guessing.",
            schema("""{"limit":{"type":"integer","description":"Max days, default 30"}}""")
        ),
        Tool(
            "furagent_kb_search",
            "Search the FurAgent knowledge base. query is required; top_k defaults to 5.",
            schema("""{"query":{"type":"string"},"top_k":{"type":"integer"}}""", """["query"]""")
        ),
        Tool(
            "furagent_kb_add",
            "Add a text entry to the knowledge base. title and text are required; tags are optional (comma-separated).",
            schema(
                """{"title":{"type":"string"},"text":{"type":"string"},"tags":{"type":"string"}}""",
                """["title","text"]"""
            )
        ),
        Tool(
            "furagent_kb_list",
            "List knowledge base documents: id, title, character count, tags and origin. Use it to find the id before deleting one.",
            schema("""{"limit":{"type":"integer","description":"Max items, default 100"}}""")
        ),
        Tool(
            "furagent_kb_remove",
            "Delete one knowledge base document by id. Irreversible. Look the id up with furagent_kb_list first.",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_context_usage",
            "Diagnose token consumption. Returns the LAST request's token breakdown (system prompt / tool schemas / messages), real API usage reported by the model provider, cumulative tokens and API call count for the current session, plus per-segment character counts. Use this to find out why token usage is high: check which segment dominates (tools vs system vs messages).",
            schema("{}")
        ),
        // ── 模型与嵌套设置 ──
        Tool(
            "furagent_models_list",
            "List all configured model profiles (id, name, model, kind, protocol) and mark which one is currently used for chat, summarising, compaction and image generation. Use it to find the id before switching.",
            schema("{}")
        ),
        Tool(
            "furagent_model_switch",
            "Switch the model profile used for chat. Only kind=chat profiles are accepted. Takes effect on the next turn.",
            schema("""{"id":{"type":"string"}}""", """["id"]""")
        ),
        Tool(
            "furagent_model_set_aux",
            "Point an auxiliary role at a model profile. role=summary (session digests) / compact (context compression) / image (text-to-image). Pass an empty id to fall back to the default.",
            schema(
                """{"role":{"type":"string","enum":["summary","compact","image"]},"id":{"type":"string"}}""",
                """["role"]"""
            )
        ),
        Tool(
            "furagent_settings_get_path",
            "Read one settings value by dotted path, including nested fields and array elements (e.g. profiles.0.model, profiles.0.temperature). API keys are masked. Prefer this over furagent_get_settings when you know exactly which field you need.",
            schema("""{"path":{"type":"string"}}""", """["path"]""")
        ),
        Tool(
            "furagent_settings_set_path",
            "Write one settings value by dotted path, including nested fields and array elements. Intermediate objects are created as needed. Persisted immediately and synced to the running app; some fields need a restart. Use furagent_settings_get_path first to check the old value.",
            schema(
                """{"path":{"type":"string"},"value":{"description":"New JSON value (string/number/boolean/object/array)"}}""",
                """["path","value"]"""
            )
        ),
        Tool(
            "furagent_work_status",
            "Check FurAgent's event workbench: whether it is idle/queued/working, pending and running event counts, and whether the file/process watchers are alive. Use this before submitting work so you know if it is busy.",
            schema("{}")
        ),
        Tool(
            "furagent_events",
            "Read recent task completion events (task.completed / task.failed / task.cancelled) emitted when a FurAgent conversation finishes. Use to observe task outcomes from an external AI client. Returns event_id, session_id, status, final_text, timestamps. limit caps how many recent events (1-100, default 30).",
            schema("""{"limit":{"type":"integer","description":"Max recent events to return, 1-100 (default 30)"}}""")
        ),
        Tool(
            "furagent_work_events",
            "List recent workbench events with id, source, kind, status and result. Use to track work you submitted earlier or to inspect what triggered the agent.",
            schema("""{"limit":{"type":"integer","description":"Maximum events to return, default 30"}}""")
        ),
        Tool(
            "furagent_work_submit",
            "Submit an environment event to FurAgent's workbench (async). Examples: a build finished with 'exit 0', a process exited, a log line appeared. The agent will wake, decide what to do, and work autonomously. Pass prompt to tell it what to do; if an AI-written event rule matches, that rule's prompt is used instead. Returns an event id for tracking with furagent_work_events.",
            schema(
                """{"type":{"type":"string","description":"Event type, e.g. build_finished / process_exited"},"title":{"type":"string"},"detail":{"type":"string","description":"What happened; include 'exit 0' if a command succeeded"},"prompt":{"type":"string","description":"What the agent should do next"},"source":{"type":"string","description":"Default script"}}""",
                """["type"]"""
            )
        ),
        Tool(
            "furagent_work_ask",
            "Delegate a concrete task to FurAgent and WAIT for the real result (runs a full agent turn with tools, may take minutes). Use when you need FurAgent to actually do work, not just chat. timeout_ms is clamped to 1s..300s, default 60s.",
            schema(
                """{"prompt":{"type":"string","description":"What FurAgent should accomplish"},"title":{"type":"string"},"timeout_ms":{"type":"integer"}}""",
                """["prompt"]"""
            )
        ),
        Tool(
            "furagent_rules",
            "Manage FurAgent's autonomous review rules (the same tool the AI uses). op=add declares a rule with source=file (watch a log for 'exit 0'), source=process (process appeared/exited), or source=event (external event type). op=list/remove/scan/status/work_status/work_events inspect and control them. Rules are local and deterministic; they cost nothing until they fire.",
            schema(
                """{"op":{"type":"string","enum":["add","list","remove","scan","status","work_status","work_events"]},"id":{"type":"string"},"source":{"type":"string","enum":["file","process","event"]},"path":{"type":"string"},"process":{"type":"string"},"event_type":{"type":"string"},"event":{"type":"string"},"contains":{"type":"string"},"regex":{"type":"string"},"cooldown_seconds":{"type":"integer"},"prompt":{"type":"string"},"once":{"type":"boolean"},"enabled":{"type":"boolean"}}""",
                """["op"]"""
            )
        )
    )

    private fun ok(text: String) = JSONObject().apply {
        put("content", JSONArray().put(JSONObject().apply { put("type", "text"); put("text", text) }))
    }

    /** 取必填字符串参数；缺失时抛异常，由 [call] 的 catch 统一转成错误文本。 */
    private fun req(name: String, args: JSONObject): String {
        val v = args.optString(name, "").trim()
        require(v.isNotBlank()) { "$name 不能为空" }
        return v
    }

    /** 取字符串数组参数；非数组或空时返回空列表。 */
    private fun strList(args: JSONObject, name: String): List<String> {
        val arr = args.optJSONArray(name) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    private fun err(text: String) = ok("失败：$text").apply { put("isError", true) }

    /** 执行一个工具，返回 MCP tools/call 的 result 对象。调用方负责串行化。 */
    suspend fun call(name: String, args: JSONObject, port: Int): JSONObject = try {
        when (name) {
            "furagent_status" -> ok(buildStatus(port))
            "furagent_chat" -> doChat(args)
            "furagent_new_session" -> doNewSession(args)
            // ── 会话 CRUD 补齐 ──
            "furagent_session_info" -> ok(McpExtras.sessionInfo(req("id", args), args.optInt("tail", 0)))
            "furagent_session_rename" -> ok(McpExtras.sessionRename(req("id", args), req("title", args)))
            "furagent_session_delete" -> ok(McpExtras.sessionDelete(req("id", args), args.optString("confirm_title", "")))
            "furagent_session_duplicate" -> ok(McpExtras.sessionDuplicate(req("id", args)))
            "furagent_session_clear" -> ok(McpExtras.sessionClear(req("id", args)))
            "furagent_session_set_prompt" -> ok(McpExtras.sessionSetPrompt(req("id", args), args.optString("prompt", "")))
            "furagent_session_search" -> ok(McpExtras.sessionSearch(req("query", args), args.optInt("limit", 20)))
            "furagent_session_set_policy" -> ok(
                McpExtras.sessionSetPolicy(
                    req("id", args),
                    if (args.has("allow_tools")) args.optBoolean("allow_tools", true) else null,
                    if (args.has("allow_memory")) args.optBoolean("allow_memory", true) else null
                )
            )
            "furagent_list_tools" -> doListTools(args)
            "furagent_execute_tool" -> doExecuteTool(args)
            "furagent_get_settings" -> doGetSettings(args)
            "furagent_set_setting" -> doSetSetting(args)
            "furagent_list_sessions" -> doListSessions(args)
            "furagent_get_session" -> doGetSession(args)
            "furagent_memory_list" -> doMemoryList(args)
            "furagent_memory_add" -> doMemoryAdd(args)
            "furagent_memory_remove" -> doMemoryRemove(args)
            "furagent_memory_update" -> ok(
                McpExtras.memoryUpdate(
                    req("id", args),
                    args.optString("content", ""),
                    args.optString("inject_mode", ""),
                    args.optString("observed_at", "")
                )
            )
            "furagent_memory_set_enabled" -> ok(
                McpExtras.memorySetEnabled(req("id", args), args.optBoolean("enabled", true))
            )
            "furagent_memory_remove_batch" -> ok(McpExtras.memoryRemoveBatch(strList(args, "ids")))
            "furagent_diary_write" -> doDiaryWrite(args)
            "furagent_diary_read" -> ok(
                McpExtras.diaryRead(
                    args.optString("date", ""),
                    args.optString("keyword", ""),
                    args.optInt("days", 2),
                    args.optInt("max_chars", 20_000)
                )
            )
            "furagent_diary_days" -> ok(McpExtras.diaryDays(args.optInt("limit", 30)))
            "furagent_kb_search" -> doKbSearch(args)
            "furagent_kb_add" -> doKbAdd(args)
            "furagent_kb_list" -> ok(McpExtras.kbList(args.optInt("limit", 100)))
            "furagent_kb_remove" -> ok(McpExtras.kbRemove(req("id", args)))
            "furagent_models_list" -> ok(McpExtras.modelsList())
            "furagent_model_switch" -> ok(McpExtras.modelSwitch(req("id", args)))
            "furagent_model_set_aux" -> ok(McpExtras.modelSetAux(req("role", args), args.optString("id", "")))
            "furagent_settings_get_path" -> ok(McpExtras.settingsGetPath(req("path", args)))
            "furagent_settings_set_path" -> {
                val p = req("path", args)
                if (!args.has("value")) err("value 不能为空")
                else ok(McpExtras.settingsSetPath(p, args.get("value")))
            }
            "furagent_context_usage" -> doContextUsage()
            "furagent_work_status" -> ok(WorkbenchApi.status().toString(2))
            "furagent_work_events" -> ok(WorkbenchApi.events(args.optInt("limit", 30)).toString(2))
            "furagent_events" -> ok(JSONArray(AgentEventBus.recent(args.optInt("limit", 30)).map {
                it.toJson()
            }).toString(2))
            "furagent_work_submit" -> ok(WorkbenchApi.submit(args).toString(2))
            "furagent_work_ask" -> withContext(Dispatchers.IO) {
                ok(WorkbenchApi.ask(args).toString(2))
            }
            "furagent_rules" -> doRules(args)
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

    /**
     * 发一条消息并等 FurAgent 跑完。
     *
     * 会话解析三级回落（对齐「主对话」语义，见 WakeSchedule.primarySessionId）：
     *  1. 显式传 session_id → 用该会话
     *  2. 未传 → 回落当前主对话（主动唤醒用的是同一个会话）
     *  3. 主对话未绑定 → 报错引导去绑，不自己偷偷 newSession()
     *
     * 为什么要照 WakeEngine.runWakePass 的范式办：外部入口同样在驱动 runTurn。
     * 唤醒那边为此设了防护（未绑主对话即 return、maxLoopsOverride 限轮、完整历史、
     * sessionPrompt）。这里缺一道就会重演「一条你好跑掉十几万 token」的事故——
     * 根因正是没传 maxLoopsOverride，回落到 settings.maxToolCallLoops(99)。
     *
     * 不再检查 AgentRuntimeState 的活跃会话数（2026-11-27 删除）：
     *  它统计的是「UI 侧开着且正在跑的会话数」——全部会话，而不是目标会话。
     *  只要用户桌面上有任何一个会话在跑，这里就永远返回「正忙」，
     *  QQ / 外部客户端一条消息也发不进来。外部入口是用户主动发起的请求，
     *  不该被另一个会话挡住；真正需要防的是「同一会话并发跑两轮」，
     *  那个由 FurAgentMcpServer 的按会话锁 + runTurn 自身保证。
     */
    private suspend fun doChat(args: JSONObject): JSONObject {
        val message = args.optString("message", "").trim()
        if (message.isBlank()) return err("message 不能为空")
        val explicitId = args.optString("session_id", "").trim()
        val settings = DesktopSettingsHolder.current
        // allow_tools 默认 true；显式传 false 则本轮完全不给工具。
        // 不可信通道（如 QQ 群聊）必须传 false：模型拿不到 tools 数组就不会发起调用。
        val allowTools = args.optBoolean("allow_tools", true)
        // allow_memory 默认 true；显式传 false 则本轮不注入任何记忆类资料。
        // 群聊这类共享通道必须传 false：记忆里有身份、项目、家庭细节，
        // 一旦进了群聊上下文，模型随时可能在不该提的场合说出来。
        val allowMemory = args.optBoolean("allow_memory", true)

        // ── 会话解析：显式 → 主对话 → 报错 ──
        val session = when {
            explicitId.isNotBlank() ->
                DesktopSessionStore.load(explicitId) ?: return err("找不到会话 $explicitId")
            else -> {
                val primaryId = runCatching {
                    net.xinkong.furagent.shared.wake.WakeStore
                        .load(DesktopPaths.dataDir()).primarySessionId
                }.getOrNull().orEmpty()
                if (primaryId.isBlank()) {
                    return err(
                        "未绑定主对话。先用 wake 工具 op=bind_session 绑定一个会话，" +
                            "或在本次调用里显式传 session_id。"
                    )
                }
                DesktopSessionStore.load(primaryId)
                    ?: return err("主对话 $primaryId 已在磁盘上找不到，请重新绑定")
            }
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
                onStreamCommit = {},
                // 以下三项唤醒传了、原先这里没传，是「跑飞」的直接原因
                sessionPrompt = session.systemPrompt.orEmpty(),
                sampling = session.sampling,
                maxLoopsOverride = MAX_LOOPS_EXTERNAL,
                allowTools = allowTools,
                allowMemory = allowMemory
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

    /**
     * 新建一个空白会话。
     *
     * 为什么要单独开一个工具：furagent_chat 不传 session_id 会回落到「主对话」，
     * 外部通道（QQ 群聊）第一条消息就会写进用户桌面端的主对话，
     * 还把主对话 id 记成「群会话」——相当于把用户的操作历史暴露给群里。
     * 有了一建会话的能力，桥接就能保证每个群/每个人一个独立会话。
     */
    private fun doNewSession(args: JSONObject): JSONObject {
        return try {
            val s = DesktopSessionStore.newSession()
            val title = args.optString("title", "").trim()
            val saved = if (title.isNotBlank()) {
                DesktopSessionStore.save(s.copy(title = title))
                s.copy(title = title)
            } else s
            UiRefreshBus.post(RefreshEvent.Sessions(saved.id))
            ok("会话ID：${saved.id}")
        } catch (e: Throwable) {
            err("新建会话失败：${e.message ?: e.javaClass.simpleName}")
        }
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

    private fun settingsJson(): JSONObject =
        JSONObject(java.io.File(DesktopPaths.configDir(), "settings.json").readText(Charsets.UTF_8))

    private fun doGetSettings(args: JSONObject): JSONObject {
        // 必须先递归脱敏再输出：profiles[].apiKey 等嵌套凭据绝不能泄露给 MCP 调用方。
        // SettingsContract.redact 返回新对象，不改磁盘/内存里的原始设置。
        val raw = try {
            settingsJson()
        } catch (e: Throwable) {
            return err("读取 settings.json 失败：${e.message}")
        }
        if (raw.length() == 0) return err("设置文件为空或不存在")
        val o = SettingsContract.redact(raw)
        val key = args.optString("key", "").trim()
        return ok(if (key.isNotBlank()) {
            if (o.has(key)) "$key = ${o[key]}" else "没有字段 $key"
        } else {
            o.toString(2)
        })
    }

    private fun doSetSetting(args: JSONObject): JSONObject {
        val key = args.optString("key", "").trim()
        if (key.isBlank()) return err("key 不能为空")
        if (!args.has("value")) return err("value 不能为空")
        val o = try {
            settingsJson()
        } catch (e: Throwable) {
            return err("读取 settings.json 失败：${e.message}")
        }
        if (o.length() == 0) return err("设置文件为空或不存在")
        val old = if (o.has(key)) SettingsContract.redactValue(key, o.get(key)) else "（不存在）"
        val value = args.get("value")
        // get_settings 返回的是脱敏占位符；拿它原样写回会毁掉真实 apiKey。
        // 与内置 settings 工具共用同一套还原 + 混淆逻辑，别在这里另写一份。
        if (key == "profiles" && value is JSONArray) {
            val oldProfiles = if (o.has("profiles")) o.optJSONArray("profiles") else null
            for (i in 0 until value.length()) {
                val p = value.optJSONObject(i) ?: continue
                val raw = p.optString("apiKey", "")
                when {
                    SettingsContract.isMasked(raw) -> {
                        val oldKey = oldProfiles?.optJSONObject(i)?.optString("apiKey", "") ?: ""
                        if (oldKey.isNotBlank()) p.put("apiKey", oldKey) else p.remove("apiKey")
                    }
                    raw.isNotBlank() -> p.put("apiKey", SecretCodec.obfuscate(raw))
                }
            }
        }
        o.put(key, value)
        return try {
            val dir = DesktopPaths.configDir()
            if (!dir.exists()) dir.mkdirs()
            java.io.File(dir, "settings.json").writeText(o.toString(2), Charsets.UTF_8)
            // 同步内存副本，避免运行中的旧值覆盖
            DesktopSettingsHolder.current = DesktopSettings.load()
            UiRefreshBus.post(RefreshEvent.Settings)
            ok("已设置 $key：$old → ${SettingsContract.redactValue(key, value)}（部分设置需重启生效）")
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
        return ok(
            McpExtras.memoryList(
                args.optString("query", "").trim(),
                args.optString("inject_mode", "").trim(),
                args.optInt("limit", 100)
            )
        )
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

    private fun doRules(args: JSONObject): JSONObject {
        val result = WorkbenchApi.rules(args)
            ?: return err("not a valid rules request")
        return if (result.success) ok(result.output) else err(result.output)
    }

    /** 只读诊断：把进程内的最后一轮用量回溯导出给 MCP 调用方。 */
    private fun doContextUsage(): JSONObject {
        val usage = ContextUsageStore.current()
        val trace = ContextTraceStore.current()
        val out = JSONObject()
        out.put("note", "Snapshot of the LAST agent request. Real API usage, when present, is authoritative; segment tokens are local estimates.")
        out.put("sessionId", trace.sessionId.ifBlank { usage.sessionId })
        out.put("loopIndex", trace.loopIndex)

        val segments = JSONArray()
        trace.entries.forEach { e ->
            segments.put(JSONObject().apply {
                put("label", e.label)
                put("category", e.category)
                put("chars", e.chars)
                put("tokens", e.tokens)
                put("preview", e.preview.take(120))
            })
        }
        out.put("segments", segments)

        out.put("estimated", JSONObject().apply {
            put("systemTokens", usage.systemTokens)
            put("toolsTokens", usage.toolsTokens)
            put("messagesTokens", usage.messagesTokens)
            put("connectorTokens", usage.connectorTokens)
            put("skillTokens", usage.skillTokens)
            put("total", usage.used)
            put("budgetK", usage.budgetK)
        })
        trace.apiUsage?.let { api ->
            out.put("realApiUsage", JSONObject().apply {
                put("promptTokens", api.promptTokens)
                put("completionTokens", api.completionTokens)
                put("totalTokens", api.totalTokens)
                put("cachedTokens", api.cachedTokens)
                put("source", api.source)
                put("real", api.real)
            })
        }
        out.put("cumulative", JSONObject().apply {
            put("promptTokens", trace.cumulativePromptTokens)
            put("completionTokens", trace.cumulativeCompletionTokens)
            put("totalTokens", trace.cumulativePromptTokens + trace.cumulativeCompletionTokens)
            put("apiCallCount", trace.apiCallCount)
        })
        out.put("loadedTools", JSONArray(trace.loadedTools))
        return ok(out.toString(2))
    }
}
