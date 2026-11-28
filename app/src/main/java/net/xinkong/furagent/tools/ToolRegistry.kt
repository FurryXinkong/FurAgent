package net.xinkong.furagent.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.core.ConfirmationBroker
import net.xinkong.furagent.core.runAgentTurn
import net.xinkong.furagent.data.*
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.data.Session
import net.xinkong.furagent.shared.tools.*
import net.xinkong.furagent.shared.util.*
import org.json.JSONArray
import org.json.JSONObject

const val MAX_FILE_READ = 1_000_000L
const val MAX_FILE_PREVIEW = 20_000

/** 需要多模态（vision）能力才能正确工作的工具集合 */
internal val VISION_TOOLS: Set<String> = setOf("screenshot", "view_image")

val SDCARD_PATH: String by lazy {
    try {
        android.os.Environment.getExternalStorageDirectory().absolutePath
    } catch (_: Exception) { "/sdcard" }
}

/**
 * 取一个可写的输出目录，带权限回退。
 *
 * 旧实现直接 File(SDCARD_PATH, "FurAgent/xxx")，在 Android 11+ 分区存储
 * 或用户拒绝存储权限时，mkdirs() 静默返回 false，后续写入抛
 * FileNotFoundException，报错信息完全看不出是权限问题。
 *
 * 回退顺序：
 *   1. {SDCARD}/FurAgent/{sub}   外部存储（用户可见，首选）
 *   2. {app 私有}/FurAgent/{sub} 应用专属目录（无需任何权限，一定可写）
 *
 * @param context 用于拿私有目录
 * @param sub 子目录名，如 "images" / "exports" / "temp"
 */
fun outputDir(context: Context, sub: String): java.io.File {
    val external = java.io.File(SDCARD_PATH, "FurAgent/$sub")
    if (external.isDirectory || external.mkdirs()) return external
    val fallback = java.io.File(context.filesDir, "FurAgent/$sub")
    fallback.mkdirs()
    return fallback
}

    /**
     * displayName() 里硬编码的特殊工具名。
     *
     * 必须与 findToolNameByDisplay() 共用同一张表：
     * 之前 displayName() 里写 if (name == "pytool") return "自定义脚本"，
     * findToolNameByDisplay() 里又手写一遍 when 分支，两处容易漂移，
     * 一旦漂移历史回放就会把中文名当工具名发给 API。
     */
    private val SPECIAL_DISPLAY_NAMES: Map<String, String> = mapOf(
        "pytool" to "自定义脚本",
        "python" to "执行 Python 代码",
        "history" to "修改历史",
        "reexecute" to "再执行"
    )

    private val PRIVATE_TOOL_DISPLAY_NAMES: Map<String, String> = mapOf(
    "app" to "应用",
    "device" to "设备",
    "calendar" to "日程",
    "schedule" to "定时任务",
    "startup_item" to "启动项",
    "workflow" to "工作流",
    "memory" to "记忆",
    "diary" to "工作日记",
    "kb" to "知识库管理",
    "kb_search" to "知识库检索",
    "config_sync" to "配置同步",
    "mcp_manage" to "MCP 管理",
    "web" to "联网",
    "file_op" to "文件操作",
    "zip" to "压缩包",
    "base64" to "Base64",
    "pc" to "电脑互联",
    "set_alarm" to "设置闹钟",
    "execute_shell" to "执行 Shell",
    "get_location" to "获取位置",
    "add_contact" to "新建联系人",
    "download_file" to "下载文件",
    "screenshot" to "截图",
    "view_image" to "查看图片",
    "media_session" to "媒体控制",
    "notifications" to "通知",
    "ui" to "屏幕控制",
    "termux" to "Termux",
    "generate_image" to "AI 生图"
)

