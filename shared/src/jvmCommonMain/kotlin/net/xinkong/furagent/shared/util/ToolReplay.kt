package net.xinkong.furagent.shared.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具调用重放（AI 侧「再执行」）的纯逻辑，Android + Desktop 共用。
 *
 * 背景：AI 想重跑一个工具（例如一整段 shell/python 脚本、复杂 JSON 的 http_request），
 * 原本必须在新的 tool_call 里把整段参数重新生成一遍——冗余、耗 token，且参数没存下来时
 * 还得重新构造。本模块让 AI 只需给一个短引用（call_id / last / last_for_tool），
 * 系统从本轮 messages 历史里取回该次调用的【原始参数】再执行。
 *
 * 数据来源是发给模型 API 的 messages 数组：其中 assistant.tool_calls 含原始 arguments JSON
 * （见 Agent.kt / DesktopAgent.kt 的 cleanAssistant / toolCallsForApi 构造），比从 UI 显示文本
 * （ChatMessage.content，经 prettyJson 格式化）还原可靠——这里取到的是未被格式化改写的参数。
 *
 * 本对象是纯函数，不执行工具、不碰 Android/Compose，便于单测。执行由两端主循环的
 * `reexecute` 分支调用本对象定位后，再走正常 execute 路径。
 */
object ToolReplay {

    /** 从历史里定位到的一次可重放调用。 */
    data class Resolved(
        val callId: String,
        val name: String,
        val arguments: JSONObject
    )

    /**
     * 重放请求的结果：成功带 [resolved]，失败带 [error]（可直接回给 AI）。
     */
    data class Result(val resolved: Resolved?, val error: String?) {
        val ok: Boolean get() = resolved != null
    }

    /**
     * 从 messages 历史里定位要重放的 tool_call。
     *
     * @param messages 发给模型的完整 messages 数组（含 assistant.tool_calls）
     * @param req reexecute 工具的参数：
     *   - call_id：精确指定某次 tool_call 的 id（最稳，模型从 tool_call 结果旁能看到）
     *   - last：true → 重放最近一次工具调用
     *   - last_for_tool：工具名 → 重放最近一次该工具的调用
     *   三者都不给时默认 last。
     *   - overrides：可选 JSON 对象，只覆盖指定的顶层参数（其余沿用原始值）
     *   - exclude_name：要排除的工具名（通常传 "reexecute" 自身，避免重放到自己）
     */
    fun resolve(messages: JSONArray, req: JSONObject, excludeName: String = "reexecute"): Result {
        val callId = req.optString("call_id", "").trim()
        val lastForTool = req.optString("last_for_tool", "").trim()

        // 按时间顺序收集所有 assistant.tool_calls（跳过 reexecute 自身与元工具）
        val calls = ArrayList<Resolved>()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role", "") != "assistant") continue
            val tcs = m.optJSONArray("tool_calls") ?: continue
            for (j in 0 until tcs.length()) {
                val tc = tcs.optJSONObject(j) ?: continue
                val fn = tc.optJSONObject("function") ?: continue
                val name = fn.optString("name", "").trim()
                if (name.isBlank()) continue
                if (name == excludeName) continue
                if (name == "tool_search" || name == "tool_load") continue
                // ask_user is interactive: replaying it without the original chat card
                // produces "unknown tool" or a dangling prompt. Never replay it.
                if (name == "ask_user") continue
                val id = tc.optString("id", "").trim()
                val raw = fn.optString("arguments", "{}")
                val args = try {
                    val parsed = JSONObject(sanitize(raw))
                    parsed
                } catch (_: Exception) {
                    JSONObject()
                }
                calls.add(Resolved(id, name, args))
            }
        }

        if (calls.isEmpty()) {
            return Result(null, "没有可重放的工具调用：本次会话此前还没有执行过任何工具。")
        }

        val target: Resolved? = when {
            callId.isNotBlank() -> calls.lastOrNull { it.callId == callId }
            lastForTool.isNotBlank() -> calls.lastOrNull { it.name == lastForTool }
            else -> calls.last()
        }

        if (target == null) {
            val hint = if (callId.isNotBlank()) "call_id=$callId" else "last_for_tool=$lastForTool"
            val available = calls.takeLast(8).joinToString(", ") { "${it.name}(${it.callId})" }
            return Result(
                null,
                "找不到要重放的工具调用（$hint）。最近可用的调用：$available"
            )
        }

        // 应用 overrides：只覆盖显式传入的顶层键，其余沿用原始值
        val overrides = req.optJSONObject("overrides")
        val finalArgs = if (overrides != null && overrides.length() > 0) {
            val merged = JSONObject(target.arguments.toString())
            for (k in overrides.keys()) {
                merged.put(k, overrides.opt(k))
            }
            merged
        } else {
            target.arguments
        }

        return Result(target.copy(arguments = finalArgs), null)
    }

    /** reexecute 工具描述（AI 侧「再执行」，短参数复用原始参数）。 */
    const val DESCRIPTION: String =
        "重放（再执行）本会话此前的一次工具调用，无需重新写完整参数。" +
        "当你需要再次运行同一段脚本/命令/请求（尤其是长脚本、复杂 JSON）时用这个，" +
        "避免重复生成整段参数、节省 token。\n" +
        "定位方式三选一：call_id（精确指定某次调用的 id，最稳）/ " +
        "last_for_tool（重放最近一次某工具，如 last_for_tool=\"execute_command\"）/ " +
        "last=true（重放最近一次工具调用，默认）。\n" +
        "overrides：可选对象，只改你指定的顶层参数，其余沿用原始值" +
        "（例如重跑同一脚本但换个路径：overrides={\"path\":\"/sdcard/new.txt\"}）。\n" +
        "返回的是被重放工具的原样输出，按它判断成败。不要重放 tool_search/tool_load/ask_user。"

    /** reexecute 的 parameters schema（object + 可选字段）。 */
    fun parametersSchema(): JSONObject = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply {
            put("call_id", JSONObject().apply {
                put("type", "string")
                put("description", "要重放的 tool_call id（来自历史工具调用）。最精确的定位方式。")
            })
            put("last_for_tool", JSONObject().apply {
                put("type", "string")
                put("description", "重放最近一次该名字的工具调用，如 execute_command / python / http_request。")
            })
            put("last", JSONObject().apply {
                put("type", "boolean")
                put("description", "true 表示重放最近一次工具调用（默认行为）。")
            })
            put("overrides", JSONObject().apply {
                put("type", "object")
                put("description", "可选：只覆盖指定的顶层参数，其余沿用原始参数。用于「同一脚本换个参数再跑」。")
            })
        })
    }

    /** 清理参数 JSON 里可能混入的控制字符（与两端主循环口径一致）。 */
    private fun sanitize(raw: String): String {
        val sb = StringBuilder(raw.length)
        var inString = false
        var escaped = false
        for (c in raw) {
            when {
                escaped -> { sb.append(c); escaped = false }
                c == '\\' && inString -> { sb.append(c); escaped = true }
                c == '"' -> { inString = !inString; sb.append(c) }
                c < ' ' -> sb.append(' ')
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }
}
