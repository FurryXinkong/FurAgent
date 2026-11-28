package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.wake.WakeEngine
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.wake.WakeSchedule
import org.json.JSONObject
import java.awt.Desktop

/**
 * `wake` 工具：让 AI 自己读写作息表、并且能立刻睡/醒。
 *
 * 这是"用户可以自定义、AI 也能按口味写"的入口：AI 收到
 * 「以后你每次睡两三个小时再起来喊我」这类要求时，直接用 op=patch 改配置，
 * 不用改代码。作息表字段很多（睡眠随机区间、活动/安静时段、冷却、预算、
 * 感知开关与敏感窗口黑名单、打断保护、风格、记忆去重……），
 * op=get 拿到的是完整结构，照着改就行。
 */
object WakeTools {

    const val TOOL_NAME = "wake"

    val TOOLS = listOf(
        ToolDef(
            name = TOOL_NAME,
            displayName = "Wake",
            description = "The assistant's own sleep/wake rhythm. mode=active answers only when the user calls it; " +
                    "mode=ambient also sleeps and wakes on its own schedule and may speak first when it wakes. " +
                    "While asleep it holds no request or connection; every wake is a fresh complete turn that ends and closes. " +
                    "All self-initiated turns read and write ONE primary conversation with its full history, so the prompt " +
                    "prefix stays stable and prompt caching keeps working; bind it once with op=bind_session. " +
                    "Personality, tone, how it addresses the user and favourite topics come from THAT CONVERSATION'S prompt " +
                    "(the per-conversation prompt feature), not from this tool — changing this schedule never changes who it is. " +
                    "ALL DURATIONS ARE INTEGER SECONDS (not minutes): a fast test rhythm is sleep.min_seconds=30, " +
                    "sleep.max_seconds=60, awake.min_seconds=10, awake.max_seconds=60, awake.cooldown_seconds=0, " +
                    "budget.per_hour=600. " +
                    "sleep.self_schedule defaults to true: after each wake the assistant writes NEXT_WAKE: <seconds> " +
                    "or NEXT_WAKE: never on its own final line to decide when it comes back; that line is a scheduling " +
                    "directive and is never shown to the user. The configured random interval is only the fallback when " +
                    "it gives no directive. NEVER force a fixed wake interval when the user asks it to behave like a person. " +
                    "DELIVERY: the assistant fully controls how it speaks. Set ALL FOUR delivery parameters from the user's " +
                    "request with op=patch (nested JSON): rhythm.burst = messages per wake (1-5); " +
                    "report.max_chars = maximum characters per message (20-2000); " +
                    "rhythm.burst_gap_seconds = gap between consecutive messages (0-60 seconds); " +
                    "rhythm.reply_delay_seconds = pause after waking before the first message (0-300 seconds). " +
                    "Example: {\"rhythm\":{\"burst\":3,\"burst_gap_seconds\":5,\"reply_delay_seconds\":2},\"report\":{\"max_chars\":180}}. " +
                    "The values are written straight into the shared wake schedule and take effect on the next wake. " +
                    "Schedule shape: enabled, mode, primary_session_id, " +
                    "sleep{min_seconds,max_seconds,random,self_schedule,prefer: uniform|short|long,follow_user_idle," +
                    "idle_seconds,wake_on_message,wake_after_return_seconds}, " +
                    "awake{min_seconds,max_seconds,cooldown_seconds}, " +
                    "rhythm{burst 1-5,burst_gap_seconds,reply_delay_seconds}, windows[{from,to}], quiet_hours[{from,to}], " +
                    "budget{per_hour,per_day}, signals{window,idle,screen_text,window_blocklist[]}, " +
                    "guard{skip_when_typing,typing_sleep_seconds 0-3600,skip_when_fullscreen}, " +
                    "report{to_session,tts,max_chars}, memory{avoid_repeat_hours 1-720}, model_profile_id. " +
                    "Repeat suppression is built in and cannot be switched off: every reply is compared with what was " +
                    "already said inside the memory window, and an equivalent line is dropped instead of sent, so the " +
                    "window only widens or narrows a guard that is always on. " +
                    "Times are HH:MM local clock. " +
                    "ops: status shows state, next transition, budget and the bound conversation; get returns the schedule JSON; " +
                    "patch merges only the keys you pass and then re-reads them, listing every key that did not take effect " +
                    "(clamped or misspelled) — read that list and use the real key names from the returned JSON; " +
                    "set replaces everything; bind_session binds the current conversation (or session_id) as the single primary one; " +
                    "unbind_session clears it; wake runs one wake pass now; sleep/pause/resume control the rhythm " +
                    "(pause is sticky: the user continuing to chat does not silently resume it); " +
                    "reset restores defaults; open opens the JSON file.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["status","get","patch","set","bind_session","unbind_session","wake","sleep","pause","resume","reset","open"]},"json":{"type":"string","description":"schedule JSON for op=set / op=patch. patch merges the keys you pass and keeps everything else"},"session_id":{"type":"string","description":"op=bind_session: conversation id to bind; empty means the current conversation"},"reason":{"type":"string","description":"short reason recorded by op=wake"}},"required":["op"]}"""
        )
    )

