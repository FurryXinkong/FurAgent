package net.xinkong.furagent.desktop.tools
import net.xinkong.furagent.shared.util.isToolFailure

import net.xinkong.furagent.shared.util.intIn
import net.xinkong.furagent.shared.util.lower

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.desktop.system.DesktopPlatform

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.data.Session

import kotlinx.coroutines.*
import net.xinkong.furagent.desktop.core.DesktopAgent
import net.xinkong.furagent.desktop.core.DesktopConfirmation
import net.xinkong.furagent.desktop.core.TaskRuntime
import net.xinkong.furagent.desktop.core.currentSessionId
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.OutputCompressor
import net.xinkong.furagent.shared.tools.*
import net.xinkong.furagent.shared.util.ChatHistorySearch
import net.xinkong.furagent.shared.util.ContentHandleStore
import net.xinkong.furagent.shared.util.SubSessionReuseContract
import net.xinkong.furagent.shared.util.WaitSubAgentsContract
import net.xinkong.furagent.shared.util.sanitizeJsonControlChars
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

object DesktopTools {

    data class DesktopTool(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    private val VISION_TOOLS = setOf("screenshot", "view_image")

    /**
     * 图片编码前的字节上限。
     * 必须与 DesktopAgent.readAsDataUrl 的 MAX_IMAGE_BYTES 保持一致，
     * 否则会出现「view_image 说加载成功，但下一轮 AI 看不到图」的静默失败。
     */
    private const val MAX_IMAGE_BYTES = 5L * 1024 * 1024

    private val baseTools: List<DesktopTool> by lazy {
        val common = CommonToolSchemas.SPECS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val private = listOf(
            DesktopTool("delete_file", "删除文件",
                "Delete files on the computer, with batch support. Pass a paths array, or a single path, or dir + glob for recursive matching (e.g. dir=~/.furagent/temp glob=*.log; include_dirs=true to match directories as well). Files are not actually erased but moved to the recycle bin (~/.furagent/temp/trash), and the user decides when to empty it. Up to 500 targets at a time.",
                """{"type":"object","properties":{"path":{"type":"string"},"paths":{"type":"array","items":{"type":"string"},"description":"Array of target paths for bulk delete"},"dir":{"type":"string","description":"Directory used with glob for bulk delete"},"glob":{"type":"string","description":"Filename pattern under dir, e.g. *.log, default *"},"include_dirs":{"type":"boolean","description":"Whether to include directories in dir+glob matches, default false"},"max_depth":{"type":"integer","description":"Recursion depth for dir+glob, default 15"},"max_targets":{"type":"integer","description":"Max targets per batch, default 500, range 1-2000"}},"required":[]}"""),
            DesktopTool("file_op", "文件操作",
                "文件写操作（需确认），与手机端一致。op=create 创建文件（path + content）；op=edit 覆盖已有文件（path + content，改前自动备份）；op=rename 重命名/移动（old_path + new_path，跨盘自动降级且源进回收站，overwrite=true 可覆盖）；op=copy 复制（source + dest，支持目录递归，overwrite=true 可覆盖）；op=delete 删除（支持批量，参数同 delete_file：paths 数组 / path / dir+glob，进回收站）。危险根目录会被拒绝。",
                """{"type":"object","properties":{"op":{"type":"string","enum":["create","delete","rename","copy","edit"]},"path":{"type":"string"},"paths":{"type":"array","items":{"type":"string"}},"dir":{"type":"string"},"glob":{"type":"string"},"include_dirs":{"type":"boolean"},"max_depth":{"type":"integer"},"content":{"type":"string"},"old_path":{"type":"string"},"new_path":{"type":"string"},"source":{"type":"string"},"dest":{"type":"string"},"overwrite":{"type":"boolean"}},"required":["op"]}"""),
            DesktopTool("execute_command", "执行命令",
                "在电脑上执行系统命令。危险操作，默认 30 秒超时。执行过程中的实时输出可在日志页和右上角浮层查看。可用 grep_filter 传正则只保留匹配的输出行，避免长输出灌满上下文。",
                """{"type":"object","properties":{"command":{"type":"string"},"timeout":{"type":"integer"},"cwd":{"type":"string"},"grep_filter":{"type":"string","description":"Optional regex; only output lines matching it are returned"}},"required":["command"]}"""),
            DesktopTool("open_url", "打开网址",
                "用电脑上的默认浏览器打开网址。",
                """{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}"""),
            DesktopTool("view_image", "查看图片",
                "Load a local image and attach it to the next turn's context so the AI can see the image content directly. Requires the current model to support image input." +
                        "Images larger than 5MB will be rejected (you can compress or crop first).",
                """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}""")
        )
        val workflow = WorkflowTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val schedule = ScheduleTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val startup = StartupTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val system = SystemIntegrationTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val apps = AppTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val screenshot = ScreenshotTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val memory = MemoryTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val diary = DiaryTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        // 知识库（双端共用 shared 的检索层）
        val kb = net.xinkong.furagent.shared.knowledge.KnowledgeTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        // 双端配置同步
        val configSync = net.xinkong.furagent.shared.config.ConfigTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val dataSync = net.xinkong.furagent.desktop.bridge.DesktopSyncTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val mcpManage = McpManageTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val appSettings = SettingsTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val python = PythonTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val web = WebTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val screen = ScreenTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val codeEdit = CodeEditTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val skill = SkillTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        // 动态脚本工具 每个自定义脚本注册成一个独立工具 pytool_<name>。
        // 脚本增删后需刷新缓存（见 invalidateCache）。
        val dynamicSkills = SkillTools.dynamicTools().map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val document = DocumentTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val imageGen = ImageGenTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val download = DownloadTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val history = HistoryTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val cloudMedia = net.xinkong.furagent.shared.media.CloudMediaTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val env = EnvTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val browser = BrowserTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val wake = WakeTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val rules = RuleTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val scrcpy = ScrcpyTools.TOOLS.map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }

        buildList {
            addAll(common)
            addAll(private)
            addAll(workflow)
            addAll(schedule)
            addAll(system)
            addAll(apps)
            addAll(screenshot)
            addAll(memory)
            addAll(diary)
            addAll(kb)
            addAll(configSync)
            addAll(dataSync)
            addAll(mcpManage)
            addAll(appSettings)
            addAll(python)
            addAll(web)
            addAll(screen)
            addAll(codeEdit)
            addAll(skill)
            addAll(dynamicSkills)
            addAll(document)
            addAll(imageGen)
            addAll(download)
            addAll(history)
            addAll(cloudMedia)
            addAll(env)
            addAll(browser)
            addAll(wake)
            addAll(rules)
            addAll(scrcpy)
        }
    }

    @Volatile private var cachedToolList: List<DesktopTool>? = null
    @Volatile private var cacheExpireAt: Long = 0L

    /**
     * 全量工具列表（含 MCP）。1 秒缓存，避免频繁读 McpManager。
     *
     * P0 改造 Agent 循环已不再直接调用此方法构建 tools 数组，
     * 改用 getToolListWithLoaded。但本方法仍被 UI / 桥接 / allToolNames 使用。
     */
    fun getToolList(): List<DesktopTool> {
        val now = System.currentTimeMillis()
        val cached = cachedToolList
        if (cached != null && now < cacheExpireAt) return cached

        val mcp = McpTools.getTools().map {
            DesktopTool(it.name, it.displayName, it.description, it.paramsSchema)
        }
        val result = if (mcp.isEmpty()) baseTools else baseTools + mcp
        cachedToolList = result
        cacheExpireAt = now + 1000
        return result
    }

    val TOOLS: List<DesktopTool> get() = getToolList()

    // 分层工具系统

    /**
     * 核心工具 + 已加载工具 + 元工具。
     *
     * Agent 循环里每轮调用，loadedNames 是跨轮次累积的"已加载工具名集合"。
     */
    fun getToolListWithLoaded(loadedNames: Set<String>): List<DesktopTool> {
        val result = mutableListOf<DesktopTool>()
        // 脚本配置 2026-10-18 脚本开关已从 disabledTools 迁到各自的 config.json，
        // dynamicTools() 已按配置过滤，这里不再重复判断。
        getToolList().forEach { t ->
            val isCore = t.name in ToolCategory.CORE_TOOL_NAMES
            val isLoaded = t.name in loadedNames
            // 动态脚本工具 pytool_<name> 始终加入，让 AI 一眼看到有哪些脚本可用。
            val isDynamicSkill = SkillTools.isDynamicTool(t.name)
            if (isCore || isLoaded || isDynamicSkill) result.add(t)
        }
        result.add(buildToolSearchSpec())
        result.add(buildToolLoadSpec())
        // reexecute：AI 用短参数重放历史工具调用，避免重写整段脚本（始终发送）
        result.add(DesktopTool(
            "reexecute", "再执行",
            net.xinkong.furagent.shared.util.ToolReplay.DESCRIPTION,
            net.xinkong.furagent.shared.util.ToolReplay.parametersSchema().toString()
        ))
        result.add(DesktopTool(
            net.xinkong.furagent.shared.util.AskUserContract.TOOL_NAME, "询问用户",
            net.xinkong.furagent.shared.util.AskUserContract.DESCRIPTION,
            net.xinkong.furagent.shared.util.AskUserContract.parametersSchema().toString()
        ))
        return result
    }

    /**
     * 把当前所有可用工具（含 PhoneTools 和 MCP）转成 CatalogTool。
     *
     * 用于构建目录文本和搜索。不做 disabled / vision 过滤
     * （过滤条件在 ToolCatalog 的调用点传）。
     */
    private fun getCatalogTools(): List<CatalogTool> {
        val out = mutableListOf<CatalogTool>()

        // 桌面工具（含 MCP）
        getToolList().forEach { t ->
            out.add(
                CatalogTool(
                    name = t.name,
                    displayName = t.displayName,
                    description = t.description,
                    paramsSchema = t.paramsSchema
                )
            )
        }

        // 手机桥接工具
        PhoneTools.TOOLS.forEach { pt ->
            out.add(
                CatalogTool(
                    name = pt.name,
                    displayName = pt.displayName,
                    description = pt.description,
                    paramsSchema = pt.paramsSchema
                )
            )
        }

        return out
    }