private val RAW_PRIVATE_TOOLS_JSON = $$"""
[
  {"type":"function","function":{"name":"app","description":"App management. op=list lists installed apps (can filter by keyword); op=open launches an app (requires package_name, list first if unsure); op=open_url opens a URL in the browser; op=running lists currently running apps (requires Shizuku permission).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["list","open","open_url","running"]},"keyword":{"type":"string"},"limit":{"type":"integer"},"package_name":{"type":"string"},"app_name":{"type":"string"},"url":{"type":"string"}},"required":["op"]}}},
  {"type":"function","function":{"name":"device","description":"Device info and notifications. op=status reads device status (battery/storage/memory/network); op=info reads detailed device info (model/Android version/ABI/screen etc., use this when detailed model info is needed); op=clipboard_read reads the clipboard; op=clipboard_write writes to the clipboard (requires text); op=notify sends a system notification (requires title and content).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["status","info","clipboard_read","clipboard_write","notify"]},"text":{"type":"string"},"title":{"type":"string"},"content":{"type":"string"}},"required":["op"]}}},
  {"type":"function","function":{"name":"calendar","description":"Calendar events. op=add opens the system new-event page (title + start_time, optional end_time, user must manually confirm to save); op=read reads events in a specified time range (optional start_time / end_time / limit).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["add","read"]},"title":{"type":"string"},"start_time":{"type":"string"},"end_time":{"type":"string"},"limit":{"type":"integer"}},"required":["op"]}}},
  {"type":"function","function":{"name":"startup_item","description":"Manage FurAgent startup items — scripts/commands that run automatically when FurAgent starts. op=list lists all items; op=add creates one (name, type, target; type=builtin_script / command / external_script; optional args, timeout_sec, enabled, order); op=update modifies by item_id; op=remove / toggle / run by item_id. Use when the user asks to set up something to run on FurAgent startup.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["list","add","update","remove","toggle","run"]},"item_id":{"type":"string"},"name":{"type":"string"},"type":{"type":"string","enum":["builtin_script","command","external_script"]},"target":{"type":"string"},"args":{"type":"string"},"timeout_sec":{"type":"integer"},"enabled":{"type":"boolean"},"order":{"type":"integer"}},"required":["op"]}}},
  {"type":"function","function":{"name":"schedule","description":"Scheduled tasks (second-level polling / cron / condition-triggered). op=create creates a task (action supports open_app / run_command / notify / run_workflow / run_tool / run_agent, can include repeat_mode / interval_seconds / cron_expression / conditions; run_agent makes the AI proactively speak on a schedule, requires prompt, can include session_id to write back to the session; run_tool requires tool_name); op=list lists all tasks; op=cancel cancels by task_id or keyword. Prefer this for all time/interval/condition-triggered needs.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["create","list","cancel"]},"action":{"type":"string"},"description":{"type":"string"},"package_name":{"type":"string"},"app_name":{"type":"string"},"command":{"type":"string"},"tool_name":{"type":"string"},"tool_args":{"type":"string"},"prompt":{"type":"string"},"session_id":{"type":"string"},"notification_title":{"type":"string"},"notification_content":{"type":"string"},"workflow_name":{"type":"string"},"trigger_time":{"type":"string"},"delay_seconds":{"type":"integer"},"repeat_mode":{"type":"string"},"interval_seconds":{"type":"integer"},"cron_expression":{"type":"string"},"repeat_days":{"type":"string"},"conditions":{"type":"array","items":{"type":"object","properties":{"type":{"type":"string"},"operator":{"type":"string"},"value":{"type":"string"},"value2":{"type":"string"}}}},"condition_mode":{"type":"string"},"skip_if_not_met":{"type":"boolean"},"task_id":{"type":"string"},"keyword":{"type":"string"}},"required":["op"]}}},
  {"type":"function","function":{"name":"workflow","description":"Workflow management. op=create creates or updates a workflow (requires name and steps_json); op=delete deletes by name; op=list lists all workflows; op=run executes a specified workflow (requires name, optional params).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["create","delete","list","run"]},"name":{"type":"string"},"description":{"type":"string"},"params":{"type":"object"},"steps_json":{"type":"string"}},"required":["op"]}}},
  {"type":"function","function":{"name":"memory","description":"Long-term memory management. op=save saves a memory (content, optional inject_mode=always|query, observed_at=information time point; pass memory_id to overwrite that entry instead of creating a new one, fails if id not found); op=set_mode changes the injection mode of an existing memory (requires memory_id + inject_mode); op=recall searches by query (empty query lists all); op=list lists all memories (with ID and time); op=delete deletes by memory_id or keyword. inject_mode=always means resident in every round's prompt, query means indexed for retrieval only, not resident (saves more tokens). When omitted, auto-detects: identity/preferences/taboos are resident, [project]/[log]/session summaries are query-only. observed_at is the date when the situation reflected by this information occurred (YYYY-MM-DD, YYYY-MM or YYYY also allowed), only fill when the content clearly refers to a past time, e.g. \"used Xiaomi 15 in 2024\" → 2024; do not fill when describing current facts. When saving project/workspace materials start with [project], recent work logs start with [log]; rules the user explicitly requests as \"always do this from now on\" start with [preference]. Proactively save when the user reveals their name, occupation, preferences, habits, taboos, or explicitly corrects your facts; don't wait for the user to say \"remember\". Memories are scoped to the current conversation group by default; pass scope=global to store a fact shared across all groups (e.g. stable user preferences). recall/list/delete only see the current group plus global memories.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["save","set_mode","recall","list","delete"]},"content":{"type":"string"},"inject_mode":{"type":"string","enum":["always","query"]},"observed_at":{"type":"string","description":"Information time point YYYY-MM-DD/YYYY-MM/YYYY, fill only when the content clearly refers to the past"},"query":{"type":"string"},"memory_id":{"type":"string"},"keyword":{"type":"string"},"scope":{"type":"string","enum":["group","global"],"description":"group (default) stores in the current conversation group; global stores a fact visible in all groups"}},"required":["op"]}}},
  {"type":"function","function":{"name":"diary","description":"Work diary (archived by day, one entry per day). op=write writes a diary entry (requires title and content, optional tags array): call once after a task is truly completed, content should clearly state \"what the user wanted → how it was done → which files/commands were changed → result → pitfalls and conclusions → what to continue next time\", no empty talk. op=read reads diary entries (date=yyyy-MM-dd specifies a day, omitted reads the last days days, default 1 day; optional keyword keeps only entries containing that word). op=list lists dates that have diary entries. When the user asks \"where did we last leave off\" or resumes a cross-day task, call op=read first.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["write","read","list"]},"title":{"type":"string"},"content":{"type":"string"},"tags":{"type":"array","items":{"type":"string"}},"date":{"type":"string"},"keyword":{"type":"string"},"days":{"type":"integer"},"limit":{"type":"integer"}},"required":["op"]}}},
  $${McpManageContract.functionSchema(android = true)},
  {"type":"function","function":{"name":"web","description":"Networking tools. op=search searches (up to 8 results, paginate with page; optional engine=bing/baidu/360 to specify the search source, if omitted auto-falls back in the order 360 → Baidu → Bing); op=fetch grabs the main text of a given URL (max_length controls length, default 8000, supports passing selector to precisely extract page nodes with a CSS selector). When the user provides a URL and asks to summarize or view its content, use fetch directly to grab the main text; don't rely only on search snippets. op=research does deep multi-step research on a topic (pass the topic as query).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["search","fetch","research"]},"query":{"type":"string"},"page":{"type":"integer"},"engine":{"type":"string","enum":["bing","baidu","360"]},"url":{"type":"string"},"max_length":{"type":"integer"},"selector":{"type":"string"}},"required":["op"]}}},
  {"type":"function","function":{"name":"file_op","description":"File operations (write operations, confirmation required). op=create creates a new file (path + content); op=delete deletes (supports batch: paths array of paths, or a single path, or dir + glob recursive matching, e.g. dir=/sdcard/Download glob=*.tmp; include_dirs=true also matches directories); op=rename renames or moves (old_path + new_path); op=copy copies (source + dest); op=edit overwrites an existing file (path + content). Deletes go to the recycle bin and are recoverable, up to 500 targets at a time.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["create","delete","rename","copy","edit"]},"path":{"type":"string"},"paths":{"type":"array","items":{"type":"string"},"description":"Array of target paths for batch deletion"},"dir":{"type":"string","description":"Directory used with glob for batch deletion"},"glob":{"type":"string","description":"Filename match under dir, e.g. *.tmp, default *"},"include_dirs":{"type":"boolean","description":"Whether to include directories when matching with dir+glob, default false"},"max_depth":{"type":"integer","description":"Recursion depth for dir+glob matching, default 15"},"max_targets":{"type":"integer","description":"Max targets per batch, default 500, range 1-2000"},"content":{"type":"string"},"old_path":{"type":"string"},"new_path":{"type":"string"},"source":{"type":"string"},"dest":{"type":"string"},"overwrite":{"type":"boolean","description":"Overwrite an existing target for copy/rename, default false"}},"required":["op"]}}},
  {"type":"function","function":{"name":"zip","description":"Compression and extraction. op=zip compresses a directory into a zip (source_dir + output_zip); op=unzip extracts a zip (zip_path + target_dir). Confirmation required.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["zip","unzip"]},"source_dir":{"type":"string"},"output_zip":{"type":"string"},"zip_path":{"type":"string"},"target_dir":{"type":"string"}},"required":["op"]}}},
  {"type":"function","function":{"name":"base64","description":"Base64 encode/decode. op=decode decodes a base64 string into a file (content + save_path); op=encode encodes a local file into base64 (path, optional max_size_kb default 512).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["decode","encode"]},"content":{"type":"string"},"save_path":{"type":"string"},"path":{"type":"string"},"max_size_kb":{"type":"integer"}},"required":["op"]}}},
  {"type":"function","function":{"name":"pc","description":"Interconnect with the PC-side FurAgent (must first enable and connect in settings). op=status checks connection status; op=list_tools lists PC-side tools; op=call makes the PC execute a tool; op=send_file sends a file to the PC; op=receive_file receives a file from the PC; op=wake wakes the PC via WOL; op=known lists PCs connected before; op=relay relays a file to another device through the PC; op=relay_status queries the relay result; op=peers lists online devices seen through the PC; op=sync two-device data sync (decentralized LWW, newest wins): action=status compares both sides, push phone→PC, pull PC→phone, both bidirectional merge, defaults to confirm=true to write to disk (pass false to preview first). Sync includes sessions/memory/knowledge base/playbook/scripts/diary/MCP; parameter sections takes a comma-separated subset of sessions,memory,kb,playbook,mcp,diary,scripts (default=all), so pass sections=memory to sync memories only. op=disconnect pauses the bridge and stops auto sync; op=connect reconnects with the configured PC IP/port; op=auto_sync turns automatic sync on/off (enabled=true/false, omit to flip) - use it before manual cleanup so auto sync cannot overwrite your edits. When offline each side uses local data, merged on reconnect. See parameters for each op's arguments.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["status","list_tools","call","send_file","receive_file","wake","known","relay","relay_status","peers","sync","disconnect","connect","auto_sync"]},"tool":{"type":"string"},"args":{"type":"object"},"timeout":{"type":"integer"},"local_path":{"type":"string"},"remote_path":{"type":"string"},"mac":{"type":"string"},"broadcast":{"type":"string"},"target":{"type":"string"},"relay_id":{"type":"string"},"action":{"type":"string"},"sections":{"type":"string","description":"Comma-separated subset: sessions,memory,kb,playbook,mcp,diary,scripts; default=all"},"confirm":{"type":"boolean"},"enabled":{"type":"boolean","description":"auto_sync op: true=on, false=off, omit to flip"}},"required":["op"]}}},
  {"type":"function","function":{"name":"set_alarm","description":"Set a system alarm.","parameters":{"type":"object","properties":{"hour":{"type":"integer"},"minute":{"type":"integer"},"label":{"type":"string"}},"required":["hour","minute"]}}},
  {"type":"function","function":{"name":"execute_shell","description":"Execute a shell command via Shizuku. Confirmation required.","parameters":{"type":"object","properties":{"command":{"type":"string"},"timeout":{"type":"integer"}},"required":["command"]}}},
  {"type":"function","function":{"name":"get_location","description":"Get current latitude/longitude and a human-readable address.","parameters":{"type":"object","properties":{}}}},
  {"type":"function","function":{"name":"add_contact","description":"Open the system new-contact page.","parameters":{"type":"object","properties":{"name":{"type":"string"},"phone":{"type":"string"}},"required":["name"]}}},
  {"type":"function","function":{"name":"download_file","description":"Download a file from a URL. Supports multi-threaded segmented acceleration, resumable downloads, and proxy (VPN). [Thread count] The threads parameter is judged by you (the AI) per situation: use 1 for small files (<1MB); use 4~8 for large files (>10MB) when the server supports Range; if unsure use 1 (safest). When the server doesn't support Range it automatically falls back to single-thread. [Proxy] When a VPN is needed pass proxy, e.g. http://127.0.0.1:7890; if omitted it automatically reads environment variables HTTP_PROXY/HTTPS_PROXY. Confirmation required.","parameters":{"type":"object","properties":{"url":{"type":"string","description":"Download URL"},"save_path":{"type":"string","description":"Save path"},"threads":{"type":"integer","description":"Number of download threads, judged by the AI. Default 1. Use 4~8 for large files, automatically falls back to 1 when the server doesn't support Range"},"proxy":{"type":"string","description":"Optional proxy, e.g. http://127.0.0.1:7890 (VPN). If omitted, reads environment variables HTTP_PROXY/HTTPS_PROXY"},"resume":{"type":"boolean","description":"Resumable download, default false"}},"required":["url","save_path"]}}},
  {"type":"function","function":{"name":"generate_image","description":"Generate an image with AI and save it locally. You must first select an image-generation model in \"Settings → Text-to-Image Model\". Returns the image path after generation, viewable with view_image. [Save location] Recommended to save to /sdcard/FurAgent/images/. save_path can be omitted; when omitted it automatically saves under /sdcard/FurAgent/images/ (named with a timestamp).","parameters":{"type":"object","properties":{"prompt":{"type":"string","description":"Image description (the more specific the better)"},"save_path":{"type":"string","description":"Save path. Recommended to save to /sdcard/FurAgent/images/xxx.png. Can be omitted"},"size":{"type":"string","description":"Size, e.g. 1024x1024 / 1024x1536 / 1792x1024, default 1024x1024"},"model":{"type":"string","description":"Optional, overrides the image-generation model name in the config"}},"required":["prompt"]}}},
  {"type":"function","function":{"name":"screenshot","description":"Capture the current screen and attach it to the next round's context. Requires Shizuku permission + the current model supporting image input.","parameters":{"type":"object","properties":{}}}},
  {"type":"function","function":{"name":"view_image","description":"Load a local image and attach it to the next round's context. Requires the current model to support image input.","parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}},
  {"type":"function","function":{"name":"media_session","description":"Read and control media playback on the phone (music/podcasts/video). op=status lists active media sessions; op=now reads current playback info; op=play/pause/toggle play/pause; op=next/prev skip tracks; op=stop stops; op=seek seeks. Optional target specifies a package name; if omitted it automatically selects the currently playing one. Before first use the user must enable \"Notification Access\" for FurAgent in system settings.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["status","now","play","pause","toggle","next","prev","stop","seek"]},"target":{"type":"string"},"include_art":{"type":"boolean"},"position_seconds":{"type":"number"}},"required":["op"]}}},
  {"type":"function","function":{"name":"notifications","description":"Read notifications on the phone. op=list lists recent notifications (limit default 30, max 100, includes app name/title/content/time); op=clear clears cached notifications. Before first use the user must enable \"Notification Access\" for FurAgent in system settings (same permission as media_session).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["list","clear"]},"limit":{"type":"integer"}},"required":["op"]}}},
  {"type":"function","function":{"name":"ui","description":"Screen control. Directly read/write the on-screen UI element tree and operate on it, without relying on screenshots, low token consumption, and coordinates unaffected by window movement. Requires the user to first enable the \"FurAgent Screen Control\" accessibility service in system settings.\n\n[Prefer low-round-trip ops, don't dump all the time]\n- op=query: **values only, no tree**. Filters nodes by conditions then projects them via fields into a minimal list. For scenarios like reading chat history, reading lists, reading prices — \"I only want to know the content\" — always use this, don't dump. Example: query(resource_id=\"...:id/message_tv\", fields=[\"text\"], max_results=20) gets 20 messages in one shot.\n- op=action: **supports node_id-free operation**, just give text / resource_id / class_name and it can click, internally taking the first match. Saves the round of \"find first to get id\".\n- op=wait: waits for text to appear/disappear, for the window to switch to a package, or for the UI to settle. After a page transition don't dump immediately to probe, wait first.\n- op=batch: submits multiple steps at once (click → wait → input → click again), executed locally in order, returns only a summary. Compresses a ten-step task into one or two rounds.\n- op=dump: use only once when you **don't know what the screen looks like**; once you understand the structure switch to query/action. view parameter: text (visible text lines only, cheapest) | interactive (only clickable/editable/checkable nodes with ids) | full (complete UI tree, default). Start with text or interactive; use full only if you cannot find what you need.\n\n[op reference] status: service status; dump: full UI tree; find: locate elements (with id, suitable for precise follow-up operations); query: precise value retrieval; action: operate on elements; gesture: gestures; global: system actions (back/home/recents/notifications…); wait: conditional wait; batch: batch execution.\n\n[Location conditions (common to query/find/action, AND semantics)] text / text_exact / regex / class_name / resource_id / clickable / editable / scrollable / enabled. Exception for action's SET_TEXT: text is the text to input, not a location condition; use resource_id / class_name / editable instead.\n\n[Notes] node_id is valid only until the next dump/find/query; reacquire it after UI changes. Elements marked (invisible) in the UI tree are currently not visible; don't act on them directly, first confirm they are visible. {gN} marks that these nodes come from the same flattened parent container (a row of a RecyclerView, a group of Tabs in a TabLayout); nodes in the same group are usually siblings, distinguish them by order or text.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["status","dump","find","query","action","gesture","global","wait","batch"],"description":"The operation to perform"},"max_depth":{"type":"integer","description":"Maximum dump depth, default 30"},"max_nodes":{"type":"integer","description":"Maximum number of dump nodes, default 4000"},"view":{"type":"string","enum":["text","interactive","full"],"description":"dump-view detail: text (visible text lines, cheapest) | interactive (clickable/editable nodes with ids) | full (complete UI tree, default). Start with text or interactive."},"text":{"type":"string","description":"Location text (substring match). For action's set_text this is the text to input"},"text_exact":{"type":"boolean","description":"Exact match for text, default false (substring match)"},"regex":{"type":"string","description":"Regex match for text"},"class_name":{"type":"string","description":"Substring match for class name, e.g. EditText"},"resource_id":{"type":"string","description":"Substring match for widget id, e.g. com.tencent.mm:id/xxx"},"clickable":{"type":"boolean","description":"Only match clickable elements"},"editable":{"type":"boolean","description":"Only match editable elements (input fields)"},"scrollable":{"type":"boolean","description":"Only match scrollable elements (lists/scroll containers)"},"enabled":{"type":"boolean","description":"Only match enabled/disabled elements"},"max_results":{"type":"integer","description":"Maximum number of results to return, default 50, cap 500"},"fields":{"type":"array","items":{"type":"string","enum":["text","text_raw","desc","hint","id","class","bounds","checked","selected","enabled","clickable","editable","package"]},"description":"query-only: return only these fields. Default [text] (falls back to contentDesc / hint when text is empty). For reading messages, passing only [text] saves the most tokens"},"with_id":{"type":"boolean","description":"query-only: include node_id, convenient for subsequent actions on the same batch of elements. Default false"},"node_id":{"type":"string","description":"Element id (returned by dump/find/query). When given, no other location conditions are needed"},"action":{"type":"string","description":"Node action: click / long_click / set_text / scroll_forward / scroll_backward / focus / check / uncheck / select / clear_text / paste etc."},"type":{"type":"string","description":"Gesture type: tap / long_press / swipe"},"x":{"type":"integer","description":"x pixel coordinate for tap / long_press"},"y":{"type":"integer","description":"y pixel coordinate for tap / long_press"},"start_x":{"type":"integer"},"start_y":{"type":"integer"},"end_x":{"type":"integer"},"end_y":{"type":"integer"},"duration_ms":{"type":"integer","description":"Gesture duration in milliseconds; also used for sleep steps"},"timeout_ms":{"type":"integer","description":"wait timeout, default 8000, range 300~60000"},"interval_ms":{"type":"integer","description":"wait polling interval, default 250"},"package_name":{"type":"string","description":"Two meanings, distinguished by op: ① query/find/action — only match nodes from this package name (used to exclude FurAgent's own floating panel, e.g. com.tencent.mm); ② wait — wait for the foreground window to switch to this package name"},"stable_ms":{"type":"integer","description":"wait-only: wait for the UI to have no structural changes for N consecutive milliseconds (transition/list loading complete)"},"gone":{"type":"boolean","description":"wait-only: true means wait for text to disappear, default false means wait for it to appear"},"steps":{"type":"array","description":"batch-only: array of steps, up to 30 steps. Each step is an object; action can be a node action (click/set_text…), wait, sleep, global/back/home/recents, gesture/tap/swipe/long_press. Example: [{\"action\":\"click\",\"text\":\"Login\"},{\"action\":\"wait\",\"text\":\"Home\",\"timeout_ms\":5000},{\"action\":\"set_text\",\"resource_id\":\"...:id/input\",\"text\":\"Hello\"}]","items":{"type":"object","properties":{"action":{"type":"string"},"text":{"type":"string"},"resource_id":{"type":"string"},"class_name":{"type":"string"},"node_id":{"type":"string"},"ms":{"type":"integer","description":"sleep milliseconds"},"timeout_ms":{"type":"integer"},"x":{"type":"integer"},"y":{"type":"integer"},"type":{"type":"string"}},"required":["action"]}},"continue_on_error":{"type":"boolean","description":"batch-only: whether to continue after a step fails, default false (stop on error)"}},"required":["op"]}}},
  {"type":"function","function":{"name":"termux","description":"Execute commands in the Linux environment provided by Termux.\n\n[Difference from execute_shell] execute_shell goes through Shizuku, with identity shell(2000); it can change system settings and read system state, but cannot see Termux's $PREFIX and cannot call python/git/node and other things installed in Termux. termux is the reverse: the process is forked by Termux under its own uid and its own environment, with $PREFIX/$PATH/$HOME all injected by Termux, so **just write the program name directly in the command, no absolute path needed**, exactly like typing it manually in Termux. Use this to run python scripts, or to use git, node, gcc.\n\n[op reference]\n- status: diagnostics. Reports item by item whether it is installed / version sufficient / RUN_COMMAND granted / **local HTTP server online** / actually executable / network access working, with raw diagnostic text on failure. When the user says \"termux doesn't work\", run this first.\n- run: executes a shell command (command, passed to sh -c). Returns stdout / stderr / exit code.\n- run_py: executes Python directly. Pass code (inline code) or path (.py file), one of the two. To run a piece of Python logic, parse json, compute data, or call a pip-installed library **prefer this**, don't first heredoc to a file then bash it (saves a round and avoids quote-escaping pitfalls). Inline code shouldn't hardcode changing data; take values from parameters/environment where possible.\n- install_pkg: installs packages with pkg install -y (packages array); on failure it automatically runs pkg update once and retries. For long installs like python set timeout_ms to 300000.\n- setup: returns a one-line command to start the local HTTP server, for guiding the user. It installs python, writes the server script, stays resident at 127.0.0.1 and self-checks. **This step must be pasted by the user in Termux once**, a third-party App cannot start a process as Termux's uid.\n\n[Channel] Prefer the local HTTP server (127.0.0.1:8765, resident process, not subject to Android background restrictions). Only fall back to RUN_COMMAND when the server is not up — that path relies on startForegroundService, which Android 12+ rejects when Termux is in the background, showing symptoms like \"config all correct but keeps timing out, command not executing\". So on timeouts don't rush to have the user change config; first check which channel op=status reports.\n\n[Prerequisites] The HTTP channel only requires the user to have run the setup command once in Termux (install python + start server). Falling back to RUN_COMMAND additionally requires Termux 0.109+, RUN_COMMAND granted, allow-external-apps enabled, and Termux swiped away and reopened once. op=status will state exactly which step is missing; guide the user to \"Settings → Enhanced Components\" per the hint, don't make them find paths or change config themselves.\n\n[Read error messages, don't guess] The tool has already classified failures: \"command not executed / even output file not created\" = channel not connected, an allow-external-apps or version issue; \"started executing but didn't finish\" = channel fine, just a timeout, increase timeout_ms, don't change config; \"executed but result failed to return\" = channel fine, return path broken, have the user run termux-setup-storage.\n\n[Network] The process triggered by RUN_COMMAND has the same uid and the same INTERNET permission as typing a command manually in Termux; it won't lose network just because it was \"triggered via Intent\". What actually cuts network is the system's background policy for the Termux app (background data restrictions / data saver / battery optimization). So when pkg, pip, curl fail, first confirm network and system background policy; don't rush to switch channels or have the user change paths. The control channel itself doesn't depend on the network; local commands run as usual.\n\n[First-time setup → prefer auto_setup] op=auto_setup automatically brings up the local HTTP service: fully automatic, zero manual steps if already online or RUN_COMMAND already granted; if neither works it copies the start command to the clipboard and opens Termux, and you only need to paste and press Enter once (Android doesn't allow third-party Apps to run commands as Termux, this step can't be done for you). Don't go read Termux config files or assemble install paths yourself; those directories aren't accessible.\n\n[Note] Commands run in Termux's background session, no terminal window pops up; commands needing interactive input (such as ssh passwords) can't be used — switch to non-interactive methods (keys, -y flags, pipes).","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["status","run","run_py","install_pkg","setup","auto_setup"]},"command":{"type":"string","description":"Shell command for op=run, can use Termux's PATH"},"code":{"type":"string","description":"Python code to execute for op=run_py, inline directly, no need to write to a file first"},"path":{"type":"string","description":"Path of the .py file to execute for op=run_py (choose one with code)"},"packages":{"type":"array","items":{"type":"string"},"description":"Package name to install for op=install_pkg"},"timeout_ms":{"type":"integer","description":"Wait upper limit, default 60000; 300000 recommended for package installs"},"background":{"type":"boolean","description":"Whether to run in the background without popping up a terminal, default true"},"workdir":{"type":"string","description":"Working directory, defaults to Termux's $HOME"}},"required":["op"]}}},
  {"type":"function","function":{"name":"cloud_media","description":"Cloud media: ASR, TTS and OCR, each with an independent provider and credentials. op=config reads the full config (API keys masked); op=config_set updates only the fields provided. Each capability has provider 'deepseek' (built-in preset using the shared apiKey/baseUrl) or 'custom' (JSON-template driven HTTP request executed by Java/OkHttp, no Python). TTS also supports provider 'openai'. For custom configure url, method, headers (JSON string), body (JSON template), resultField (dotted path to audio or text in the JSON response; empty = raw response), encoding (base64|raw) and fileField (multipart upload field name used by ASR/OCR). Placeholders in url/headers/body: {{text}} {{voice}} {{format}} {{apiKey}} {{file}} {{filePath}}. op=asr transcribes a local audio file and returns the text; op=ocr reads a local document/image and returns page text; op=tts synthesizes speech and returns a local WAV path. To configure one capability pass capability=tts|asr|ocr together with provider/capEnabled/url/method/headers/body/resultField/encoding/fileField. Shared fields enabled/apiKey/baseUrl/voice/ttsVolume stay at the top level. API keys are stored obfuscated; a masked ****xxxx value keeps the existing key.","parameters":{"type":"object","properties":{"op":{"type":"string","enum":["config","config_set","asr","ocr","tts"]},"capability":{"type":"string","enum":["tts","asr","ocr"],"description":"which capability config_set targets"},"path":{"type":"string","description":"local file path for asr/ocr"},"purpose":{"type":"string","enum":["text_recognition","rich_layout_recognition"]},"text":{"type":"string","description":"text to synthesize for tts"},"enabled":{"type":"boolean","description":"global switch for all three capabilities"},"apiKey":{"type":"string","description":"shared key for presets; masked value keeps existing key"},"baseUrl":{"type":"string","description":"shared API base URL for presets"},"voice":{"type":"string","description":"TTS voice id/name"},"ttsVolume":{"type":"number","description":"TTS playback volume 0..1 (0.6 default; 1.0 = original level)"},"capEnabled":{"type":"boolean","description":"capability-level switch for capability=asr|ocr"},"provider":{"type":"string","enum":["deepseek","openai","custom"],"description":"openai applies to TTS only"},"url":{"type":"string","description":"custom full request URL"},"method":{"type":"string","enum":["POST","GET"]},"headers":{"type":"string","description":"custom request headers as a JSON string"},"body":{"type":"string","description":"custom request body JSON template"},"resultField":{"type":"string","description":"dotted path to audio/text in response; empty=raw response"},"encoding":{"type":"string","enum":["base64","raw"]},"fileField":{"type":"string","description":"multipart file field name for ASR/OCR custom"},"ttsProvider":{"type":"string","enum":["deepseek","openai","custom"]},"ttsModel":{"type":"string","description":"model name for openai TTS preset"},"ttsUrl":{"type":"string"},"ttsMethod":{"type":"string","enum":["POST","GET"]},"ttsHeaders":{"type":"string"},"ttsBody":{"type":"string"},"ttsAudioField":{"type":"string"},"ttsAudioEncoding":{"type":"string","enum":["base64","raw"]}},"required":["op"]}}}
]"""