    data class ToolDef(val name: String, val displayName: String, val description: String, val paramsSchema: String)

    fun execute(args: JSONObject, currentSessionId: String = ""): ToolResult? =
        when (args.str("op").lowercase()) {
            "status" -> ToolResult.ok(WakeEngine.statusText())
            "get" -> ToolResult.ok(
                WakeEngine.schedule().toPrettyString() +
                        "\n\n# file: " + WakeEngine.configFile().absolutePath
            )
            "patch" -> applyJson(args.str("json"), merge = true)
            "set" -> applyJson(args.str("json"), merge = false)
            "bind_session" -> {
                val target = args.str("session_id").ifBlank { currentSessionId }
                if (target.isBlank()) {
                    ToolResult.fail("No conversation to bind. Pass session_id, or call this from inside a conversation.")
                } else {
                    val saved = WakeEngine.bindSession(target)
                    val title = runCatching { DesktopSessionStore.load(target)?.title }.getOrNull()
                    ToolResult.ok(
                        "Bound the primary conversation: $target" +
                                (if (title.isNullOrBlank()) "" else " ($title)") +
                                "\nAll self-initiated turns now read and write this conversation only, which keeps " +
                                "one stable context and lets prompt caching work.\n" +
                                saved.summary()
                    )
                }
            }
            "unbind_session" -> {
                val saved = WakeEngine.bindSession("")
                ToolResult.ok("Primary conversation cleared; self-initiated turns stay silent until you bind one.\n" + saved.summary())
            }
            "wake" -> {
                val reason = args.str("reason").ifBlank { "user woke you" }
                WakeEngine.wakeNow(reason)
                ToolResult.ok("Woke up.\n" + WakeEngine.statusText())
            }
            "sleep" -> {
                WakeEngine.sleepNow()
                ToolResult.ok("Sent back to sleep.\n" + WakeEngine.statusText())
            }
            "pause" -> {
                WakeEngine.pause()
                ToolResult.ok("Rhythm paused; it answers only when you speak to it.\n" + WakeEngine.statusText())
            }
            "resume" -> {
                WakeEngine.resume()
                ToolResult.ok("Rhythm resumed.\n" + WakeEngine.statusText())
            }
            "reset" -> {
                val saved = WakeEngine.save(WakeSchedule.DEFAULT)
                ToolResult.ok("Schedule reset to defaults.\n" + saved.toPrettyString())
            }
            "open" -> {
                val f = WakeEngine.configFile()
                if (!f.isFile) WakeEngine.save(WakeEngine.schedule())
                val opened = runCatching { Desktop.getDesktop().open(f.absoluteFile.parentFile) }.isSuccess
                ToolResult.ok(
                    "Schedule file: ${f.absolutePath}\n" +
                            if (opened) "Folder opened for you." else "Open that path manually to edit it."
                )
            }
            else -> ToolResult.fail(
                "op must be one of status / get / patch / set / bind_session / unbind_session / " +
                        "wake / sleep / pause / resume / reset / open."
            )
        }

    private fun applyJson(raw: String, merge: Boolean): ToolResult {
        val text = raw.trim()
        if (text.isEmpty()) {
            return ToolResult.fail(
                "json is required, e.g. {\"enabled\":true,\"mode\":\"ambient\"," +
                        "\"sleep\":{\"min_seconds\":5400,\"max_seconds\":14400,\"prefer\":\"long\"}}"
            )
        }
        val parsed = runCatching { JSONObject(text) }.getOrNull()
            ?: return ToolResult.fail("json must be a JSON object. Example: {\"enabled\":true,\"mode\":\"ambient\"}")
        val saved = if (merge) WakeEngine.patch(parsed.toString()) else WakeEngine.save(WakeSchedule.fromJson(parsed))

        // 写完回读一遍：配置有夹值和键名迁移，返回 "Saved" 不能证明值真的落地。
        // 这里把没生效的键直接列出来，避免再出现“patch 三次才生效”那种来回。
        val mismatched = if (merge) saved.verifyPatch(parsed.toString()) else emptyList()
        val mismatchText = if (mismatched.isEmpty()) "" else buildString {
            append("\n\n# 这些键没有按你给的值生效（超出安全范围会被夹住，键名写错则会被忽略）：\n")
            mismatched.forEach { append("- ").append(it).append('\n') }
            append("# 当前实际配置见下方 JSON；需要改就按下面真实的键名再 patch 一次。\n")
        }
        val warn = if (saved.hasPrimary()) "" else "\n\n# 还没绑定主对话：用 wake(op=bind_session) 绑定当前会话，否则它不会主动开口。"
        return ToolResult.ok("Saved.\n" + saved.summary() + mismatchText + warn + "\n\n" + saved.toPrettyString())
    }
}