    /**
     * 构建 tool_search 的 spec（description 内嵌目录）。
     */
    // buildToolSearchSpec 缓存。
    // getToolListWithLoaded 每轮 Agent 循环都调，每次都走 getCatalogTools + 拼字符串。
    // 一轮用 5 次工具 = 重建 5 次。缓存后 5 秒内只重建 1 次。
    @Volatile private var cachedSearchSpec: DesktopTool? = null
    @Volatile private var cachedSearchSpecKey: String = ""
    @Volatile private var cachedSearchSpecAt: Long = 0L
    private const val SEARCH_SPEC_CACHE_MS = 5000L

    private fun buildToolSearchSpec(): DesktopTool {
        val settings = DesktopSettingsHolder.current
        val profile = settings.currentProfile()
        val visionEnabled = profile?.supportsVision ?: true
        val disabled = settings.disabledTools

        // 缓存键 = disabled hash + visionEnabled；MCP/skill 变化靠 5 秒窗口兜底
        val cacheKey = "${disabled.hashCode()}_$visionEnabled"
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
            disabled = disabled,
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

        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("query", JSONObject().apply {
                    put("type", "string")
                    put("description", "Natural-language description of what you need to do")
                })
                put("category", JSONObject().apply {
                    put("type", "string")
                    put("description", "Optional, filter by category")
                })
            })
            put("required", JSONArray().apply { put("query") })
        }.toString()

        val spec = DesktopTool("tool_search", "Tool Search", desc, schema)
        // Write to cache
        cachedSearchSpec = spec
        cachedSearchSpecKey = cacheKey
        cachedSearchSpecAt = now
        return spec
    }

    private fun buildToolLoadSpec(): DesktopTool {
        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("name", JSONObject().apply {
                    put("type", "string")
                    put("description", "Tool name")
                })
            })
            put("required", JSONArray().apply { put("name") })
        }.toString()

        return DesktopTool(
            "tool_load", "加载工具",
            "Directly load the full definition of a specified tool. Use this if you have already seen the tool name in the tool_search catalog.",
            schema
        )
    }

    /**
     * 供 Agent 循环调用：搜索工具，返回 AI 易读的文本。
     */
    fun searchToolsForAgent(query: String, category: String): String {
        val catalog = getCatalogTools()
        val settings = DesktopSettingsHolder.current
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
     * 供 Agent 循环调用：加载单个工具详情。
     */
    fun loadToolForAgent(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}未提供工具名"

        val settings = DesktopSettingsHolder.current
        val profile = settings.currentProfile()
        val visionEnabled = profile?.supportsVision ?: true
        if (!visionEnabled && trimmed in VISION_TOOLS) {
            return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}当前模型不支持图片输入，「$trimmed」已禁用。"
        }
        if (trimmed in settings.disabledTools) {
            return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}工具 $trimmed 已被用户在设置中关闭。"
        }

        val tool = getCatalogTools().firstOrNull { it.name == trimmed }
            ?: run {
                // 名字输错时给候选，而不是直接死。
                // 之前只做精确匹配，输错一个字母就「未找到」，模型只能重新 tool_search。
                val cands = getCatalogTools()
                    .map { it.name to ToolCatalog.editDistancePublic(it.name, trimmed) }
                    .filter { it.second <= 2 }
                    .sortedBy { it.second }
                    .take(3)
                    .map { it.first }
                if (cands.isEmpty()) {
                    return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}未找到工具 $trimmed。可以先调用 tool_search 查看可用工具。"
                }
                return "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}未找到工具 $trimmed。你是不是想用：${cands.joinToString(" / ")}？\n" +
                        "直接重调 tool_load(name=\"${cands.first()}\") 即可。"
            }

        return ToolCatalog.renderToolDetail(tool)
    }

    // displayName / findToolNameByDisplay

    fun displayName(name: String): String {
        // 元工具显式映射（不在 baseTools 里）
        when (name) {
            "tool_search" -> return "工具搜索"
            "tool_load" -> return "加载工具"
            "reexecute" -> return "再执行"
        }
        baseTools.firstOrNull { it.name == name }?.let { return it.displayName }
        if (name.startsWith("mcp__")) {
            McpTools.getTools().firstOrNull { it.name == name }?.let { return it.displayName }
        }
        if (name.startsWith("phone_")) {
            PhoneTools.TOOLS.firstOrNull { it.name == name }?.let { return it.displayName }
        }
        return name
    }

    fun allToolNames(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        getToolList().forEach { out.add(it.name to it.displayName) }
        PhoneTools.TOOLS.forEach { out.add(it.name to it.displayName) }
        return out
    }

    // 执行分发

    private val host: ToolHost = DesktopToolHost()

    /**
     * 执行工具。
     *
     * sessionId 走 nullable 参数（默认 null）：
     *   - null = 读当前协程上下文里的会话 id（SessionIdElement），主对话默认行为
     *   - "" = 明确不归属任何会话（定时任务、系统级后台执行）
     *   - 非空 = 显式指定
     *
     * 为什么不是 String = currentSessionId() Kotlin 不允许在默认参数值里
     * 调 suspend 函数（编译报 "Suspend function call in default parameter value is unsupported"）。
     */
    suspend fun execute(
        name: String,
        argsJson: String,
        sessionId: String? = null
    ): ToolResult {
        val sid = sessionId ?: currentSessionId()
        val subtitle: String = when (name) {
            "execute_command" -> try {
                if (argsJson.isBlank()) "" else JSONObject(argsJson).optString("command", "")
            } catch (_: Exception) { "" }
            else -> ""
        }
        return TaskRuntime.withTask(name, displayName(name), subtitle, sid) {
            doExecute(name, argsJson)
        }
    }

    // 子会话执行进度（聊天页顶部功能区实时展示；按 subId 区分并行子会话，避免互踩）
    object SubSessionProgress {
        data class Entry(
            /** 子会话 id：UI 必须按 id 关联，按标题关联会在同名任务时串台。 */
            val id: String = "",
            val title: String = "",
            val steps: Int = 0,
            val lastTool: String = "",
            /** 当前阶段：思考中 / 生成中 / 执行工具 */
            val phase: String = "",
            /** 最新一行内容（思考 / 输出 / 工具结果），用户能看到它在干什么 */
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
            /** 每个并行子会话各自的实时状态，供 UI 逐个展示（解决「并行时只看得到最后一个」）。 */
            val agents: List<Entry> = emptyList(),
            /** 已完成子会话的最终状态与摘要，按 id 索引。 */
            val results: Map<String, Result> = emptyMap()
        )

        /** 子会话完成事件：回流主对话注入「子代理完成」通知 */
        data class Completed(
            val originId: String,
            val subId: String,
            val title: String,
            val msgCount: Int,
            val summary: String,
            /** done / failed；取消的事件由 emitOrSkip 吞掉，不会到这里。 */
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

        // 子会话运行中，status 查询与 start/update/finish 可能并发；
        // 用同步 Map + 快照，保证任何遍历都不会撞上并发修改。
        private val entries: MutableMap<String, Entry> =
            java.util.Collections.synchronizedMap(LinkedHashMap<String, Entry>())
        private val results: MutableMap<String, Result> =
            java.util.Collections.synchronizedMap(LinkedHashMap<String, Result>())
        private val _state = kotlinx.coroutines.flow.MutableStateFlow(State())
        val state: kotlinx.coroutines.flow.StateFlow<State> = _state
        private val _events =
            kotlinx.coroutines.flow.MutableSharedFlow<Completed>(extraBufferCapacity = 32)
        val events: kotlinx.coroutines.flow.SharedFlow<Completed> = _events

        /** 被用户主动取消的子会话：不再发"完成"通知，避免唤醒主对话。 */
        private val cancelled = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        /**
         * 复用判定与真正启动之间的原子占位。
         * running 快照要等 job launch 后才写入，两个并发追问可能同时通过检查；
         * tryClaim 让「检查 + 占位」成为一步，败者立刻拿到明确失败。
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

        /** emitCompleted 的唯一入口；被取消的子会话直接吞掉事件。 */
        fun emitOrSkip(e: Completed) {
            if (cancelled.contains(e.subId)) {
                cancelled.remove(e.subId)
                // 取消的子会话不会再有人消费升级问题，别留在内存里
                decisionRequests.remove(e.subId)
                return
            }
            results[e.subId] = Result(e.status, e.summary)
            refresh()
            _events.tryEmit(e)
        }

        @Synchronized
        private fun refresh() {
            // Collections.synchronizedMap 的集合视图遍历必须显式锁 map 本身，
            // 否则子会话运行中 status 查询仍可能撞上 start/update 的写入。
            val snapshot = synchronized(entries) { entries.values.toList() }
            val newest = snapshot.lastOrNull()
            _state.value = State(
                running = snapshot.isNotEmpty(),
                activeCount = snapshot.size,
                title = newest?.title ?: "",
                steps = snapshot.sumOf { it.steps },
                lastTool = newest?.lastTool ?: "",
                phase = newest?.phase ?: "",
                snippet = newest?.snippet ?: "",
                agents = snapshot,
                results = synchronized(results) { LinkedHashMap(results) }
            )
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

        /* 可见性 子代理正在干什么 —— 阶段 + 最新一行内容 */
        @Synchronized fun updatePhase(id: String, phase: String, snippet: String) {
            val e = entries[id] ?: return
            if (e.phase == phase && e.snippet == snippet) return
            entries[id] = e.copy(phase = phase, snippet = snippet)
            refresh()
        }

        @Synchronized fun finish(id: String) {
            entries.remove(id)
            refresh()
        }

        @Synchronized fun snapshot(): Map<String, Entry> = synchronized(entries) { LinkedHashMap(entries) }

        @Synchronized fun emitCompleted(c: Completed) {
            _events.tryEmit(c)
        }
    }

    // 原 object CurrentTaskSession 的语义已拆成两部分：
    //   - 工具归属 → 协程级 SessionIdElement（见 SessionContext.kt），随协程结束自动清空
    //   - UI 显示 → 下面的过渡 shim（Main.kt 的 UI 层单向写入，Agent 主逻辑不再读写）
    /**
     * 2 过渡 shim UI 层「当前显示中的会话 id」。
     *
     * 只代表"用户此刻在看哪个会话"，由 Main.kt 的 UI 层在 currentSessionId 变化时写入。
     * Agent 主逻辑已改用协程上下文（SessionIdElement），不再读写此字段。
     * 目前供 HistoryPage 等 UI 页面按会话过滤用。
     * 下批会把 currentSessionId 作为参数传到各 UI 页面，届时可删除本 object。
     */
    object CurrentTaskSession {
        @Volatile var id: String = ""
    }

    /**
     * 子会话硬上限 子代理最多跑多少轮。
     *
     * 为什么不能直接继承 settings.maxToolCallLoops：
     * 用户把主会话调到 100 轮是为了自己长任务，但主代理可能一口气
     * 派出好几个子代理，每个都跑 100 轮 → 一次就烧掉整个月的额度。
     * 从 shared 统一常量，双端一致。
     */
    private const val SUB_MAX_LOOPS = net.xinkong.furagent.shared.data.SubSessionLimits.SUB_MAX_LOOPS

    /**
     * 截断补总结 子会话被强制截断后，让它自己回头总结一次。
     *
     * 为什么只跑 1 轮：再多就是又一次全量上下文请求，
     * 子代理这时候还在回忆上一轮的工具输出，烧钱而不产出。
     * 1 轮足够它把「做了什么 / 卡在哪」说清楚。
     *
     * 什么时候不补：已经有一段正常的 assistant 文字。
     * 那说明它自己已经总结过了，再问一次是浪费。
     */
    private suspend fun summarizeIfTruncated(
        history: List<ChatMessage>,
        settings: DesktopSettings,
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
        return try {
            DesktopAgent.runTurn(
                settings = settings,
                history = history + nudge,
                maxLoopsOverride = 1,
                onUpdate = {},
                onThinking = {},
                onReasoning = {},
                onStream = {},
                onStreamCommit = {}
            )
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            history
        }
    }

    /** 子会话收尾摘要：必须能看出它干了什么、停在哪。 */
    /**
     * 从子会话历史里抽出「工具调用明细」：工具名 + 关键参数摘要。
     *
     * 为什么需要：主对话只看最后一段文本时，子代理干了 30 步活
     * 但最后一句可能是「我会先定位这些文件」，等于什么都没说。
     * 把工具调用列出来，主对话才能判断它到底做了什么、卡在哪。
     */
    private fun buildToolTrace(h: List<ChatMessage>, limit: Int = 40): String {
        val calls = h.filter { it.type == "tool_call" }
        if (calls.isEmpty()) return ""
        val sb = StringBuilder()
        calls.take(limit).forEachIndexed { idx, m ->
            val lines = m.content.lineSequence().toList()
            val name = lines.firstOrNull()?.trim().orEmpty()
            // 参数行：取第二行起，压成一行，截断到 120 字符
            val argLine = lines.drop(1).joinToString(" ") { it.trim() }
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(120)
            sb.append("  ${idx + 1}. $name")
            if (argLine.isNotBlank()) sb.append(" | ").append(argLine)
            sb.append('\n')
        }
        if (calls.size > limit) {
            sb.append("  ...（还有 ${calls.size - limit} 次调用未列出）\n")
        }
        return sb.toString()
    }

    private fun buildSubSummary(h: List<ChatMessage>, hitLimit: Boolean): String {
        val toolCalls = h.filter { it.type == "tool_call" }
        val lastText = h.lastOrNull { it.type == "text" && it.role == "assistant" }
            ?.content?.trim().orEmpty()
        val errs = h.count { it.type == "tool_result" && isToolFailure(it.content) }
        val sb = StringBuilder()
        if (hitLimit) {
            sb.append("【未完成】子会话达到轮数上限（$SUB_MAX_LOOPS）被截断，下面是它已经做到的部分。\n")
        }
        sb.append("工具调用 ${toolCalls.size} 次")
        if (errs > 0) sb.append("，失败 $errs 次")
        val tools = toolCalls.mapNotNull {
            it.content.lineSequence().firstOrNull()?.trim()?.takeIf { n -> n.isNotBlank() }
        }.distinct().take(8)
        if (tools.isNotEmpty()) sb.append("：").append(tools.joinToString("、"))
        sb.append("\n")
        // 工具调用明细：让主对话能看出它到底做了什么，而不是只看到一句总结
        val trace = buildToolTrace(h, limit = 20)
        if (trace.isNotBlank()) {
            sb.append("调用明细：\n").append(trace)
        }
        if (lastText.isNotBlank()) {
            sb.append("最终输出：\n").append(lastText.take(600))
        } else {
            sb.append("（子会话没有文本回答——只调了工具，点入子会话看完整过程）")
        }
        return sb.toString()
    }


    /**
     * AI 主动终止 正在执行的子会话 Job 表（subId → Job）。
     * sub_session(op=stop) 据此 cancel 对应协程。
     */
    private val subSessionJobs =
        java.util.concurrent.ConcurrentHashMap<String, Job>()

    // 子会话后台执行作用域（独立于主任务，互不阻塞、互不误杀）
    private val subSessionScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
                // 打上子会话标记：确认弹窗在该协程里会被自动拒绝，避免卡 300 秒
                CoroutineName(
                    DesktopConfirmation.SUBSESSION_COROUTINE_NAME
                )
    )

    /**
     * 子代理：派生一个不携带历史的独立子会话执行 task，后台并行跑完存盘。
     * tool_result 首行约定 "SUB_SESSION:{subId}"，聊天页据此渲染子会话卡片。
     *
     * 可复用 传 session_id 时复用已有子会话（带上它的历史继续跑），
     * 不传则新建。这样主代理可以追问同一个子代理，而不是每次都开新的。
     */
    private suspend fun runSubSession(args: JSONObject): ToolResult {
        val rawTask = args.str("task")
        if (rawTask.isBlank()) return ToolResult.fail("run_sub_session 需要 task 参数")
        // expect：期望的返回格式约定。
        // 不传时子代理可能只回一句「我会先定位这些文件」，主对话拿不到可用结论。
        // 传了就追加到任务末尾，强制它按格式输出。
        val expect = args.str("expect")
        val task = if (expect.isBlank()) rawTask else buildString {
            append(rawTask)
            append("\n\n【返回格式要求】\n")
            append(expect)
            append("\n请严格按上述格式输出最终结果，不要只描述你打算做什么。")
        }
        val reuseId = args.str("session_id")

        // ============ 复用已有子会话 ============
        if (reuseId.isNotEmpty()) {
            // 双端统一判定；tryClaim 让「检查 + 占位」原子化，
            // 避免两个并发追问同时通过 running 检查而重复派发。
            val existing = DesktopSessionStore.load(reuseId)
            val check = SubSessionReuseContract.decide(
                sessionId = reuseId,
                exists = { existing != null },
                parentIdOf = { existing?.parentId },
                isRunning = { SubSessionProgress.snapshot().containsKey(it) || !SubSessionProgress.tryClaim(it) }
            )
            if (check is SubSessionReuseContract.Decision.Reject) {
                return ToolResult.fail(SubSessionReuseContract.message(check, reuseId))
            }
            existing!!
            val now = System.currentTimeMillis()
            val parentSessionId = existing.parentId
            val title = existing.title.removePrefix("↳ ").ifBlank { task.take(30) }
            // 带上已有历史 + 新任务
            val initial = existing.messages + ChatMessage(role = "user", content = task, timestamp = now)

            // 复用分支同样要登记：否则停止母会话时级联取消找不到它，
            // 重启后也不会把它当作被中断的子会话上报。
            SubSessionRegistry.register(reuseId, title, task, parentSessionId)
            SubSessionProgress.start(reuseId, title)
            val job = subSessionScope.launch {
                // sessionId 通过协程上下文传递（见 SessionContext.kt），
                // 已删除全局 CurrentTaskSession 变量。runTurn 内部
                // withContext(SessionIdElement(reuseId))，所有工具执行、
                // 历史归属都归属到 reuseId，不再与并行子会话/主会话互相覆盖。
                var subHistory: List<ChatMessage> = initial
                var subError: String? = null
                try {
                    val finalHistory = DesktopAgent.runTurn(
                        settings = DesktopSettingsHolder.current,
                        history = initial,
                        sessionId = reuseId,
                        // 子代理模型：设置里单独指定过就用它，否则回退主对话模型
                        profileOverride = DesktopSettingsHolder.current.currentSubAgentProfile(),
                        // 复用同样受硬轮数上限约束：用户主会话的高轮数设置不该
                        // 在反复追问子代理时变成额度黑洞（新建分支早已 clamp）。
                        maxLoopsOverride = minOf(
                            DesktopSettingsHolder.current.maxToolCallLoops,
                            SUB_MAX_LOOPS
                        ),
                        onUpdate = { h ->
                            subHistory = h
                            SubSessionProgress.update(
                                reuseId,
                                h.count { m -> m.type == "tool_call" },
                                h.lastOrNull { m -> m.type == "tool_call" }
                                    ?.content?.lineSequence()?.firstOrNull() ?: ""
                            )
                        },
                        onThinking = { t ->
                            SubSessionProgress.updatePhase(reuseId, "思考中", t.take(120))
                        },
                        onReasoning = { r ->
                            SubSessionProgress.updatePhase(reuseId, "推理中", r.take(120))
                        },
                        onStream = { c ->
                            SubSessionProgress.updatePhase(reuseId, "生成中", c.take(120))
                        },
                        onStreamCommit = { }
                    )
                    subHistory = finalHistory
                    // 与新建分支一致：撞到上限也要给主对话一个交代
                    subHistory = summarizeIfTruncated(subHistory, DesktopSettingsHolder.current)
                } catch (e: Exception) {
                    ensureActive()
                    subError = "${e.javaClass.simpleName}: ${e.message ?: "无消息"}"
                } finally {
                    SubSessionProgress.releaseClaim(reuseId)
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
                        DesktopSessionStore.save(
                            Session(
                                id = reuseId,
                                title = existing.title,
                                createdAt = existing.createdAt,
                                updatedAt = System.currentTimeMillis(),
                                parentId = parentSessionId,
                                messages = subHistory
                            )
                        )
                    } catch (_: Exception) { }
                    SubSessionProgress.finish(reuseId)
                    subSessionJobs.remove(reuseId)
                    SubSessionRegistry.unregister(reuseId)
                    val summary = subHistory.lastOrNull {
                        it.type == "text" && it.role == "assistant"
                    }?.content?.take(800) ?: "（子会话未产生文本输出）"
                    SubSessionProgress.emitOrSkip(
                        SubSessionProgress.Completed(
                            originId = parentSessionId ?: "",
                            subId = reuseId,
                            title = title,
                            msgCount = subHistory.size,
                            summary = summary,
                            status = if (subError != null || summary.startsWith("Sub-agent failed:")) "failed" else "done",
                            decisionRequests = SubSessionProgress.drainDecisionRequests(reuseId)
                        )
                    )
                }
            }
            // 注册到 subSessionJobs 供 sub_session(op=stop) 使用。
            // 之前复用分支没注册，stop 找不到 job 返回"不在运行中"，但子会话实际在跑。
            subSessionJobs[reuseId] = job

            return ToolResult.ok(
                "SUB_SESSION:$reuseId\n" +
                        "title: $title\n" +
                        "status: running\n" +
                        "message_count: ${existing.messages.size}\n" +
                        "result: pending\n\n" +
                        "Reused this sub-agent with ${existing.messages.size} prior messages. It is running in the background. " +
                        "Call wait_sub_agents(ids=$reuseId) when you need the result, then " +
                        "sub_session(op=result, id=$reuseId)."
            )
        }

        // ============ 新建子会话 ============
        val title = args.str("title").ifBlank { task.take(30) }

        // ID：毫秒时间戳 + 4 位随机 hex，并发派发不撞
        val rndHex = java.lang.String.format(
            "%04x",
            java.util.concurrent.ThreadLocalRandom.current().nextInt(65536)
        )
        val subId = "sub_${System.currentTimeMillis()}_$rndHex"
        val now = System.currentTimeMillis()
        // 母会话快照：从协程上下文读，不再读全局 var
        // （runSubSession 是被主 Agent 调用的，主协程上下文里 SessionIdElement 就是母会话 id）
        val parentSessionId = currentSessionId().ifBlank { null }
        // 全新上下文：只有这条 task，不带父会话历史
        val initial = listOf(
            ChatMessage(role = "user", content = task, timestamp = now)
        )

        // 启动即存盘：子会话立刻出现在「子代理」列表，可随时点入
        try {
            DesktopSessionStore.save(
                Session(
                    id = subId,
                    title = "↳ $title",
                    createdAt = now,
                    updatedAt = now,
                    parentId = parentSessionId,
                    messages = initial
                )
            )
        } catch (e: Exception) {
            return ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}子会话初始存盘失败：${e.message}")
        }

        // 登记到重启恢复表：软件重启后能知道哪些子会话被中断了
        SubSessionRegistry.register(
            id = subId,
            title = title,
            task = task,
            parentId = parentSessionId
        )

        // 后台异步执行：主对话立即返回、互不阻塞；完成后覆盖保存全量过程
        SubSessionProgress.start(subId, title)
        val job = subSessionScope.launch {
            // sessionId 通过协程上下文传递：
            // runTurn 内部 withContext(SessionIdElement(subId))，
            // 子会话的每个工具、每次历史写入都归属 subId，
            // 不再需要临时改写全局，也不会与并行子会话/主会话互相覆盖。
            var subHistory: List<ChatMessage> = initial
            // 异常信息：非空表示子代理崩了，要回流给主对话
            var subError: String? = null
            // 可见性 持续累积流式内容，让用户能看到它在写什么
            val streamBuf = StringBuilder()
            // 硬上限 子会话不继承用户的高轮数设置
            val subLoops = minOf(DesktopSettingsHolder.current.maxToolCallLoops, SUB_MAX_LOOPS)
            try {
                val finalHistory = DesktopAgent.runTurn(
                    settings = DesktopSettingsHolder.current,
                    history = initial,
                    maxLoopsOverride = subLoops,
                    sessionId = subId,
                    // 子代理模型：设置里单独指定过就用它，否则回退主对话模型
                    profileOverride = DesktopSettingsHolder.current.currentSubAgentProfile(),
                    onUpdate = { h ->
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
                    onStream = { c ->
                        streamBuf.append(c)
                        SubSessionProgress.updatePhase(
                            subId, "生成中",
                            streamBuf.toString().takeLast(400).replace("\n", " ").trim().takeLast(120)
                        )
                    },
                    onStreamCommit = { streamBuf.setLength(0) }
                )
                subHistory = finalHistory
                // 截断补总结 跑到轮数上限也得给个交代，不能只剩一句
                // 「已达到最大工具调用轮数」就完事
                subHistory = summarizeIfTruncated(subHistory, DesktopSettingsHolder.current)
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                // 异常 / 被主 AI 主动中断（CancellationException）：
                // 同样要求它把现有结果总结完再存盘。
                // NonCancellable：父任务已经被 cancel，不加这个请求会立刻被打断。
                // 关键：异常不能静默吞掉。之前 catch 里什么都不记，
                // 主对话只看到「未产生文本输出」，完全不知道子代理是崩了还是没干活。
                subError = "${e.javaClass.simpleName}: ${e.message ?: "无消息"}"
                try {
                    subHistory = withContext(NonCancellable) {
                        summarizeIfTruncated(subHistory, DesktopSettingsHolder.current)
                    }
                } catch (_: Throwable) {
                    ensureActive()
                }
            } finally {
                // 失败标记必须落进会话历史：op=result 从落盘消息里读状态，
                // 只写进内存 Completed 会在进程重启后丢失，主代理误把崩溃当成功。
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
                    DesktopSessionStore.save(
                        Session(
                            id = subId,
                            title = "↳ $title",
                            createdAt = now,
                            updatedAt = System.currentTimeMillis(),
                            parentId = parentSessionId,
                            messages = subHistory
                        )
                    )
                } catch (_: Exception) { }
                // 不再恢复全局：协程上下文自动随协程结束
                SubSessionProgress.finish(subId)
                subSessionJobs.remove(subId)
                // 正常结束，从重启恢复表里注销
                SubSessionRegistry.unregister(subId)
                // 完成事件回流：主对话收到「子代理完成」通知
                val baseSummary = buildSubSummary(
                    subHistory,
                    hitLimit = subHistory.isNotEmpty() &&
                            subHistory.lastOrNull { it.type == "text" }?.content
                                ?.contains("已达到最大工具调用轮数") == true
                )
                SubSessionProgress.emitOrSkip(
                    SubSessionProgress.Completed(
                        originId = parentSessionId ?: "",
                        subId = subId,
                        title = title,
                        msgCount = subHistory.size,
                        summary = if (subError != null) {
                            "Sub-agent failed: $subError\n\n$baseSummary"
                        } else baseSummary,
                        status = if (subError != null) "failed" else "done",
                        decisionRequests = SubSessionProgress.drainDecisionRequests(subId)
                    )
                )
            }
        }
        subSessionJobs[subId] = job

        return ToolResult.ok(
            "SUB_SESSION:$subId\n" +
                    "title: $title\n" +
                    "status: running\n" +
                    "message_count: 1\n" +
                    "result: pending\n\n" +
                    "Sub-agent started in the background; it runs in parallel with the main conversation. " +
                    "Call wait_sub_agents(ids=$subId) when you need the result, then " +
                    "sub_session(op=result, id=$subId)."
        )
    }

    /**
     * 级联取消某母会话派生的所有子会话（用户点"停止"时调用）。
     * 子代理跑在独立 subSessionScope，主 job cancel 杀不到，必须在此按 parentId
     * 逐个 cancel job + 杀工具进程，并标记取消以吞掉它们的"完成"通知。
     */
    fun cancelSubSessionsByParent(parentId: String) {
        if (parentId.isBlank()) return
        val ids = SubSessionRegistry.idsByParent(parentId)
        ids.forEach { sid ->
            try { SubSessionProgress.markCancelled(sid) } catch (_: Throwable) { }
            try { subSessionJobs[sid]?.cancel() } catch (_: Throwable) { }
            try { TaskRuntime.cancelBySession(sid) } catch (_: Throwable) { }
            try { SubSessionProgress.finish(sid) } catch (_: Throwable) { }
            try { subSessionJobs.remove(sid) } catch (_: Throwable) { }
        }
    }

    /** sub_session 工具：查询子会话运行状态 / 列表 / 结果（op=status|list|result） */
    private fun querySubSession(args: JSONObject): ToolResult {
        val op = args.strOr("op", "status").ifBlank { "status" }
        val id = args.str("id")
        return when (op) {
            "status" -> {
                val snap = SubSessionProgress.snapshot()
                if (snap.isEmpty()) {
                    ToolResult.ok("No sub-agent is running.")
                } else {
                    ToolResult.ok(
                        snap.entries.joinToString("\n") { (sid, e) ->
                            "RUNNING $sid | ${e.title} | steps=${e.steps} | " +
                                    "elapsed=${e.elapsedMs / 1000}s | phase=${e.phase}" +
                                    (if (e.lastTool.isNotBlank()) " | last=${e.lastTool}" else "")
                        }
                    )
                }
            }
            "list" -> {
                val list = DesktopSessionStore.list().filter { it.parentId != null }
                if (list.isEmpty()) {
                    ToolResult.ok("No sub-session records.")
                } else {
                    ToolResult.ok(
                        list.joinToString("\n") { m ->
                            val cnt = DesktopSessionStore.load(m.id)?.messages?.size ?: 0
                            val status = if (SubSessionProgress.snapshot().containsKey(m.id)) "running"
                                else SubSessionProgress.state.value.results[m.id]?.status ?: "done"
                            "${m.id} | ${m.title} | messages=$cnt | status=$status"
                        }
                    )
                }
            }
            "result" -> {
                if (id.isBlank()) return ToolResult.fail("op=result 需要 id 参数")
                if (SubSessionProgress.snapshot().containsKey(id)) {
                    return ToolResult.ok("status: running\nsub_session: $id is still executing. Call wait_sub_agents(ids=$id) before reading its result.")
                }
                val s = DesktopSessionStore.load(id)
                    ?: return ToolResult.fail("找不到子会话 $id（可用 op=list 查看可用 id）")
                val finalText = s.messages.lastOrNull {
                    it.type == "text" && it.role == "assistant"
                }?.content ?: "（子会话未产生文本结果）"
                // 关键：不能只返回最后一段文本。子代理可能跑了 30 步，
                // 最后一句却是「我会先定位这些文件」，主对话等于什么都没拿到。
                // 把工具调用明细一并返回，主对话才能判断它做了什么、卡在哪。
                val trace = buildToolTrace(s.messages, limit = 60)
                val errCount = s.messages.count {
                    it.type == "tool_result" && isToolFailure(it.content)
                }
                val recorded = SubSessionProgress.state.value.results[id]?.status
                val failed = recorded == "failed" || finalText.startsWith("Sub-agent failed:") ||
                        finalText.contains("【子代理异常终止】")
                val sb = StringBuilder()
                // Machine-readable head so the model can check status deterministically.
                sb.append("status: ${if (failed) "failed" else (recorded ?: "done")}\n")
                sb.append("sub_session: $id | title: ${s.title} | messages: ${s.messages.size} | tool_failures: $errCount\n")
                if (trace.isNotBlank()) {
                    sb.append("\n工具调用明细：\n").append(trace)
                }
                sb.append("\nresult:\n").append(finalText.take(1500))
                ToolResult.ok(sb.toString())
            }
            "stop" -> {
                if (id.isBlank()) return ToolResult.fail("op=stop 需要 id 参数")
                val job = subSessionJobs[id]
                    ?: return ToolResult.fail("子会话 $id 不在运行中（可能已完成，可用 op=list 查看）")
                // job.cancel() 会触发子会话 finally 里的 SubSessionProgress.finish。
                // 这里不要再调 finish，否则状态会被提前标记完成。
                job.cancel()
                subSessionJobs.remove(id)
                ToolResult.ok("Stopped sub-session $id.")
            }
            else -> ToolResult.fail("op 取值为 status / list / result / stop")
        }
    }

    /** 检索当前会话聊天记录：只从本会话历史取片段，避免整段回灌撑爆上下文。 */
    private suspend fun chatHistorySearch(args: JSONObject): ToolResult {
        val sid = currentSessionId()
        if (sid.isBlank()) return ToolResult.fail("当前没有会话，无法检索聊天记录")
        val session = DesktopSessionStore.load(sid)
            ?: return ToolResult.fail("找不到当前会话 $sid")
        val msgs = session.messages.map { ChatHistorySearch.Msg(it.role, it.type, it.content) }
        val hits = ChatHistorySearch.search(
            msgs,
            args.str("query"),
            args.optInt("limit", ChatHistorySearch.DEFAULT_LIMIT),
            args.str("role")
        )
        return ToolResult.ok(ChatHistorySearch.render(hits))
    }

    /** 等待子代理全部完成：复用 shared 纯算法，快照由桌面 SubSessionProgress 提供。 */
    private suspend fun waitSubAgents(args: JSONObject): ToolResult {
        val timeoutMs = WaitSubAgentsContract.clampTimeout(
            args.optLong("timeout_ms", WaitSubAgentsContract.DEFAULT_TIMEOUT_MS)
        )
        val onlyIds = WaitSubAgentsContract.parseIds(args.str("ids"))
        val result = WaitSubAgentsContract.awaitAll(timeoutMs, onlyIds) {
            SubSessionProgress.snapshot().keys
        }
        return ToolResult.ok(WaitSubAgentsContract.resultText(result))
    }

    private suspend fun doExecute(name: String, argsJson: String): ToolResult {
        return try {
            // 解析前清洗非法控制字符（裸 NUL 等）。
            // org.json 遇到裸 NUL 会抛 "Unterminated string"，
            // 导致整个参数对象作废，工具收到空参数。
            val cleanJson = sanitizeJsonControlChars(argsJson)
            val rawArgs = if (cleanJson.isBlank()) JSONObject() else JSONObject(cleanJson)
            // 内容句柄展开：仅对白名单参数（如 write_file.content）生效。
            // 句柄失效在这里直接返回，工具永远不会收到未展开的 $vN。
            val expansion = ContentHandleStore.expandArgs(name, rawArgs, currentSessionId())
            if (!expansion.ok) return ToolResult.fail(expansion.error ?: "Handle expansion failed")
            val args = expansion.args

            // 元工具拦截（在 disabled / vision 检查之前，避免误拦）
            if (name == "tool_search") {
                val query = args.str("query")
                if (query.isBlank()) return ToolResult.fail("tool_search 需要 query 参数")
                val category = args.str("category")
                return ToolResult.ok(searchToolsForAgent(query, category))
            }
            if (name == "tool_load") {
                val toolName = args.str("name")
                if (toolName.isBlank()) return ToolResult.fail("tool_load 需要 name 参数")
                val text = loadToolForAgent(toolName)
                return if (isToolFailure(text)) {
                    ToolResult.fail(text.removePrefix(net.xinkong.furagent.shared.util.ProtocolText.FAILED).trim())
                } else {
                    ToolResult.ok(text)
                }
            }
            if (name == "run_sub_session") {
                return runSubSession(args)
            }
            if (name == "sub_session") {
                return querySubSession(args)
            }
            if (name == "wait_sub_agents") {
                return waitSubAgents(args)
            }
            if (name == "chat_history_search") {
                return chatHistorySearch(args)
            }
            if (name == "history") {
                return HistoryTools.execute(args, BackupHelper.backupDirFor(host.trashDir()))
            }

            // 执行期硬拦截：与手机端 ToolRegistry.execute 对齐。
            // loadToolForAgent 虽在加载时过滤 disabledTools，但 reexecute 等重放路径
            // 会直接走到这里；没有这层检查，用户已关闭的工具会被重放执行。
            if (name in DesktopSettingsHolder.current.disabledTools) {
                return ToolResult.fail("工具 $name 已被用户在设置中关闭")
            }

            if (name in VISION_TOOLS) {
                val profile = DesktopSettingsHolder.current.currentProfile()
                if (profile != null && !profile.supportsVision) {
                    return ToolResult.fail(
                        "当前模型 [${profile.name}] 不支持图片输入，「${displayName(name)}」已禁用。" +
                                "请到设置里勾选该模型的「支持图片输入」，或换一个支持多模态的模型。"
                    )
                }
            }

            McpTools.execute(name, args)?.let { return it }

            if (name == "write_file") {
                return confirmThenWrite(args)
            }

            // text op=batch_replace 走 CommonTools 的 glob 批量写，绕过上面的写确认。
            // 这里先预览命中文件，弹窗确认后才真正执行。
            if (name == "text" && args.str("op") == "batch_replace" &&
                DesktopSettingsHolder.current.requireConfirmWrite
            ) {
                val preview = CommonTools.previewBatchReplace(args, host)
                if (preview != null) {
                    val list = preview.matchedFiles.take(12).joinToString("\n") { "· $it" }
                    val more = if (preview.matchedFiles.size > 12)
                        "\n… 等共 ${preview.matchedFiles.size} 个文件" else ""
                    val msg = "AI 请求批量替换 ${preview.matchedFiles.size} 个文件，共 ${preview.totalMatches} 处：\n$list$more\n\n" +
                        (if (preview.sample.isNotBlank()) "替换预览：\n${preview.sample}\n\n" else "") +
                        "文件会被直接修改（不经回收站），是否允许？"
                    if (!DesktopConfirmation.request("批量替换确认", msg)) {
                        return ToolResult.fail("User rejected the bulk replace; file unchanged")
                    }
                }
            }

            CommonTools.execute(name, args, host)?.let { return it }

            if (name == "workflow") {
                WorkflowTools.execute(name, args) { toolName, toolArgs ->
                    execute(toolName, toolArgs.toString())
                }?.let { return it }
            }

            if (name == "schedule") {
                // 传当前协程上下文的会话 id（schedule 创建 run_agent 时会绑定它）
                ScheduleTools.execute(name, args, currentSessionId())?.let { return it }
            }
            if (name in StartupTools.NAMES) {
                StartupTools.execute(name, args)?.let { return it }
            }
            if (name == "system") {
                SystemIntegrationTools.execute(name, args)?.let { return it }
            }
            if (name == "apps") {
                AppTools.execute(name, args)?.let { return it }
            }
            if (name == "wake") {
                WakeTools.execute(args, currentSessionId())?.let { return it }
            }
            if (name == "rules") {
                RuleTools.execute(args)?.let { return it }
            }
            if (name == "screenshot") {
                ScreenshotTools.execute(name, args)?.let { return it }
            }
            if (name == "memory") {
                MemoryTools.execute(name, args, net.xinkong.furagent.desktop.core.currentGroupId())?.let { return it }
            }
            if (name == "diary") {
                DiaryTools.execute(name, args)?.let { return it }
            }
            if (name == net.xinkong.furagent.shared.media.CloudMediaTools.TOOL_NAME) {
                net.xinkong.furagent.shared.media.CloudMediaTools.execute(
                    name, args, DesktopPaths.dataDir(),
                    File(DesktopPaths.dataDir(), "tts")
                )?.let { return it }
            }
            if (name == "kb" || name == "kb_search") {
                // 带混合检索：启用向量检索时先按 query 预热，再走统一分发。
                net.xinkong.furagent.shared.knowledge.KnowledgeTools.executeWithHybrid(
                    name, args, DesktopPaths.dataDir(),
                    net.xinkong.furagent.shared.knowledge.EmbeddingConfigStore
                        .load(DesktopPaths.dataDir()),
                    groupId = net.xinkong.furagent.desktop.core.currentGroupId()
                )?.let { return it }
            }
            if (name == "sync") {
                net.xinkong.furagent.desktop.bridge.DesktopSyncTools.execute(args)?.let { return it }
            }
            if (name == "config_sync") {
                net.xinkong.furagent.shared.config.ConfigTools.execute(
                    name, args,
                    net.xinkong.furagent.shared.config.ConfigBundle.Paths(
                        root = DesktopPaths.rootDir(),
                        mcpFile = File(DesktopPaths.configDir(), "mcp.json"),
                        scriptsDir = DesktopPaths.scriptsDir(),
                        dataDir = DesktopPaths.dataDir()
                    ),
                    "desktop"
                )?.let { return it }
            }
            if (name == "mcp_manage") {
                McpManageTools.execute(name, args)?.let { return it }
            }
            if (name == net.xinkong.furagent.shared.util.SettingsContract.TOOL_NAME) {
                SettingsTools.execute(name, args)?.let { return it }
            }
            if (name == "python") {
                PythonTools.execute(name, args)?.let { return it }
            }
            if (name == "scrcpy") {
                ScrcpyTools.execute(name, args)?.let { return it }
            }
            if (name == "web") {
                WebTools.execute(name, args)?.let { return it }
            }
            if (name == "ui") {
                ScreenTools.execute(name, args)?.let { return it }
            }
            if (name == "env") {
                EnvTools.execute(name, args)?.let { return it }
            }
            if (name == "browser") {
                BrowserTools.execute(name, args)?.let { return it }
            }
            if (name == "code_edit") {
                return confirmThenEdit(args)
            }
            if (name == "pytool" || SkillTools.isDynamicTool(name)) {
                SkillTools.execute(name, args)?.let { return it }
            }
            if (name == "document") {
                DocumentTools.execute(name, args, host)?.let { return it }
            }
            if (name == "generate_image") {
                ImageGenTools.execute(name, args, host)?.let { return it }
            }
            if (name == "download_file") {
                DownloadTools.execute(name, args, host)?.let { return it }
            }

            when (name) {
                "delete_file" -> deleteFile(args)
                "file_op" -> fileOp(args)
                "execute_command" -> executeCommand(args)
                "open_url" -> openUrl(args)
                "view_image" -> viewImage(args)
                else -> ToolResult.fail("未知工具：$name")
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            DesktopLogger.error(
                "DesktopTools",
                "doExecute 异常：${e.describe}"
            )
            ToolResult.fail("执行异常：${e.describe}")
        }
    }

    // write_file 确认

    private suspend fun confirmThenWrite(args: JSONObject): ToolResult {
        val settings = DesktopSettingsHolder.current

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
                    ?: return ToolResult.fail("无法解析路径：$p")
                paths.add(resolved)
            }
            if (paths.isEmpty()) return ToolResult.fail("files 数组为空或都缺少 path")

            if (settings.requireConfirmWrite) {
                val list = paths.joinToString("\n") { "· $it" }
                val approved = DesktopConfirmation.request(
                    "批量写入文件确认",
                    "AI 请求写入 ${paths.size} 个文件：\n$list\n\n是否允许？",
                    rememberKey = "write_file"
                )
                if (!approved) return ToolResult.fail("User rejected the write; file unchanged")
            }

            val oldMap = LinkedHashMap<String, ByteArray?>()
            if (settings.fileBackupEnabled) {
                paths.forEach { resolved ->
                    val f = File(resolved)
                    oldMap[resolved] = try {
                        if (f.exists()) f.readBytes() else null
                    } catch (_: Exception) { null }
                }
            }

            val result = CommonTools.execute("write_file", args, host)
                ?: ToolResult.fail("通用工具未处理")

            if (settings.fileBackupEnabled && result.success) {
                BackupHelper.backupDirFor(host.trashDir())?.let { dir ->
                    oldMap.forEach { (resolved, oldBytes) ->
                        val newBytes = try {
                            val f = File(resolved)
                            if (f.exists()) f.readBytes() else null
                        } catch (_: Exception) { null }
                        HistoryStore.recordEdit(
                            dir, resolved, "write", oldBytes, newBytes, "write_file",
                            sessionId = currentSessionId()
                        )
                    }
                }
            }
            return result
        }

        // 单文件：原逻辑
        val pathStr = args.str("path")
        if (pathStr.isBlank()) return ToolResult.fail("未提供 path")
        val resolved = host.resolvePath(pathStr)
            ?: return ToolResult.fail("无法解析路径：$pathStr")

        val mode = args.optString("mode", "text")
        val content = args.str("content")
        val data = args.str("data")
        val append = args.optBoolean("append", false)

        if (settings.requireConfirmWrite) {
            val preview = when (mode) {
                "base64" -> "（base64 数据 ${data.length} 字符）"
                else -> if (content.length > 200) content.take(200) + "..." else content
            }
            val op = if (append) "追加" else "写入"
            val approved = DesktopConfirmation.request(
                "写入文件确认",
                "AI 请求$op：\n$resolved\n\n内容预览：\n$preview\n\n是否允许？",
                rememberKey = "write_file"
            )
            if (!approved) return ToolResult.fail("User rejected the write; file unchanged")
        }

        // 内置 git 改前内容先读进内存，写入后与改后内容做行级 diff 存进历史。
        // 备份失败不阻断写入。
        val target = File(resolved)
        val oldBytes = try {
            if (target.exists()) target.readBytes() else null
        } catch (_: Exception) { null }

        val result = CommonTools.execute("write_file", args, host)
            ?: ToolResult.fail("通用工具未处理")

        if (settings.fileBackupEnabled && result.success) {
            BackupHelper.backupDirFor(host.trashDir())?.let { dir ->
                val newBytes = try {
                    if (target.exists()) target.readBytes() else null
                } catch (_: Exception) { null }
                HistoryStore.recordEdit(
                    dir, resolved, if (append) "append" else "write",
                    oldBytes, newBytes, "write_file",
                    sessionId = currentSessionId()
                )
            }
        }
        return result
    }

    // code_edit 确认 + 备份

    /**
     * code_edit 走与 write 同级的确认流（此前直通执行，等于绕过了
     * 「写入前确认」的防护）：列出本次涉及的文件让用户确认，确认后
     * 逐个把已存在文件的当前内容备份，再交回 CodeEditTools 执行。
     */
    private suspend fun confirmThenEdit(args: JSONObject): ToolResult {
        // 兼容单文件模式：没传 files 时，从顶层 path/file 构造一份临时 files 供确认/备份用。
        // CodeEditTools.doEdit 仍收原始 args，由它自己的 normalizeTopLevelSingleFile 处理。
        val files = args.optJSONArray("files") ?: run {
            val single = args.str("path").ifBlank { args.str("file") }.trim()
            if (single.isEmpty()) null
            else org.json.JSONArray().put(org.json.JSONObject().apply { put("path", single) })
        }
        val paths = mutableListOf<String>()
        if (files != null) {
            for (i in 0 until files.length()) {
                files.optJSONObject(i)?.optString("path", "")?.takeIf { it.isNotBlank() }
                    ?.let { paths.add(it) }
            }
        }
        if (paths.isEmpty()) return ToolResult.fail("code_edit 未提供 files")

        val settings = DesktopSettingsHolder.current
        if (settings.requireConfirmWrite) {
            val list = paths.joinToString("\n") { "· $it" }
            val approved = DesktopConfirmation.request(
                "编辑文件确认",
                "AI 请求编辑 ${paths.size} 个文件：\n$list\n\n是否允许？",
                rememberKey = "write_file"
            )
            if (!approved) return ToolResult.fail("User rejected the edit; file unchanged")
        }

        // 内置 git 执行前把旧内容读进内存（执行后原内容就没了），
        // 执行成功后与改后内容做行级 diff，写入修改历史。
        val oldMap = LinkedHashMap<String, ByteArray?>()
        if (settings.fileBackupEnabled) {
            paths.forEach { p ->
                val resolved = host.resolvePath(p) ?: return@forEach
                val f = File(resolved)
                oldMap[resolved] = try {
                    if (f.exists()) f.readBytes() else null
                } catch (_: Exception) { null }
            }
        }

        val result = CodeEditTools.execute("code_edit", args)
            ?: ToolResult.fail("code_edit 工具未处理")

        if (settings.fileBackupEnabled && result.success) {
            BackupHelper.backupDirFor(host.trashDir())?.let { dir ->
                oldMap.forEach { (resolved, old) ->
                    val newBytes = try {
                        val f = File(resolved)
                        if (f.exists()) f.readBytes() else null
                    } catch (_: Exception) { null }
                    HistoryStore.recordEdit(
                        dir, resolved, "code_edit", old, newBytes, "code_edit",
                        sessionId = currentSessionId()
                    )
                }
            }
        }
        return result
    }

    // 私有工具实现

    /**
     * file_op：复用共享 FileOpsCore 的纯逻辑，确认/回收站/备份走桌面现有机制。
     * delete 直接委托给已有的批量删除（回收站 + 安全校验），不重复实现。
     */
    private suspend fun fileOp(args: JSONObject): ToolResult {
        val op = args.str("op").lowercase()
        if (op == "delete") return deleteFile(args)

        val settings = DesktopSettingsHolder.current
        val confirm: suspend (String) -> Boolean = { msg ->
            !settings.requireConfirmWrite ||
                DesktopConfirmation.request("文件操作确认", msg, rememberKey = "write_file")
        }
        val trash: suspend (String) -> String? = { p ->
            val r = host.moveToTrash(p)
            if (r.ok) null else r.message
        }
        fun resolveArg(key: String): String? {
            val raw = args.optString(key, "").trim()
            if (raw.isBlank()) return null
            return host.resolvePath(raw)
        }

        // edit 前先快照旧字节，成功后写历史（与 confirmThenWrite 同一套备份语义）
        var backupPath: String? = null
        var oldBytes: ByteArray? = null
        if (op == "edit") {
            backupPath = resolveArg("path")
            if (backupPath != null) {
                oldBytes = try { File(backupPath).readBytes() } catch (_: Exception) { null }
            }
        }

        val out = when (op) {
            "create" -> {
                val p = resolveArg("path") ?: return ToolResult.fail("未提供 path")
                FileOpsCore.create(p, args.str("content"), confirm)
            }
            "edit" -> {
                val p = backupPath ?: return ToolResult.fail("未提供 path")
                FileOpsCore.edit(p, args.str("content"), confirm)
            }
            "rename" -> {
                val oldP = resolveArg("old_path") ?: return ToolResult.fail("未提供 old_path")
                val newP = resolveArg("new_path") ?: return ToolResult.fail("未提供 new_path")
                FileOpsCore.rename(oldP, newP, confirm, trash, args.optBoolean("overwrite", false))
            }
            "copy" -> {
                val src = resolveArg("source") ?: return ToolResult.fail("未提供 source")
                val dst = resolveArg("dest") ?: return ToolResult.fail("未提供 dest")
                val overwrite = args.optBoolean("overwrite", false)
                if (overwrite && File(dst).exists()) {
                    backupPath = dst
                    oldBytes = try { File(dst).readBytes() } catch (_: Exception) { null }
                }
                FileOpsCore.copy(src, dst, confirm, overwrite)
            }
            else -> "${net.xinkong.furagent.shared.util.ProtocolText.FAILED}op 只能是 create / delete / rename / copy / edit"
        }

        if (net.xinkong.furagent.shared.util.isToolFailure(out) ||
            net.xinkong.furagent.shared.util.isUserRejected(out)) {
            return ToolResult.fail(out)
        }

        // 记录备份：edit 记目标文件，copy 覆盖时记目标文件
        if (settings.fileBackupEnabled && oldBytes != null && backupPath != null) {
            BackupHelper.backupDirFor(host.trashDir())?.let { dir ->
                val newBytes = try { File(backupPath).readBytes() } catch (_: Exception) { null }
                HistoryStore.recordEdit(
                    dir, backupPath, "file_op", oldBytes, newBytes, "file_op",
                    sessionId = currentSessionId()
                )
            }
        }
        return ToolResult.ok(out)
    }

    private suspend fun deleteFile(args: JSONObject): ToolResult {
        val resolved = BatchTargets.resolve(args) { raw -> host.resolvePath(raw) }
        if (!resolved.ok) return ToolResult.fail(resolved.error ?: "路径解析失败")
        val targets = resolved.targets

        val preview = if (targets.size <= 12) targets.joinToString("\n") else
            targets.take(12).joinToString("\n") + "\n… 等共 ${targets.size} 项"
        val settings = DesktopSettingsHolder.current
        if (settings.requireConfirmDelete) {
            val approved = DesktopConfirmation.request(
                "批量删除确认",
                "AI 请求删除 ${targets.size} 个目标：\n$preview\n\n都会移入回收站（可恢复），是否允许？"
            )
            if (!approved) return ToolResult.fail("User rejected the deletion; file unchanged")
        }

        // 逐条移入回收站，互不干扰：一条失败不影响其它。
        var okCount = 0
        var failCount = 0
        val details = StringBuilder()
        for (path in targets) {
            val file = File(path)
            if (!file.exists()) {
                failCount++
                details.append("✗ $path（不存在）\n")
                continue
            }
            val r = host.moveToTrash(file.absolutePath)
            if (r.ok) {
                okCount++
                details.append("✓ $path\n")
            } else {
                failCount++
                details.append("✗ $path（${r.message}）\n")
            }
        }
        val header = "批量删除完成：成功 $okCount，失败 $failCount\n\n"
        // 全败不能报成功（结构化 success 与文案矛盾，上层会误判删除完成）。
        return if (okCount == 0 && failCount > 0) ToolResult.fail(header + details.toString().trim())
        else ToolResult.ok(header + details.toString().trim())
    }

    /**
     * 检测命令里是否包含删除/破坏性操作。
     *
     * 为什么 AI 可以通过 execute_command 跑 `del` / `rm` / `Remove-Item`
     * 绕过 delete_file 的回收站机制，直接真删。这里做一道拦截。
     *
     * 返回 null 表示安全；非 null 是拒绝文案。
     */
    private val DESTRUCTIVE_CMD_PATTERNS = listOf(
        // 前置字符类含引号 " '：cmd /c "del ..." / powershell "Remove-Item ..." 此前会绕过拦截。
        Regex("""(^|[\s&|;("'`])(del|erase)(\s|$)"""),
        Regex("""(^|[\s&|;("'`])(rm|rmdir|rd)(\s|$)"""),
        Regex("""(^|[\s&|;("'`])remove-item(\s|$)"""),
        Regex("""(^|[\s&|;("'`])ri(\s|$)"""),
        Regex("""shutil\.rmtree"""),
        Regex("""os\.remove"""),
        Regex("""os\.unlink"""),
        Regex("""os\.rmdir"""),
        Regex("""pathlib.*\.unlink"""),
        Regex("""files\.delete"""),
        Regex("""delete-recursively"""),
        // git 删除/回退同样是绕过回收站的不可恢复操作。
        Regex("""(^|[\s&|;("'`])git\s+clean\b"""),
        Regex("""(^|[\s&|;("'`])git\s+reset\s+--hard\b""")
    )

    private fun detectDestructiveCommand(command: String): String? {
        val c = command.lowercase()
        val hit = DESTRUCTIVE_CMD_PATTERNS.firstOrNull { it.containsMatchIn(c) } ?: return null
        return "已拦截：命令包含删除操作（${hit.pattern}）。\n" +
                "AI 不得直接删除文件。如需删除，请改用 delete_file 工具，" +
                "文件会被移入回收站，由用户决定何时清空。"
    }

    private suspend fun executeCommand(args: JSONObject): ToolResult {
        val command = args.str("command")
        if (command.isBlank()) return ToolResult.fail("未提供 command")
        val timeout = args.intIn("timeout", 30, 1, 300)
        val grepFilter = args.str("grep_filter")
        // 非法正则要给出明确错误，否则会被 doExecute 的兜底 catch 变成
        // "执行异常：PatternSyntaxException..."，用户/AI 不好定位。
        val filterRegex = if (grepFilter.isNotBlank()) {
            try {
                Regex(grepFilter, RegexOption.IGNORE_CASE)
            } catch (e: Exception) {
                return ToolResult.fail("grep_filter 正则非法：${e.message}")
            }
        } else null

        detectDestructiveCommand(command)?.let { return ToolResult.fail(it) }

        val settings = DesktopSettingsHolder.current
        if (settings.requireConfirmShell) {
            val preview = if (command.length > 300) command.take(300) + "..." else command
            val approved = DesktopConfirmation.request(
                "执行命令确认",
                "AI 请求执行以下命令：\n\n$preview\n\n是否允许？"
            )
            if (!approved) return ToolResult.fail("User rejected the command execution")
        }

        return withContext(Dispatchers.IO) {
            val taskId = TaskRuntime.currentId()
                ?: return@withContext ToolResult.fail("任务状态丢失")

            val isWindows = DesktopPlatform.isWindows
            val shell = if (isWindows) arrayOf("cmd.exe", "/c", "chcp 65001 >nul && $command")
            else arrayOf("sh", "-c", command)
            val cwdStr = args.str("cwd")
            val cwd = if (cwdStr.isBlank()) null else host.resolvePath(cwdStr)?.let { File(it) }

            var process: Process? = null
            // pb.start() 之前 registerCancel 已经挂上了，但此时 process == null，取消是 no-op。
            // 用户在 start 之前点击停止时，用这个标志在 start 完成后立即 destroy 进程。
            val cancelledBeforeStart = java.util.concurrent.atomic.AtomicBoolean(false)

            TaskRuntime.registerCancel(taskId) {
                cancelledBeforeStart.set(true)
                val p = process
                if (p != null) {
                    try {
                        val descendants = p.toHandle().descendants().toList()
                        descendants.forEach { h ->
                            try { h.destroyForcibly() } catch (_: Exception) { }
                        }
                        p.destroyForcibly()
                    } catch (_: Throwable) { }

                    if (isWindows) {
                        try {
                            val pid = try { p.pid() } catch (_: Throwable) { -1L }
                            if (pid > 0) {
                                ProcessBuilder("taskkill", "/F", "/T", "/PID", pid.toString())
                                    .redirectErrorStream(true)
                                    .start()
                            }
                        } catch (_: Throwable) { }
                    }
                }
            }

            try {
                val pb = ProcessBuilder(*shell)
                if (cwd != null && cwd.isDirectory) pb.directory(cwd)
                pb.redirectErrorStream(false)

                val env = pb.environment()
                if (env["LANG"].isNullOrBlank()) env["LANG"] = "zh_CN.UTF-8"
                if (env["LC_ALL"].isNullOrBlank()) env["LC_ALL"] = "zh_CN.UTF-8"

                val p = pb.start()
                process = p

                // 检查"用户在 start 之前取消"的情况
                if (cancelledBeforeStart.get()) {
                    try {
                        p.toHandle().descendants().toList().forEach {
                            try { it.destroyForcibly() } catch (_: Exception) { }
                        }
                        p.destroyForcibly()
                    } catch (_: Throwable) { }
                    TaskRuntime.finishWithCode(taskId, -1, timedOut = false)
                    return@withContext ToolResult.fail("用户已取消命令执行（进程启动前）")
                }

                val stdoutSb = StringBuilder()
                val stderrSb = StringBuilder()

                val stdoutThread = Thread {
                    try {
                        readLinesSmart(p.inputStream) { line ->
                            TaskRuntime.appendOutput(taskId, line)
                            if (filterRegex == null || filterRegex.containsMatchIn(line)) {
                                if (stdoutSb.length < 100_000_000) stdoutSb.append(line).append("\n")
                            }
                        }
                    } catch (e: Exception) {
                        DesktopLogger.warn("DesktopTools", "读命令 stdout 失败：${e.message}")
                    }
                }
                val stderrThread = Thread {
                    try {
                        readLinesSmart(p.errorStream) { line ->
                            TaskRuntime.appendOutput(taskId, "[err] $line")
                            if (filterRegex == null || filterRegex.containsMatchIn(line)) {
                                if (stderrSb.length < 100_000_000) stderrSb.append(line).append("\n")
                            }
                        }
                    } catch (e: Exception) {
                        DesktopLogger.warn("DesktopTools", "读命令 stderr 失败：${e.message}")
                    }
                }
                stdoutThread.start()
                stderrThread.start()

                val finished = p.waitFor(timeout.toLong(), TimeUnit.SECONDS)

                if (!finished) {
                    try {
                        val descendants = p.toHandle().descendants().toList()
                        descendants.forEach { try { it.destroyForcibly() } catch (_: Exception) { } }
                        p.destroyForcibly()
                    } catch (_: Throwable) { }
                    if (isWindows) {
                        try {
                            val pid = try { p.pid() } catch (_: Throwable) { -1L }
                            if (pid > 0) ProcessBuilder("taskkill", "/F", "/T", "/PID", pid.toString())
                                .redirectErrorStream(true).start()
                        } catch (_: Throwable) { }
                    }
                    TaskRuntime.finishWithCode(taskId, -1, timedOut = true)
                    // takeLast 而不是 take：命令跑了很久才超时，前面 3000 字符
                    // 通常是启动日志（BUILD STARTING... 之类），真正的错误在末尾。
                    // 超时错误常在 stderr，之前只回 stdout，AI 排障时看不到真正原因。
                    val tail = (stdoutSb.toString() + if (stderrSb.isNotBlank()) "\n[stderr]\n" + stderrSb else "")
                    val tailText = if (tail.length > 3000) tail.takeLast(3000) else tail
                    return@withContext ToolResult.fail(
                        "命令执行超时（${timeout}秒），已强制终止\n\n" +
                                "已收到的输出（stdout + stderr，末尾 3000 字符）：\n" + tailText
                    )
                }

                try { stdoutThread.join(500) } catch (_: Exception) { }
                try { stderrThread.join(500) } catch (_: Exception) { }

                val exitCode = p.exitValue()

                val wasCancelled = TaskRuntime.tasks.value
                    .firstOrNull { it.id == taskId }?.cancelled == true

                if (!wasCancelled) {
                    TaskRuntime.finishWithCode(taskId, exitCode, timedOut = false)
                }

                val compressedStdout = OutputCompressor.compress(stdoutSb.toString())
                val compressedStderr = OutputCompressor.compress(stderrSb.toString())

                val fullSb = StringBuilder()
                fullSb.append("退出码：$exitCode\n")
                if (compressedStdout.isNotEmpty()) {
                    fullSb.append("stdout：\n").append(compressedStdout)
                }
                if (compressedStderr.isNotEmpty()) {
                    fullSb.append("\nstderr：\n").append(compressedStderr)
                }
                if (compressedStdout.isEmpty() && compressedStderr.isEmpty()) fullSb.append("(无输出或已被过滤)")

                if (wasCancelled) {
                    ToolResult.fail("用户已取消命令执行\n\n已收到的输出：\n" + fullSb.toString().take(2000))
                } else {
                    ToolResult(exitCode == 0, fullSb.toString())
                }
            } catch (e: Exception) {
                DesktopLogger.error("DesktopTools", "executeCommand 异常：${e.describe}")
                TaskRuntime.finishWithCode(taskId, -1, timedOut = false)
                ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}执行失败：${e.message}")
            }
        }
    }

    private suspend fun openUrl(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val url = args.str("url")
        if (url.isBlank()) return@withContext ToolResult.fail("未提供 url")
        val normalized = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        // 打开 URL 只需调用系统默认浏览器，Java 标准库 Desktop.browse 即可，
        // 跨平台且零 JNA 依赖。ShellExecuteEx 的动词/参数/hProcess 在此场景都用不上。
        return@withContext try {
            val desktop = java.awt.Desktop.getDesktop()
            desktop.browse(java.net.URI(normalized))
            ToolResult.ok("已在浏览器打开：$normalized")
        } catch (e: java.io.IOException) {
            DesktopLogger.warn("DesktopTools", "打开 URL 失败：$normalized - ${e.message}")
            ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}打开失败：${e.message}")
        } catch (e: Exception) {
            DesktopLogger.warn("DesktopTools", "打开 URL 失败：$normalized - ${e.message}")
            ToolResult.fail("${net.xinkong.furagent.shared.util.ProtocolText.FAILED}打开失败：${e.message}")
        }
    }

    private suspend fun viewImage(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val pathStr = args.str("path")
        if (pathStr.isBlank()) return@withContext ToolResult.fail("未提供 path")
        val resolved = host.resolvePath(pathStr)
            ?: return@withContext ToolResult.fail("无法解析路径：$pathStr")
        val file = File(resolved)
        if (!file.exists()) return@withContext ToolResult.fail("图片不存在：$resolved")
        if (!file.isFile) return@withContext ToolResult.fail("不是文件")
        val ext = file.extension.lowercase()
        if (ext !in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")) {
            return@withContext ToolResult.fail("不支持的图片格式 .$ext（支持 jpg/png/gif/webp/bmp）")
        }
        if (file.length() > MAX_IMAGE_BYTES) {
            return@withContext ToolResult.fail(
                "图片过大（${host.formatSize(file.length())}），上限 ${host.formatSize(MAX_IMAGE_BYTES)}。" +
                        "请先压缩或裁剪后再试。"
            )
        }
        net.xinkong.furagent.desktop.core.PendingImages.push(resolved)
        ToolResult.ok("已加载图片：$resolved（${host.formatSize(file.length())}）。图片已附加到下一轮对话，AI 能看到。")
    }

    // Windows 命令输出智能解码

    private fun readLinesSmart(input: java.io.InputStream, onLine: (String) -> Unit) {
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            var start = 0
            for (i in 0 until n) {
                if (chunk[i] == '\n'.code.toByte()) {
                    buf.write(chunk, start, i - start)
                    var bytes = buf.toByteArray()
                    if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                        bytes = bytes.copyOfRange(0, bytes.size - 1)
                    }
                    onLine(decodeSmart(bytes))
                    buf.reset()
                    start = i + 1
                }
            }
            if (start < n) {
                buf.write(chunk, start, n - start)
            }
            if (buf.size() > 10_000_000) {
                var bytes = buf.toByteArray()
                if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes = bytes.copyOfRange(0, bytes.size - 1)
                }
                onLine(decodeSmart(bytes))
                buf.reset()
            }
        }
        if (buf.size() > 0) {
            var bytes = buf.toByteArray()
            if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                bytes = bytes.copyOfRange(0, bytes.size - 1)
            }
            onLine(decodeSmart(bytes))
        }
    }

    private fun decodeSmart(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return if (isValidUtf8(bytes)) {
            String(bytes, Charsets.UTF_8)
        } else {
            try {
                String(bytes, java.nio.charset.Charset.forName("GBK"))
            } catch (_: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            when {
                b < 0x80 -> i++
                b in 0xC2..0xDF -> {
                    if (i + 1 >= bytes.size) return false
                    if ((bytes[i + 1].toInt() and 0xFF) !in 0x80..0xBF) return false
                    i += 2
                }
                b in 0xE0..0xEF -> {
                    if (i + 2 >= bytes.size) return false
                    if ((bytes[i + 1].toInt() and 0xFF) !in 0x80..0xBF) return false
                    if ((bytes[i + 2].toInt() and 0xFF) !in 0x80..0xBF) return false
                    i += 3
                }
                b in 0xF0..0xF4 -> {
                    if (i + 3 >= bytes.size) return false
                    if ((bytes[i + 1].toInt() and 0xFF) !in 0x80..0xBF) return false
                    if ((bytes[i + 2].toInt() and 0xFF) !in 0x80..0xBF) return false
                    if ((bytes[i + 3].toInt() and 0xFF) !in 0x80..0xBF) return false
                    i += 4
                }
                else -> return false
            }
        }
        return true
    }
}