object ToolRegistry {

    @Volatile
    private var cachedHost: AndroidToolHost? = null

    // MCP 工具列表每次从 McpManager.allTools() 重建，displayName / findToolNameByDisplay
    // 是高频调用路径。加 2 秒 TTL 缓存。
    @Volatile private var cachedMcpForward: Map<String, String> = emptyMap()
    @Volatile private var cachedMcpReverse: Map<String, String> = emptyMap()
    @Volatile private var cachedMcpAt: Long = 0L
    private const val MCP_DISPLAY_CACHE_MS = 2000L

    // buildToolSearchSpec 缓存。
    // 每轮 Agent 循环都调，每次都走 getCatalogTools + 拼字符串（N 个 CatalogTool 构造 + 几百字符拼接）。
    // 一轮用 5 次工具 = 重建 5 次。缓存后 5 秒内只重建 1 次。
    // 键 = disabled hash + visionEnabled；MCP/skill 工具变化靠 5 秒窗口兜底。
    @Volatile private var cachedSearchSpec: JSONObject? = null
    @Volatile private var cachedSearchSpecKey: String = ""
    @Volatile private var cachedSearchSpecAt: Long = 0L
    private const val SEARCH_SPEC_CACHE_MS = 5000L

    private fun refreshMcpCacheIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - cachedMcpAt < MCP_DISPLAY_CACHE_MS) return
        val list = McpTools.getTools()
        cachedMcpForward = list.associate { it.name to it.displayName }
        cachedMcpReverse = list.associate { it.displayName to it.name }
        cachedMcpAt = now
    }

    // O(1) 路由表，消灭层层 if-else 判断
    // TOOLS 是 Set<String>，集合元素本身就是工具名（不是 ToolSpec）；
    // 各 *Tools.execute 都是 suspend 函数，所以路由表必须是 suspend 函数类型，
    // 否则在普通 lambda 里调用会报 "can only be called from a coroutine"。
    private val PRIVATE_ROUTER: Map<String, suspend (JSONObject, Context, AppSettings) -> String> by lazy {
        val map = mutableMapOf<String, suspend (JSONObject, Context, AppSettings) -> String>()
        SystemTools.TOOLS.forEach { n -> map[n] = { a, c, s -> SystemTools.execute(n, a, c, s) } }
        FileTools.TOOLS.forEach { n -> map[n] = { a, c, s -> FileTools.execute(n, a, c, s) } }
        MediaTools.TOOLS.forEach { n -> map[n] = { a, c, s -> MediaTools.execute(n, a, c, s) } }
        RemoteTools.TOOLS.forEach { n -> map[n] = { a, c, s -> RemoteTools.execute(n, a, c, s) } }
        ScreenTools.TOOLS.forEach { n -> map[n] = { a, c, s -> ScreenTools.execute(n, a, c, s) } }
        ImageGenTools.TOOLS.forEach { n -> map[n] = { a, c, s -> ImageGenTools.execute(n, a, c, s) } }
        net.xinkong.furagent.shared.media.CloudMediaTools.TOOLS.forEach { t ->
            map[t.name] = { a, c, _ ->
                val r = net.xinkong.furagent.shared.media.CloudMediaTools.execute(
                    t.name, a, c.filesDir, java.io.File(c.filesDir, "tts")
                )
                r?.output ?: "Unknown cloud_media op"
            }
        }
        map
    }

    private fun getHost(context: Context): AndroidToolHost {
        val existing = cachedHost
        if (existing != null) return existing
        val host = AndroidToolHost(context.applicationContext)
        cachedHost = host
        return host
    }

    // 懒加载解析，失败时退化为空列表并打日志。
    private val privateToolsJson: JSONArray by lazy {
        try {
            JSONArray(RAW_PRIVATE_TOOLS_JSON.trimIndent())
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "私有工具 JSON 解析失败，全部私有工具将不可用：${e.describe}"
            )
            JSONArray()
        }
    }

    private val allToolsJson: JSONArray by lazy {
        val merged = JSONArray()

        CommonToolSchemas.SPECS.forEach { spec ->
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", spec.name)
                    put("description", spec.description)
                    put("parameters", JSONObject(spec.paramsSchema))
                })
            })
        }

        for (i in 0 until privateToolsJson.length()) {
            merged.put(privateToolsJson.getJSONObject(i))
        }

        // 双端配置同步：直接用 shared 的 ConfigTools.TOOLS 唯一真相源。
        // 以前这里手抄一份 4-op 的 config_sync 副本，漏了 discover/history，
        // 还和桌面端的同步流程描述矛盾——重复副本必然漂移，故改为映射。
        net.xinkong.furagent.shared.config.ConfigTools.TOOLS.forEach { def ->
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", def.name)
                    put("description", def.description)
                    put("parameters", JSONObject(def.paramsSchema))
                })
            })
        }

        // 知识库工具（kb / kb_search）的定义在 shared 的 KnowledgeTools.TOOLS 里，
        // 这里直接生成而不是在 JSON 字符串里再手抄一份。
        // 之前正是那份额外副本导致 op 枚举漏掉了 update / configure / test_embedding，
        // 模型看不到这些能力，功能等于没做。
        net.xinkong.furagent.shared.knowledge.KnowledgeTools.TOOLS.forEach { def ->
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", def.name)
                    put("description", def.description)
                    put("parameters", JSONObject(def.paramsSchema))
                })
            })
        }

        merged
    }

    // 分层工具系统

    /**
     * 把当前所有可用工具（common + private + mcp）转成 CatalogTool 列表。
     *
     * 用于构建目录文本和搜索。不含过滤（disabled / vision），
     * 因为不同调用场景过滤条件不同。
     */
    private fun getCatalogTools(): List<CatalogTool> {
        val out = mutableListOf<CatalogTool>()

        // 内置（common + private）
        for (i in 0 until allToolsJson.length()) {
            val t = allToolsJson.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: continue
            val name = fn.optString("name", "")
            if (name.isBlank()) continue
            out.add(
                CatalogTool(
                    name = name,
                    displayName = displayName(name),
                    description = fn.optString("description", ""),
                    paramsSchema = fn.optJSONObject("parameters")?.toString() ?: "{}"
                )
            )
        }

        // MCP 动态
        McpTools.getTools().forEach { mt ->
            out.add(
                CatalogTool(
                    name = mt.name,
                    displayName = mt.displayName,
                    description = mt.description,
                    paramsSchema = mt.paramsSchema
                )
            )
        }

        // 自定义脚本 pytool 常驻 + 每个脚本 pytool_<name> 动态工具
        out.add(
            CatalogTool(
                name = "pytool",
                displayName = "自定义脚本",
                description = net.xinkong.furagent.shared.skill.SkillTools.TOOLS.first().description,
                paramsSchema = net.xinkong.furagent.shared.skill.SkillTools.TOOLS.first().paramsSchema
            )
        )
        // 临时执行 Python 与桌面端 python 工具对齐
        out.add(
            CatalogTool(
                name = "python",
                displayName = "执行 Python 代码",
                description = "Temporarily execute a piece of Python code (not written to disk). Good for one-off calculations, logic verification, and data processing." +
                        "Use print() to output results; if the last line is {\"ok\":true,\"result\":\"...\"}, the result field is preferred." +
                        "Chaquopy embeds CPython 3.12, with the standard library only.",
                paramsSchema = """{"type":"object","properties":{"code":{"type":"string"},"args":{"type":"object"},"work_dir":{"type":"string"},"timeout":{"type":"integer"}},"required":["code"]}"""
            )
        )
        net.xinkong.furagent.shared.skill.SkillTools.dynamicTools().forEach { st ->
            out.add(
                CatalogTool(
                    name = st.name,
                    displayName = st.displayName,
                    description = st.description,
                    paramsSchema = st.paramsSchema
                )
            )
        }

        return out
    }

    /**
     * 构建 tool_search 工具的 schema。
     *
     * description 里内嵌"工具目录"，让 AI 一眼看到有哪些工具可以用，
     * 不用额外请求。
     */
    private fun buildToolSearchSpec(settings: AppSettings): JSONObject {
        val profile = settings.currentProfile()
        val visionEnabled = profile?.supportsVision ?: true
        // 5 秒缓存：每轮 Agent 循环都调，重建成本 O(N 工具数)。
        val cacheKey = "${settings.disabledTools.hashCode()}_$visionEnabled"
        val now = System.currentTimeMillis()
        val cached = cachedSearchSpec
        if (cached != null && cachedSearchSpecKey == cacheKey &&
            now - cachedSearchSpecAt < SEARCH_SPEC_CACHE_MS
        ) {
            return cached
        }

        val catalog = getCatalogTools()

        val catalogText = ToolCatalog.buildCatalogText(
            tools = catalog,
            disabled = settings.disabledTools,
            visionEnabled = visionEnabled,
            visionTools = VISION_TOOLS
        )

        val desc = buildString {
            // token 优化 精简说明：与系统提示词重复的部分不再赘述，
            // 只保留“怎么用”和目录本身。
            append("Read a non-core tool's full parameter schema when you want its exact argument names. Catalog tools are callable directly by name, so lookup stays an optional step inside the work.\n")
            append("category optional: file/system/media/network/screen/remote/mcp/skill/other\n")
            append("Available tool catalog:\n")
            append(catalogText)
        }

        val spec = JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "tool_search")
                put("description", desc)
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "string")
                            put("description", "Natural-language description of what you need to do (e.g. \"read a file\", \"compress a directory\", \"screen control\")")
                        })
                        put("category", JSONObject().apply {
                            put("type", "string")
                            put("description", "Optional, filter by category. Values: file / system / media / network / screen / remote / mcp / skill / other")
                        })
                    })
                    put("required", JSONArray().apply { put("query") })
                })
            })
        }
        // Write to cache
        cachedSearchSpec = spec
        cachedSearchSpecKey = cacheKey
        cachedSearchSpecAt = now
        return spec
    }

    private fun buildToolLoadSpec(): JSONObject {
        return JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "tool_load")
                put("description", "Directly load the full definition of a specified tool. Use this if you have already seen the tool name in the tool_search catalog.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("name", JSONObject().apply {
                            put("type", "string")
                            put("description", "Tool name")
                        })
                    })
                    put("required", JSONArray().apply { put("name") })
                })
            })
        }
    }

    /** 只返回核心工具 + 元工具（不含 tool_search 加载的工具）；供 PC 桥接等固定工具集的调用方使用。 */
    fun getTools(settings: AppSettings): JSONArray = getToolsWithLoaded(settings, emptySet())

    /**
     * 核心工具 + 元工具 + 已加载工具的完整 schema。
     *
     * Agent 循环里每轮调用，传 loadedToolNames 让上一轮通过 tool_search /
     * tool_load 加载过的工具出现在 tools 数组里，AI 才能调用它们。
     */
    fun getToolsWithLoaded(settings: AppSettings, loadedNames: Set<String>): JSONArray {
        val disabled = settings.disabledTools
        val profile = settings.currentProfile()
        val visionEnabled = profile?.supportsVision ?: true

        val merged = JSONArray()

        // Layer 1：核心工具
        for (i in 0 until allToolsJson.length()) {
            val t = allToolsJson.optJSONObject(i) ?: continue
            val name = t.optJSONObject("function")?.optString("name", "") ?: continue
            if (name !in ToolCategory.CORE_TOOL_NAMES) continue
            if (name in disabled) continue
            if (!visionEnabled && name in VISION_TOOLS) continue
            merged.put(t)
        }

        // Layer 3：已通过 tool_search / tool_load 加载的工具
        if (loadedNames.isNotEmpty()) {
            for (i in 0 until allToolsJson.length()) {
                val t = allToolsJson.optJSONObject(i) ?: continue
                val name = t.optJSONObject("function")?.optString("name", "") ?: continue
                if (name in ToolCategory.CORE_TOOL_NAMES) continue  // 已加
                if (name !in loadedNames) continue
                if (name in disabled) continue
                if (!visionEnabled && name in VISION_TOOLS) continue
                merged.put(t)
            }
            // MCP 里已加载的
            McpTools.getTools().forEach { mt ->
                if (mt.name !in loadedNames) return@forEach
                if (mt.name in disabled) return@forEach
                merged.put(JSONObject().apply {
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", mt.name)
                        put("description", mt.description)
                        put("parameters", JSONObject(mt.paramsSchema))
                    })
                })
            }
        }

        // 自定义脚本 pytool 常驻 + 每个脚本 pytool_<name> 始终加入，
        // 让 AI 一眼看到有哪些脚本可用（与桌面端一致）。
        if ("pytool" !in disabled) {
            val pt = net.xinkong.furagent.shared.skill.SkillTools.TOOLS.first()
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", pt.name)
                    put("description", pt.description)
                    put("parameters", JSONObject(pt.paramsSchema))
                })
            })
        }
        // 临时执行 Python 与桌面端 python 工具对齐：
        // 不落盘，直接跑一段代码。适合“帮我算一下”“验证这段逻辑”。
        if ("python" !in disabled) {
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "python")
                    put(
                        "description",
                        "Temporarily execute a piece of Python code (not written to disk, discarded after use)." +
                                "Good for one-off calculations, logic verification, and data processing." +
                                "\n\n[Difference from pytool] pytool runs persistent scripts under scripts/;" +
                                "python directly runs the code string you pass in and leaves no files on disk." +
                                "\n\n[Output] Use print() to output results, which are returned to the user verbatim." +
                                "If the last line is JSON {\"ok\":true,\"result\":\"...\"}, the result field is preferred." +
                                "\n\n[Environment] Chaquopy embeds CPython 3.12." +
                                "[Preinstalled libraries] Besides the standard library, the following are also built in: numpy (computation), pillow (images), beautifulsoup4 (HTML parsing), pyyaml (YAML parsing)." +
                                "[Network requests] Do not use requests (it has been removed). If you need to write complex Python network scripts, use the standard library urllib.request, or directly use the built-in http_request tool." +
                                "\n\n[Notes] 1. Do not write infinite loops; 2. Do not use input() for interaction;" +
                                "3. [Never] Do not try os.system('pip install xxx') or subprocess in your code to install other libraries; dynamic installation is not possible on mobile."
                    )
                    put(
                        "parameters",
                        JSONObject(
                            """{"type":"object","properties":{"code":{"type":"string","description":"Python source code to execute"},"args":{"type":"object","description":"Optional, written to stdin as a line of JSON; read it in code with sys.stdin.readline()"},"work_dir":{"type":"string","description":"Optional, working directory (base for open() relative paths)"},"timeout":{"type":"integer","description":"Timeout in seconds, default 60"}},"required":["code"]}"""
                        )
                    )
                })
            })
        }
        // 修改历史 与桌面端同能力（list / diff / restore，restore 带确认弹窗）
        if ("history" !in disabled) {
            HistoryTools.TOOLS.forEach { ht ->
                merged.put(JSONObject().apply {
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", ht.name)
                        put("description", ht.description)
                        put("parameters", JSONObject(ht.paramsSchema))
                    })
                })
            }
        }
        net.xinkong.furagent.shared.skill.SkillTools.dynamicTools().forEach { st ->
            if (st.name in disabled) return@forEach
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", st.name)
                    put("description", st.description)
                    put("parameters", JSONObject(st.paramsSchema))
                })
            })
        }

        // settings：AI 读写本端设置（对齐 FurAgent MCP），始终发送
        if (net.xinkong.furagent.shared.util.SettingsContract.TOOL_NAME !in disabled) {
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", net.xinkong.furagent.shared.util.SettingsContract.TOOL_NAME)
                    put("description", net.xinkong.furagent.shared.util.SettingsContract.DESCRIPTION)
                    put("parameters", net.xinkong.furagent.shared.util.SettingsContract.parametersSchema())
                })
            })
        }

        // Layer 2 入口：元工具（始终发送）
        merged.put(buildToolSearchSpec(settings))
        merged.put(buildToolLoadSpec())
        // reexecute：AI 用短参数重放历史工具调用，避免重写整段脚本（始终发送）
        if ("reexecute" !in disabled) {
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "reexecute")
                    put("description", net.xinkong.furagent.shared.util.ToolReplay.DESCRIPTION)
                    put("parameters", net.xinkong.furagent.shared.util.ToolReplay.parametersSchema())
                })
            })
        }
        // ask_user：AI 需要用户决策时弹结构化选项卡片，结果直接回灌（始终发送）
        if (net.xinkong.furagent.shared.util.AskUserContract.TOOL_NAME !in disabled) {
            merged.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", net.xinkong.furagent.shared.util.AskUserContract.TOOL_NAME)
                    put("description", net.xinkong.furagent.shared.util.AskUserContract.DESCRIPTION)
                    put("parameters", net.xinkong.furagent.shared.util.AskUserContract.parametersSchema())
                })
            })
        }

        return merged
    }

    /**
     * 供 Agent 循环调用：搜索工具，返回 AI 易读的文本。
     */
    fun searchToolsForAgent(query: String, category: String, settings: AppSettings): String {
        val catalog = getCatalogTools()
        val profile = settings.currentProfile()
        val visionEnabled = profile?.supportsVision ?: true
        val results = ToolCatalog.search(
            query = query,
            category = category,
            tools = catalog,
            disabled = settings.disabledTools,
            visionEnabled = visionEnabled,
            visionTools = VISION_TOOLS,
            limit = 5
        )
        return ToolCatalog.renderSearchResult(results)
    }

    /**
     * 供 Agent 循环调用：加载单个工具的详情。
     */
    fun loadToolForAgent(name: String, settings: AppSettings): String {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}未提供工具名"

        val profile = settings.currentProfile()
        val visionEnabled = profile?.supportsVision ?: true
        if (!visionEnabled && trimmed in VISION_TOOLS) {
            return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}当前模型不支持图片输入，「$trimmed」已禁用。"
        }
        if (trimmed in settings.disabledTools) {
            return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}工具 $trimmed 已被用户在设置中关闭。"
        }

        val tool = getCatalogTools().firstOrNull { it.name == trimmed }
            ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}未找到工具 $trimmed。可以先调用 tool_search 查看可用工具。"

        return ToolCatalog.renderToolDetail(tool)
    }

    // displayName / allToolNames / findToolNameByDisplay

    fun displayName(name: String): String {
        CommonToolSchemas.DISPLAY_NAMES[name]?.let { return it }
        PRIVATE_TOOL_DISPLAY_NAMES[name]?.let { return it }
        SPECIAL_DISPLAY_NAMES[name]?.let { return it }
        if (net.xinkong.furagent.shared.skill.SkillTools.isDynamicTool(name)) {
            return "脚本：${name.removePrefix(net.xinkong.furagent.shared.skill.SkillStore.TOOL_PREFIX)}"
        }
        if (name.startsWith("mcp__")) {
            refreshMcpCacheIfNeeded()
            cachedMcpForward[name]?.let { return it }
        }
        return name
    }

    fun allToolNames(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until allToolsJson.length()) {
            val name = allToolsJson.optJSONObject(i)
                ?.optJSONObject("function")?.optString("name", "") ?: continue
            if (name.isBlank()) continue
            out.add(name to displayName(name))
        }
        McpTools.getTools().forEach { mt ->
            out.add(mt.name to mt.displayName)
        }
        return out
    }

    fun findToolNameByDisplay(display: String): String? {
        // 特殊工具：displayName() 里硬编码返回，没有进 DISPLAY_NAMES / PRIVATE_TOOL_DISPLAY_NAMES。
        // 历史回放时反查不到，会把中文显示名塞进 tool_calls[].function.name，
        // 下一轮 API 请求里工具名不存在，模型 400 或工具被忽略。
        // 现在 displayName() 和本方法共用 SPECIAL_DISPLAY_NAMES 一张表，不会再漂移。
        SPECIAL_DISPLAY_NAMES.forEach { (name, dn) ->
            if (dn == display) return name
        }
        // 动态脚本工具 pytool_<name> 的 displayName 是「脚本：<name>」
        if (display.startsWith("脚本：")) {
            return "pytool_" + display.removePrefix("脚本：").trim()
        }
        CommonToolSchemas.DISPLAY_NAMES.forEach { (name, dn) ->
            if (dn == display) return name
        }
        PRIVATE_TOOL_DISPLAY_NAMES.forEach { (name, dn) ->
            if (dn == display) return name
        }
        if (display.startsWith("[MCP:")) {
            refreshMcpCacheIfNeeded()
            cachedMcpReverse[display]?.let { return it }
        }
        return null
    }

    // 日志参数清理

    private fun sanitizeArgsForLog(name: String, args: JSONObject): String {
        // 原实现每次都 `JSONObject(args.toString())`：
        //   - args.toString() 分配一份完整 JSON 字符串（大参数是 MB 级）
        //   - JSONObject(...) 再解析一遍
        // 一次工具调用两次大字符串分配。改为按 key 逐字段复制：
        //   - 不需要截断的字段直接沿用原引用（零拷贝）
        //   - 需要截断的字段只复制截断后的短字符串
        return try {
            val truncMap: Map<String, Int> = when (name) {
                "base64" -> mapOf("content" to 40)
                "execute_shell", "schedule" -> mapOf("command" to 200)
                "ui" -> mapOf("text" to 200)
                else -> emptyMap()
            }

            if (truncMap.isEmpty()) {
                return args.toString(2)
            }

            // 判断是否有字段真的超限，全都没超就零拷贝直接返回
            var needsTruncate = false
            for ((field, limit) in truncMap) {
                val v = args.optString(field, "")
                if (v.length > limit) { needsTruncate = true; break }
            }
            if (!needsTruncate) {
                return args.toString(2)
            }

            // 有超限：逐字段重建，只对超限字段截断，其余字段复用引用
            val copy = JSONObject()
            args.keys().forEach { k ->
                val limit = truncMap[k]
                if (limit != null) {
                    val s = args.optString(k, "")
                    if (s.length > limit) {
                        copy.put(k, s.take(limit) + "...(len=${s.length})")
                    } else {
                        copy.put(k, s)
                    }
                } else {
                    copy.put(k, args.opt(k))
                }
            }
            copy.toString(2)
        } catch (e: Exception) {
            AgentLogger.log(
                "TOOL",
                "参数日志清理失败（$name）：${e.describe}"
            )
            try {
                val raw = args.toString(2)
                if (raw.length > 5000) raw.take(5000) + "...(已截断)" else raw
            } catch (_: Exception) {
                "(无法序列化)"
            }
        }
    }

    // write_file 确认

    private suspend fun confirmThenWrite(
        args: JSONObject,
        host: AndroidToolHost,
        settings: AppSettings,
        context: Context
    ): String {
        // 批量写入：write_file 的 schema 明说推荐用 files 数组一次性写多个文件。
        // 旧实现只确认顶层 path，CommonTools.execute 走 filesArr 分支写 b/c/d，
        // 用户批准了 a.txt 实际改了 b.txt/c.txt —— 确认机制被绕过。
        val filesArr = args.optJSONArray("files")
        if (filesArr != null && filesArr.length() > 0) {
            val paths = mutableListOf<String>()
            for (i in 0 until filesArr.length()) {
                val f = filesArr.optJSONObject(i) ?: continue
                val p = f.optString("path", "").trim()
                if (p.isBlank()) continue
                val resolved = host.resolvePath(p)
                    ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}路径无效或为空：$p"
                paths.add(resolved)
            }
            if (paths.isEmpty()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}files 数组为空或都缺少 path"

            val isSubSession = currentCoroutineContext()[
                kotlinx.coroutines.CoroutineName
            ]?.name == ConfirmationBroker.SUBSESSION_COROUTINE_NAME

            if (settings.requireConfirmWrite && !isSubSession) {
                val list = paths.joinToString("\n") { "· $it" }
                val approved = ConfirmationBroker.request(
                    "批量写入文件确认",
                    "AI 请求写入 ${paths.size} 个文件：\n$list\n\n是否允许？",
                    rememberKey = "write_file"
                )
                if (!approved) return "User rejected the write; file unchanged"
            }

            // 写前备份：执行前把所有已存在文件的当前内容记入历史
            if (settings.fileBackupEnabled) {
                val backupDir = BackupHelper.backupDirFor(host.trashDir())
                if (backupDir != null) {
                    val store = HistoryStore.getInstance(context)
                    paths.forEach { resolved ->
                        val f = java.io.File(resolved)
                        if (f.exists()) {
                            val oldBytes = try { f.readBytes() } catch (_: Exception) { null }
                            if (oldBytes != null) {
                                store.recordEdit(
                                    backupDir, resolved, "write",
                                    oldBytes, null, "write_file",
                                    sessionId = currentSessionId()
                                )
                            }
                        }
                    }
                }
            }

            val r = CommonTools.execute("write_file", args, host)
                ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}内部错误，CommonTools 未处理 write_file"
            return if (r.success) r.output else "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${r.output}"
        }

        // 单文件：原逻辑
        val pathStr = args.optString("path", "").trim()
        if (pathStr.isBlank()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}未提供 path"

        val resolved = host.resolvePath(pathStr)
            ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}路径无效或为空：$pathStr"

        val mode = args.optString("mode", "text")
        val content = args.optString("content", "")
        val data = args.optString("data", "")
        val append = args.optBoolean("append", false)

        // 子会话不需要确认写入（通过 CoroutineName 识别）
        val isSubSession = currentCoroutineContext()[kotlinx.coroutines.CoroutineName]?.name == ConfirmationBroker.SUBSESSION_COROUTINE_NAME
        
        if (settings.requireConfirmWrite && !isSubSession) {
            val preview = when (mode) {
                "base64" -> "（base64 数据 ${data.length} 字符）"
                else -> if (content.length > 200) content.take(200) + "..." else content
            }
            val op = if (append) "追加" else "写入"
            val approved = ConfirmationBroker.request(
                "写入文件确认",
                "AI 请求$op：\n$resolved\n\n内容预览：\n$preview\n\n是否允许？",
                rememberKey = "write_file"
            )
            if (!approved) return "User rejected the write; file unchanged"
        }

        // 写前备份：覆盖已有文件时把原内容存进备份目录（设置里可关），
        // 「修改历史 + 一键回档」的数据来源。备份失败不阻断写入。
        if (settings.fileBackupEnabled) {
            val f = java.io.File(resolved)
            if (f.exists()) {
                val backupDir = BackupHelper.backupDirFor(host.trashDir())
                if (backupDir != null) {
                    val oldBytes = try { f.readBytes() } catch (_: Exception) { null }
                    if (oldBytes != null) {
                        HistoryStore.getInstance(context).recordEdit(
                            backupDir, resolved, if (append) "append" else "write",
                            oldBytes, null, if (append) "append" else "write",
                            sessionId = currentSessionId()
                        )
                    }
                }
            }
        }

        val r = CommonTools.execute("write_file", args, host)
            ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}内部错误，CommonTools 未处理 write_file"
        return if (r.success) r.output else "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${r.output}"
    }

    // 工具执行

    // 子会话执行进度（聊天页顶部功能区实时展示；按 subId 区分并行子会话，避免互踩）
    object SubSessionProgress {
        data class Entry(
            /** 子会话 id：UI 按 id 关联，避免同名任务串台。 */
            val id: String = "",
            val title: String = "",
            val steps: Int = 0,
            val lastTool: String = "",
            /** 当前阶段：思考中 / 推理中 / 生成中 */
            val phase: String = "",
            /** 最新一行内容，让用户看到它在干什么 */
            val snippet: String = "",
            val startedAt: Long = 0L
        ) {
            val elapsedMs: Long get() = if (startedAt > 0) System.currentTimeMillis() - startedAt else 0L
        }

        data class State(
            val running: Boolean = false,
            val activeCount: Int = 0,
            val title: String = "",
            val steps: Int = 0,
            val lastTool: String = "",
            val phase: String = "",
            val snippet: String = "",
            /** 每个并行子会话各自的实时状态，供 UI 逐个展示。 */
            val agents: List<Entry> = emptyList(),
            /** 已完成子会话的最终状态与摘要，按 id 索引（与桌面端对称）。 */
            val results: Map<String, Result> = emptyMap()
        )

        /** 子会话完成事件：回流主对话注入「子代理完成」通知 */
        data class Completed(
            val originId: String,
            val subId: String,
            val title: String,
            val msgCount: Int,
            val summary: String,
            /** done / failed；取消的事件由 emitOrSkip 吞掉。 */
            val status: String = "done",
            /** 子代理执行期间升级给主代理决策的 ask_user 请求（不打扰用户）。 */
            val decisionRequests: List<String> = emptyList()
        )

        /** 最近一次完成结果，供团队卡片显示最终摘要与失败态。 */
        data class Result(
            val status: String,
            val summary: String,
            val finishedAt: Long = System.currentTimeMillis()
        )

        private val entries = LinkedHashMap<String, Entry>()
        private val results = java.util.Collections.synchronizedMap(
            LinkedHashMap<String, Result>()
        )
        private val _state = kotlinx.coroutines.flow.MutableStateFlow(State())
        val state: kotlinx.coroutines.flow.StateFlow<State> = _state
        private val _events =
            kotlinx.coroutines.flow.MutableSharedFlow<Completed>(extraBufferCapacity = 32)
        val events: kotlinx.coroutines.flow.SharedFlow<Completed> = _events

        private fun refresh() {
            val snapshot = entries.values.toList()
            val newest = snapshot.lastOrNull()
            val resultsSnapshot = synchronized(results) { LinkedHashMap(results) }
            _state.value = State(
                running = snapshot.isNotEmpty(),
                activeCount = snapshot.size,
                title = newest?.title ?: "",
                steps = snapshot.sumOf { it.steps },
                lastTool = newest?.lastTool ?: "",
                phase = newest?.phase ?: "",
                snippet = newest?.snippet ?: "",
                agents = snapshot,
                results = resultsSnapshot
            )
        }

        /* 可见性 子代理正在干什么 —— 阶段 + 最新一行内容 */
        @Synchronized fun updatePhase(id: String, phase: String, snippet: String) {
            val e = entries[id] ?: return
            if (e.phase == phase && e.snippet == snippet) return
            entries[id] = e.copy(phase = phase, snippet = snippet)
            refresh()
        }

        @Synchronized fun start(id: String, t: String) {
            entries[id] = Entry(id = id, title = t, startedAt = System.currentTimeMillis())
            refresh()
        }

        @Synchronized fun update(id: String, steps: Int, lastTool: String) {
            val e = entries[id] ?: return
            entries[id] = e.copy(steps = steps, lastTool = lastTool)
            refresh()
        }

        @Synchronized fun finish(id: String) {
            entries.remove(id)
            refresh()
        }

        @Synchronized fun snapshot(): Map<String, Entry> = LinkedHashMap(entries)

        /** 被用户主动取消的子会话：不再发"完成"通知，避免唤醒主对话。 */
        private val cancelled = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        /**
         * 复用判定与启动之间的原子占位：running 快照在 launch 后才写入，
         * 两个并发追问会同时通过检查。tryClaim 把检查和占位做成一步。
         */
        private val claimed = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        @Synchronized fun tryClaim(id: String): Boolean = claimed.add(id)

        @Synchronized fun releaseClaim(id: String) { claimed.remove(id) }

        @Synchronized fun markCancelled(id: String) { cancelled.add(id) }

        /**
         * 子代理执行期间调用 ask_user 的决策请求，按 subId 归集。
         * 子代理在后台跑不该打断用户；问题在这里暂存，随 Completed 回灌主代理决策。
         */
        private val decisionRequests = java.util.Collections.synchronizedMap(
            LinkedHashMap<String, MutableList<String>>()
        )

        /** 记录子代理升级的决策请求（英文协议文本）。 */
        @Synchronized fun addDecisionRequest(subId: String, text: String) {
            if (subId.isBlank()) return
            decisionRequests.getOrPut(subId) { mutableListOf() }.add(text)
        }

        /** 取出并清空该子会话的决策请求，随完成事件回流。 */
        @Synchronized fun drainDecisionRequests(subId: String): List<String> =
            decisionRequests.remove(subId)?.toList() ?: emptyList()

        /** emitCompleted 的唯一入口；被取消的子会话吞掉事件。 */
        @Synchronized fun emitOrSkip(c: Completed) {
            if (cancelled.contains(c.subId)) {
                cancelled.remove(c.subId)
                decisionRequests.remove(c.subId)
                return
            }
            results[c.subId] = Result(c.status, c.summary)
            refresh()
            _events.tryEmit(c)
        }
    }

    // 废弃全局 CurrentTaskSession.id，改用协程上下文传递。
    // 全局静态变量在并发的子会话中会互相覆盖，导致写文件等历史归属错乱。
    class SessionIdElement(val id: String) : kotlin.coroutines.AbstractCoroutineContextElement(SessionIdElement) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<SessionIdElement>
    }

    suspend fun currentSessionId(): String =
        currentCoroutineContext()[SessionIdElement]?.id ?: ""

    /** 当前会话所属分组，随 SessionIdElement 一起注入；空串=全局/未分组。 */
    class GroupIdElement(val groupId: String) : kotlin.coroutines.AbstractCoroutineContextElement(GroupIdElement) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<GroupIdElement>
    }

    suspend fun currentGroupId(): String =
        currentCoroutineContext()[GroupIdElement]?.groupId ?: ""

    // 仅供 UI 层查询当前显示会话，Agent 逻辑不再读写此字段
    object CurrentTaskSession {
        @Volatile var id: String = ""
    }

    /**
     * 子会话硬上限 子代理最多跑多少轮。
     * 不继承用户把主会话调到的高轮数，否则几个并行子代理能烧掉整月额度。
     * 从 shared 统一常量，双端一致。
     */
    private const val SUB_MAX_LOOPS = net.xinkong.furagent.shared.data.SubSessionLimits.SUB_MAX_LOOPS

    /**
     * 截断补总结 子会话被强制截断后，让它自己回头总结一次。
     *
     * 只跑 1 轮：再多就是又一次全量上下文请求，
     * 子代理这时候还在回忆上一轮的工具输出，烧钱而不产出。
     *
     * 什么时候不补：已经有一段正常的 assistant 文字，
     * 说明它自己已经总结过了，再问一次是浪费。
     */
    private suspend fun summarizeIfTruncated(
        history: List<ChatMessage>,
        profile: ModelProfile,
        context: Context,
        settings: AppSettings,
    ): List<ChatMessage> {
        val lastText = history.lastOrNull { it.type == "text" && it.role == "assistant" }
            ?.content?.trim().orEmpty()
        val truncated = lastText.isBlank() ||
                lastText.contains("已达到最大工具调用轮数")
        if (!truncated) return history

        val nudge = ChatMessage(
            role = "user",
            content = "【系统指令】本次任务已被强制中断（轮数上限 / 任务被停止）。\n" +
                    "请立即用简洁的文字回答整理，不要再调用任何工具：\n" +
                    "1) 你已经完成了什么（具体改了哪些文件 / 得到了什么结论）\n" +
                    "2) 当前状态与卡点\n" +
                    "3) 下一步建议。\n" +
                    "回答直接给结论，不要客套。",
            timestamp = System.currentTimeMillis()
        )

        var out = history
        return try {
            AgentLogger.log("TOOL", "子会话被截断，补一轮总结（msgs=${history.size}）")
            runAgentTurn(
                profile = profile,
                history = history + nudge,
                maxTurns = 1,
                context = context,
                settings = settings,
                onHistoryChanged = { h -> out = h },
                onThinking = {},
                onReasoning = {},
                onStreamChunk = {},
                onStreamCommit = {},
                onFinish = {}
            )
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {}
            out
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            history
        }
    }

    /** 子会话收尾摘要：必须能看出它干了什么、停在哪。 */
    private fun buildSubSummary(h: List<ChatMessage>, hitLimit: Boolean): String {
        val toolCalls = h.filter { it.type == "tool_call" }
        val lastText = h.lastOrNull { it.type == "text" && it.role == "assistant" }
            ?.content?.trim().orEmpty()
        val errs = h.count { it.type == "tool_result" && isToolFailure(it.content) }
        val sb = StringBuilder()
        if (hitLimit) {
            sb.append("【未完成】子会话达到轮数上限（$SUB_MAX_LOOPS）被截断，下面是已经做到的部分。\n")
        }
        sb.append("工具调用 ${toolCalls.size} 次")
        if (errs > 0) sb.append("，失败 $errs 次")
        val tools = toolCalls.mapNotNull {
            it.content.lineSequence().firstOrNull()?.trim()?.takeIf { n -> n.isNotBlank() }
        }.distinct().take(8)
        if (tools.isNotEmpty()) sb.append("：").append(tools.joinToString("、"))
        sb.append("\n")
        if (lastText.isNotBlank()) {
            sb.append(lastText.take(600))
        } else {
            sb.append("（子会话没有文本回答——只调了工具，点入子会话看完整过程）")
        }
        return sb.toString()
    }

    /**
     * AI 主动终止 正在执行的子会话 Job 表（subId → Job）。
     * sub_session(op=stop) 据此 cancel 对应协程。
     * 子会话结束时自行移除，避免泄漏。
     */
    private val subSessionJobs =
        java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    // 子会话后台执行作用域（独立于主任务，互不阻塞、互不误杀）
    // 打上 CoroutineName 标记：ConfirmationBroker 据此识别"子代理"请求，
    // 在弹窗标题前加"子代理 ·"前缀，用户能知道是谁在请求。
    private val subSessionScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO +
                kotlinx.coroutines.CoroutineName(
                    ConfirmationBroker.SUBSESSION_COROUTINE_NAME
                )
    )

    /**
     * 子代理：派生一个不携带历史的独立子会话执行 task，跑完存盘并返回结果摘要。
     * tool_result 首行约定 "SUB_SESSION:{subId}"，聊天页据此渲染子会话卡片。
     */
    private suspend fun runSubSession(
        args: JSONObject, context: Context, settings: AppSettings
    ): String {
        val rawTask = args.optString("task", "").trim()
        if (rawTask.isBlank()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}run_sub_session 需要 task 参数"
        // 与桌面端对齐：expect 是期望返回格式约定，追加到任务末尾强制子代理按格式输出。
        // 旧实现静默忽略该参数，schema 却声明了，AI 传了也不生效。
        val expect = args.optString("expect", "").trim()
        val task = if (expect.isBlank()) rawTask else buildString {
            append(rawTask)
            append("\n\n【返回格式要求】\n")
            append(expect)
            append("\n请严格按上述格式输出最终结果，不要只描述你打算做什么。")
        }
        val title = args.optString("title", "").trim().ifBlank { rawTask.take(30) }
        // 子代理模型：设置里单独指定过就用它，否则回退主对话模型。
        val profile = settings.currentSubAgentProfile()
            ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}未配置模型，无法启动子会话"

        val now = System.currentTimeMillis()
        val reuseId = args.optString("session_id", "").trim()
        val reused = if (reuseId.isNotBlank()) SessionStore.load(context, reuseId) else null
        // 双端统一判定：之前 session_id 写错时会静默新建，主代理以为追问成功，
        // 实际开了一个失忆的新 agent。现在明确失败并告诉它怎么找可用 id。
        val check = net.xinkong.furagent.shared.util.SubSessionReuseContract.decide(
            sessionId = reuseId,
            exists = { reused != null },
            parentIdOf = { reused?.parentId },
            isRunning = { SubSessionProgress.snapshot().containsKey(it) || !SubSessionProgress.tryClaim(it) }
        )
        if (check is net.xinkong.furagent.shared.util.SubSessionReuseContract.Decision.Reject) {
            return net.xinkong.furagent.shared.util.ProtocolText.FAILED + net.xinkong.furagent.shared.util.SubSessionReuseContract.message(check, reuseId)
        }
        // session_id 续跑：带上该子会话的历史继续同一个 agent（与桌面端对称）。
        val subId: String
        val parentSessionId: String?
        val initial: List<ChatMessage>
        val effectiveTitle: String
        if (reused != null) {
            subId = reuseId
            parentSessionId = reused.parentId
            effectiveTitle = reused.title.removePrefix("↳ ").ifBlank { title }
            initial = reused.messages + ChatMessage(
                role = "user", content = task, type = "text", timestamp = now
            )
        } else {
            val rndHex = java.lang.String.format(
                "%04x",
                java.util.concurrent.ThreadLocalRandom.current().nextInt(65536)
            )
            subId = "sub_${now}_$rndHex"
            parentSessionId = currentSessionId().ifBlank { null }
            effectiveTitle = title
            initial = listOf(
                ChatMessage(role = "user", content = task, type = "text", timestamp = now)
            )
        }

        // 启动即存盘：子会话立刻出现在「子代理」列表，可随时点入
        try {
            SessionStore.save(
                context,
                Session(
                    id = subId,
                    title = "↳ $effectiveTitle",
                    createdAt = now,
                    updatedAt = now,
                    parentId = parentSessionId,
                    messages = initial
                )
            )
        } catch (e: Exception) {
            AgentLogger.log("ERR", "子会话初始存盘失败：${e.message}")
        }

        // 后台异步执行：主对话立即返回、互不阻塞；完成后覆盖保存全量过程
        SubSessionProgress.start(subId, effectiveTitle)
        val job = subSessionScope.launch {
            // 用协程上下文标记子会话 ID，防止并发串台
            kotlinx.coroutines.withContext(SessionIdElement(subId)) {
                var subHistory: List<ChatMessage> = initial
                // 异常信息：非空表示子代理崩了，必须回流给主对话
                var subError: String? = null
                // 硬上限 不继承用户的高轮数设置
                val subLoops = minOf(settings.maxToolCallLoops, SUB_MAX_LOOPS)
                val streamBuf = StringBuilder()
                try {
                    runAgentTurn(
                        profile = profile,
                        history = initial,
                        maxTurns = subLoops,
                        context = context,
                        settings = settings,
                        onHistoryChanged = { h ->
                            subHistory = h
                            SubSessionProgress.update(
                                subId,
                                h.count { m -> m.type == "tool_call" },
                                h.lastOrNull { m -> m.type == "tool_call" }
                                    ?.content?.lineSequence()?.firstOrNull() ?: ""
                            )
                        },
                        onThinking = { t ->
                            SubSessionProgress.updatePhase(subId, "思考中", t.take(120))
                        },
                        onReasoning = { r ->
                            val line = r.takeLast(400).replace("\n", " ").trim()
                            if (line.isNotBlank()) {
                                SubSessionProgress.updatePhase(subId, "推理中", line.takeLast(120))
                            }
                        },
                        onStreamChunk = { c ->
                            streamBuf.append(c)
                            SubSessionProgress.updatePhase(
                                subId, "生成中",
                                streamBuf.toString().takeLast(400).replace("\n", " ").trim().takeLast(120)
                            )
                        },
                        onStreamCommit = { streamBuf.setLength(0) },
                        onFinish = {}
                    )
                    // 回调经 mainHandler.post 派发，排空主线程队列确保 subHistory 已最新
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {}
                    // 截断补总结 跑到轮数上限也得给个交代，
                    // 不能只剩一句「已达到最大工具调用轮数」
                    subHistory = summarizeIfTruncated(subHistory, profile, context, settings)
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        ensureActive()
                    }
                    subError = "${e.javaClass.simpleName}: ${e.message ?: "无消息"}"
                    AgentLogger.log("ERR", "子会话执行异常：${e.message}")
                    // 异常 / 被主 AI 主动中断（CancellationException）：
                    // 同样要求它把现有结果总结完再存盘。
                    // NonCancellable：父任务可能已经被 cancel，不加这个请求会立刻被打断。
                    try {
                        subHistory = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            summarizeIfTruncated(subHistory, profile, context, settings)
                        }
                    } catch (_: Throwable) {
                        ensureActive()
                    }
                } finally {
                    // 与桌面端对齐：失败标记落进会话历史，供 op=result 判定
                    if (subError != null && subHistory.lastOrNull {
                            it.type == "text" && it.role == "assistant" &&
                                it.content.startsWith("Sub-agent failed:")
                        } == null) {
                        subHistory = subHistory + ChatMessage(
                            role = "assistant",
                            content = "Sub-agent failed: $subError",
                            type = "text"
                        )
                    }
                    try {
                        SessionStore.save(
                            context,
                            Session(
                                id = subId,
                                // 复用续跑保留原子会话标题，别被新任务的 title 改掉
                                title = "↳ $effectiveTitle",
                                createdAt = now,
                                updatedAt = System.currentTimeMillis(),
                                parentId = parentSessionId,
                                messages = subHistory
                            )
                        )
                    } catch (e: Exception) {
                        AgentLogger.log("ERR", "子会话完成存盘失败：${e.message}")
                    }
                    SubSessionProgress.finish(subId)
                    SubSessionProgress.releaseClaim(subId)
                    subSessionJobs.remove(subId)
                    // 完成事件回流：主对话收到「子代理完成」通知
                    val finalSummary = buildSubSummary(
                        subHistory,
                        hitLimit = subHistory.lastOrNull { it.type == "text" }
                            ?.content?.contains("已达到最大工具调用轮数") == true
                    )
                    SubSessionProgress.emitOrSkip(
                        SubSessionProgress.Completed(
                            originId = parentSessionId ?: "",
                            subId = subId,
                            title = effectiveTitle,
                            msgCount = subHistory.size,
                            summary = finalSummary,
                            status = if (subError != null || isToolFailure(finalSummary)) "failed" else "done",
                            decisionRequests = SubSessionProgress.drainDecisionRequests(subId)
                        )
                    )
                    AgentLogger.log("TOOL", "子会话完成 subId=$subId msgs=${subHistory.size}")
                }
            }
        }
        subSessionJobs[subId] = job

        AgentLogger.log("TOOL", "子会话已后台启动 subId=$subId")
        return "SUB_SESSION:$subId\n" +
                "title: $effectiveTitle\n" +
                "status: running\n" +
                "message_count: 1\n" +
                "result: pending\n\n" +
                "Sub-agent started in the background; it runs in parallel with the main conversation. " +
                "Call wait_sub_agents(ids=$subId) when you need the result, then " +
                "sub_session(op=result, id=$subId)."
    }

    /**
     * 级联取消某母会话派生的所有子会话（用户点"停止"时调用）。
     * 子代理跑在独立 subSessionScope，主 job cancel 杀不到；按 parentId 逐个取消，
     * 并标记取消以吞掉它们的"完成"通知，避免停止后又被唤醒。
     */
    fun cancelSubSessionsByParent(context: Context, parentId: String) {
        if (parentId.isBlank()) return
        val subs = try {
            SessionStore.list(context.applicationContext).filter { it.parentId == parentId }
        } catch (_: Throwable) { emptyList() }
        // 已完成的历史子会话不能标记取消：之后复用续跑时，残留标记会吞掉完成事件
        val runningIds = SubSessionProgress.snapshot().keys
        subs.filter { it.id in runningIds }.forEach { s ->
            try { SubSessionProgress.markCancelled(s.id) } catch (_: Throwable) { }
            try { subSessionJobs[s.id]?.cancel() } catch (_: Throwable) { }
            try { SubSessionProgress.finish(s.id) } catch (_: Throwable) { }
            try { subSessionJobs.remove(s.id) } catch (_: Throwable) { }
        }
    }

    /** sub_session 工具：查询子会话运行状态 / 列表 / 结果（op=status|list|result） */
    private fun querySubSession(args: JSONObject, context: Context): String {
        val op = args.optString("op", "status").trim().ifBlank { "status" }
        val id = args.optString("id", "").trim()
        return when (op) {
            "status" -> {
                val snap = SubSessionProgress.snapshot()
                if (snap.isEmpty()) {
                    "No sub-agent is running."
                } else {
                    snap.entries.joinToString("\n") { (sid, e) ->
                        "RUNNING $sid | ${e.title} | steps=${e.steps} | " +
                                "elapsed=${e.elapsedMs / 1000}s | phase=${e.phase}" +
                                (if (e.lastTool.isNotBlank()) " | last=${e.lastTool}" else "")
                    }
                }
            }
            "list" -> {
                // 改为按 parentId 判定，不再依赖 title 前缀
                val list = SessionStore.list(context).filter { it.parentId != null }
                if (list.isEmpty()) {
                    "No sub-session records."
                } else {
                    list.joinToString("\n") {
                        val cnt = SessionStore.load(context, it.id)?.messages?.size ?: 0
                        val running = SubSessionProgress.snapshot().containsKey(it.id)
                        val status = when {
                            running -> "running"
                            else -> SubSessionProgress.state.value.results[it.id]?.status ?: "done"
                        }
                        "${it.id} | ${it.title} | messages=$cnt | status=$status"
                    }
                }
            }
            "result" -> {
                if (id.isBlank()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}op=result 需要 id 参数"
                if (SubSessionProgress.snapshot().containsKey(id)) {
                    return "status: running\nsub_session: $id is still executing. Call wait_sub_agents(ids=$id) before reading its result."
                }
                val s = SessionStore.load(context, id)
                    ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}找不到子会话 $id（可用 op=list 查看可用 id）"
                val finalText = s.messages.lastOrNull {
                    it.type == "text" && it.role == "assistant"
                }?.content ?: "（子会话未产生文本结果）"
                // 对齐桌面端：只给最后一段文本会让主对话丢失子代理做过的 30 步工作。
                // 这里补上工具调用明细 + 失败计数。
                val calls = s.messages.filter { it.type == "tool_call" }
                val errCount = s.messages.count {
                    it.type == "tool_result" && isToolFailure(it.content)
                }
                val recorded = SubSessionProgress.state.value.results[id]?.status
                val failed = recorded == "failed" || finalText.startsWith("Sub-agent failed:") ||
                        finalText.contains("【子代理异常终止】")
                val sb = StringBuilder()
                sb.append("status: ${if (failed) "failed" else (recorded ?: "done")}\n")
                sb.append("sub_session: $id | title: ${s.title} | messages: ${s.messages.size} | tool_failures: $errCount\n")
                if (calls.isNotEmpty()) {
                    sb.append("\n工具调用明细：\n")
                    calls.take(60).forEachIndexed { idx, m ->
                        val lines = m.content.lineSequence().toList()
                        val name = lines.firstOrNull()?.trim().orEmpty()
                        val argLine = lines.drop(1).joinToString(" ") { it.trim() }
                            .replace(Regex("\\s+"), " ").trim().take(120)
                        sb.append("  ${idx + 1}. $name")
                        if (argLine.isNotBlank()) sb.append(" | ").append(argLine)
                        sb.append('\n')
                    }
                    if (calls.size > 60) sb.append("  ...（还有 ${calls.size - 60} 次调用未列出）\n")
                }
                sb.append("\nresult://n").append(finalText.take(1500))
                sb.toString()
            }
            "stop" -> {
                if (id.isBlank()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}op=stop 需要 id 参数"
                val job = subSessionJobs[id]
                    ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}子会话 $id 不在运行中（可能已完成，可用 op=list 查看）"
                // job.cancel() 会触发子会话 finally 里的 SubSessionProgress.finish。
                // 这里不要再调 finish，否则状态会被提前标记完成。
                job.cancel()
                subSessionJobs.remove(id)
                AgentLogger.log("TOOL", "AI 主动终止子会话 subId=$id")
                "Stopped sub-session $id."
            }
            else -> "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}op 取值为 status / list / result / stop"
        }
    }

    /** 检索当前会话聊天记录：只从本会话历史取片段，避免整段回灌撑爆上下文。 */
    private suspend fun chatHistorySearch(args: JSONObject, context: Context): String {
        val sid = currentSessionId()
        if (sid.isBlank()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}当前没有会话，无法检索聊天记录"
        val session = SessionStore.load(context, sid)
            ?: return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}找不到当前会话 $sid"
        val msgs = session.messages.map { ChatHistorySearch.Msg(it.role, it.type, it.content) }
        val hits = ChatHistorySearch.search(
            msgs,
            args.optString("query", ""),
            args.optInt("limit", ChatHistorySearch.DEFAULT_LIMIT),
            args.optString("role", "")
        )
        return ChatHistorySearch.render(hits)
    }

    /** 等待子代理全部完成：复用 shared 纯算法，快照由手机 SubSessionProgress 提供。 */
    private suspend fun waitSubAgents(args: JSONObject): String {
        val timeoutMs = WaitSubAgentsContract.clampTimeout(
            args.optLong("timeout_ms", WaitSubAgentsContract.DEFAULT_TIMEOUT_MS)
        )
        val onlyIds = WaitSubAgentsContract.parseIds(args.optString("ids", ""))
        val result = WaitSubAgentsContract.awaitAll(timeoutMs, onlyIds) {
            SubSessionProgress.snapshot().keys
        }
        return WaitSubAgentsContract.resultText(result)
    }

    suspend fun executeTyped(
        name: String, args: JSONObject, context: Context, settings: AppSettings
    ): ToolResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        // 强制全部工具在 IO 线程执行。
        // 防止个别工具内部（如联网搜索解析、写文件）未切线程导致 Agent 主循环和 UI 卡顿。
        if (name in settings.disabledTools) {
            return@withContext ToolResult.fail("工具 $name 已被用户在设置中关闭")
        }

        if (name in VISION_TOOLS) {
            val profile = settings.currentProfile()
            if (profile != null && !profile.supportsVision) {
                return@withContext ToolResult.fail(
                    "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}当前模型 [${profile.name}] 不支持图片输入，" +
                            "「${displayName(name)}」已禁用。请到设置里勾选该模型的「支持图片输入」，" +
                            "或换一个支持多模态的模型。"
                )
            }
        }

        // settings：AI 读写本端设置（对齐 FurAgent MCP），必须在其他分发之前
        if (name == net.xinkong.furagent.shared.util.SettingsContract.TOOL_NAME) {
            return@withContext toolResultFromText(SettingsTools.execute(args, context, settings))
        }

        // 元工具拦截（必须在其他分发之前）
        // 使用 JsonArgs 语法糖
        val a = JsonArgs(args)

        if (name == "tool_search") {
            val query = a.str("query")
            if (query.isBlank()) return@withContext ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}tool_search 需要 query 参数")
            val category = a.str("category")
            AgentLogger.log("TOOL", "tool_search query=$query category=$category")
            return@withContext ToolResult.ok(searchToolsForAgent(query, category, settings))        }
        if (name == "tool_load") {
            val toolName = a.str("name")
            if (toolName.isBlank()) return@withContext ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}tool_load 需要 name 参数")
            AgentLogger.log("TOOL", "tool_load name=$toolName")
            return@withContext toolResultFromText(loadToolForAgent(toolName, settings))        }
        if (name == "run_sub_session") {
            return@withContext toolResultFromText(runSubSession(args, context, settings))        }
        if (name == "sub_session") {
            return@withContext ToolResult.ok(querySubSession(args, context))        }
        if (name == "wait_sub_agents") {
            return@withContext ToolResult.ok(waitSubAgents(args))
        }
        if (name == "chat_history_search") {
            return@withContext ToolResult.ok(chatHistorySearch(args, context))
        }
        if (name == "history") {
            return@withContext toolResultFromText(HistoryTools.execute(
                args,
                context,
                BackupHelper.backupDirFor(getHost(context).trashDir())
            ))
        }

        AgentLogger.log("TOOL", "调用工具 $name\n参数:\n${sanitizeArgsForLog(name, args)}")

        val result: ToolResult = try {
            val mcpResult = McpTools.execute(name, args)
            if (mcpResult != null) {
                // 防止 output 已经带失败前缀时再补一次，导致 "Failed: Failed: xxx"。
                val text = when {
                    mcpResult.success -> mcpResult.output
                    mcpResult.output.startsWith("失败") -> mcpResult.output
                    else -> "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${mcpResult.output}"
                }
                if (mcpResult.success) ToolResult.ok(text) else ToolResult.fail(text)
            } else if (name == "python") {
                // 临时执行 Python 与桌面端 python 工具对齐。
                // 受 requireConfirmPython 控制（与 pytool run 同一个开关）。
                val code = a.str("code")
                if (code.isBlank()) return@withContext ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}python 需要 code 参数")
                val timeout = a.int("timeout", 60).coerceIn(1, 600)
                val workDir = a.str("work_dir")
                val stdinArgs = a.json("args") ?: JSONObject()

                if (settings.requireConfirmPython) {
                    val preview = if (code.length > 800) code.take(800) + "\n...(已截断)" else code
                    val approved = ConfirmationBroker.request(
                        "执行 Python 代码确认",
                        "AI 请求执行以下 Python 代码：\n\n$preview\n\n" +
                                "超时：$timeout 秒" +
                                if (workDir.isNotBlank()) "\n工作目录：$workDir" else ""
                    )
                    if (!approved) return@withContext ToolResult.fail("User rejected running Python code")
                }

                val r = net.xinkong.furagent.shared.skill.SkillStore.execCode(
                    code, stdinArgs, workDir, timeout
                )
                if (r.success) ToolResult.ok(r.output) else ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${r.output}")
            } else if (name == "pytool" || net.xinkong.furagent.shared.skill.SkillTools.isDynamicTool(name)) {
                val op = args.optString("op", "").lowercase()
                val isDynamic = net.xinkong.furagent.shared.skill.SkillTools.isDynamicTool(name)
                val isRun = isDynamic || (name == "pytool" && op == "run")
                val isWriteOp = name == "pytool" && (op == "create" || op == "delete")

                if (settings.requireConfirmPython) {
                    // 1) 脚本文件管理
                    if (isWriteOp) {
                        val targetName = args.optString("name", "").trim()
                        // 回灌 AI 的 rejectMessage 必须是英文协议串，中文只留在用户确认弹窗里
                        val action = if (op == "create") "create" else "delete"
                        val approved = ConfirmationBroker.request(
                            if (op == "create") "创建脚本确认" else "删除脚本确认",
                            "AI 请求${if (op == "create") "创建" else "删除"}脚本：$targetName\n\n" +
                                    "目录：${net.xinkong.furagent.shared.skill.SkillStore.scriptsDir().absolutePath}"
                        )
                        if (!approved) return@withContext ToolResult.fail("User rejected the ${action} script")
                    }

                    // 2) 执行脚本
                    if (isRun) {
                        val scriptName = if (isDynamic) {
                            name.removePrefix(net.xinkong.furagent.shared.skill.SkillStore.TOOL_PREFIX)
                        } else {
                            args.optString("name", "").trim()
                        }
                        val scriptArgs = if (isDynamic) {
                            args
                        } else {
                            args.optJSONObject("args") ?: JSONObject()
                        }
                        val meta = net.xinkong.furagent.shared.skill.SkillStore.find(scriptName)
                        if (meta != null) {
                            val cfg = net.xinkong.furagent.shared.skill.SkillStore.loadConfig(scriptName)
                            val timeout = net.xinkong.furagent.shared.skill.SkillStore.effectiveTimeout(meta, cfg)
                            val argsPreview = if (scriptArgs.length() == 0) "(无)" else scriptArgs.toString(2)
                            val approved = ConfirmationBroker.request(
                                "执行 Python 脚本确认",
                                "AI 请求运行脚本：\n${meta.name}\n\n" +
                                        "文件：${meta.file.absolutePath}\n" +
                                        "参数：\n$argsPreview\n\n" +
                                        "超时：$timeout 秒"
                            )
                            if (!approved) return@withContext ToolResult.fail("User rejected running the script")
                        }
                    }
                }
                val skillResult = net.xinkong.furagent.shared.skill.SkillTools.execute(name, args)
                if (skillResult != null) {
                    if (skillResult.success) ToolResult.ok(skillResult.output)
                    else if (skillResult.output.startsWith("失败")) ToolResult.fail(skillResult.output)
                    else ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${skillResult.output}")
                } else {
                    ToolResult.fail("未知工具：$name")
                }
            } else {
                val host = getHost(context)

                if (name == "text" && args.optString("op", "") == "batch_replace" &&
                    settings.requireConfirmWrite
                ) {
                    // text batch_replace 走 CommonTools 的 glob 批量写，绕过写确认。
                    val preview = CommonTools.previewBatchReplace(args, host)
                    if (preview != null) {
                        val list = preview.matchedFiles.take(12).joinToString("\n") { "· $it" }
                        val more = if (preview.matchedFiles.size > 12)
                            "\n… 等共 ${preview.matchedFiles.size} 个文件" else ""
                        val msg = "AI 请求批量替换 ${preview.matchedFiles.size} 个文件，共 ${preview.totalMatches} 处：\n$list$more\n\n" +
                            (if (preview.sample.isNotBlank()) "替换预览：\n${preview.sample}\n\n" else "") +
                            "文件会被直接修改（不经回收站），是否允许？"
                        if (!ConfirmationBroker.request("批量替换确认", msg, rememberKey = "write_file")) {
                            return@withContext ToolResult.fail("User rejected the bulk replace; file unchanged")
                        }
                    }
                }

                if (name == "write_file") {
                    toolResultFromText(confirmThenWrite(args, host, settings, context))
                } else {
                    val commonResult = CommonTools.execute(name, args, host)

                    if (commonResult != null) {
                        if (commonResult.success) ToolResult.ok(commonResult.output)
                        else ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}${commonResult.output}")
                    } else {
                        // 查表路由，O(1) 速度
                        toolResultFromText(PRIVATE_ROUTER[name]?.invoke(args, context, settings) ?: "未知工具：$name")
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                ensureActive()
            }
            AgentLogger.log(
                "ERR",
                "工具 $name 执行异常：${e.describe}"
            )
            ToolResult.fail("工具执行异常：${e.message ?: "未知错误"}")
        }

        // RESULT 日志截断。
        // 原实现全量写入 AgentLogger.logs，execute_command 跑一次 Gradle 输出几十 MB、
        // grep 返回 5000 条命中、read_file 读 900KB 文件——全进内存 list 会造成：
        //   - UI 日志页渲染卡顿
        //   - 内存持续上涨（跑一天能到几百 MB）
        //   - 日志文件写盘时全量写
        // 现在只记录前 2000 字符 + 完整长度，需要看全文时从工具返回的上下文里找。
        val logResult = if (result.output.length > 2000) {
            result.output.take(2000) + "\n...（已截断，完整长度 ${result.output.length} 字符）"
        } else {
            result.output
        }
        AgentLogger.log("RESULT", "工具 $name 返回:\n$logResult")
        result
    }

    /**
     * 兼容包装：定时任务、工作流、远端工具等只需要输出文本的调用点。
     * Agent 主循环请用 executeTyped 拿权威 success，不要靠文本猜成败。
     */
    suspend fun execute(
        name: String, args: JSONObject, context: Context, settings: AppSettings
    ): String = executeTyped(name, args, context, settings).output

    /** 工具只返回 String 时的文本兜底；权威 ToolResult 不走这里。 */
    private fun toolResultFromText(output: String): ToolResult =
        if (net.xinkong.furagent.shared.util.isToolFailure(output)) {
            ToolResult.fail(output)
        } else {
            ToolResult.ok(output)
        }
}

internal fun normalizeAlias(path: String): String =
    net.xinkong.furagent.shared.util.PathAlias.expandAndroid(path, SDCARD_PATH)