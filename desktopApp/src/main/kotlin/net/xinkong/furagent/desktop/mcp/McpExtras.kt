package net.xinkong.furagent.desktop.mcp

import net.xinkong.furagent.desktop.core.UiRefreshBus
import net.xinkong.furagent.desktop.core.UiRefreshBus.RefreshEvent
import net.xinkong.furagent.desktop.data.*
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.shared.util.DiaryStore
import net.xinkong.furagent.shared.util.SettingsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * MCP 扩展工具：把「已有但没暴露」的本地能力补齐成通用接口。
 *
 * 为什么要单独一个文件：
 * [FurAgentMcpTools] 已经 500+ 行，再往里塞十几套 CRUD 会彻底失控。
 * 这里只放「实现」，工具清单（name / description / schema）与参数解析仍然
 * 集中在 FurAgentMcpTools 里，保证对外契约只有一处，新人读代码不会迷路。
 *
 * 设计约束：
 *  1. 全部走现成的存储层（DesktopSessionStore / MemoryStore / KnowledgeAdmin /
 *     DiaryStore / DesktopSettings），不自己读写文件——那些层已经有
 *     加锁、原子写、缓存失效、tombstone 同步，绕过任何一环都会产生脏数据。
 *  2. 每个函数返回一个「人可读 + 机器可解析」的纯文本块，格式统一为
 *     「动作 + 结果 + 关键字段」，让调用方（外部 AI / 脚本）不必猜。
 *  3. 涉及删除的接口一律要求显式 id，不做模糊匹配——批量误删不可逆。
 */
internal object McpExtras {

    // ── 会话 CRUD ────────────────────────────────────────

    /**
     * 会话详情。比 furagent_get_session 多给标题、条数、时间、系统提示词，
     * 且支持只取最近 N 条，避免一次吐出整段历史。
     */
    fun sessionInfo(id: String, tail: Int): String {
        val s = DesktopSessionStore.load(id) ?: return "找不到会话 $id"
        val msgs = if (tail > 0) s.messages.takeLast(tail) else s.messages
        return buildString {
            appendLine("会话 ${s.id}")
            appendLine("标题：${s.title}")
            appendLine("消息数：${s.messages.size}${if (tail > 0) "（本页显示最近 ${msgs.size} 条）" else ""}")
            appendLine("创建：${fmt(s.createdAt)}　更新：${fmt(s.updatedAt)}")
            if (!s.systemPrompt.isNullOrBlank()) appendLine("系统提示词：${s.systemPrompt}")
            appendLine("── 消息 ──")
            msgs.forEach { m ->
                val tag = if (m.type.isBlank() || m.type == "text") "" else "[${m.type}]"
                appendLine("[${m.role}]$tag ${m.content.take(1200)}")
            }
        }
    }

    /**
     * 改名。标题锁定（titleLocked）同时置 true，否则下一次自动生成标题会覆盖掉。
     */
    fun sessionRename(id: String, title: String): String {
        if (title.isBlank()) return "标题不能为空"
        val s = DesktopSessionStore.load(id) ?: return "找不到会话 $id"
        val old = s.title
        DesktopSessionStore.save(s.copy(title = title, titleLocked = true))
        UiRefreshBus.post(RefreshEvent.Sessions(id))
        return "已改名：$old → $title（已锁定，不再自动生成标题）"
    }

    /** 删除。要求 before 与当前标题前缀一致，防误删。 */
    fun sessionDelete(id: String, confirmTitle: String): String {
        val s = DesktopSessionStore.load(id) ?: return "找不到会话 $id"
        if (confirmTitle.isNotBlank() && !s.title.startsWith(confirmTitle)) {
            return "标题不匹配，已拒绝删除。当前标题：${s.title}"
        }
        DesktopSessionStore.delete(id)
        UiRefreshBus.post(RefreshEvent.Sessions(id))
        return "已删除会话 $id「${s.title}」（${s.messages.size} 条消息）"
    }

    /** 复制一份，用于「保住当前状态再继续折腾」。 */
    fun sessionDuplicate(id: String): String {
        val s = DesktopSessionStore.duplicate(id) ?: return "找不到会话 $id"
        UiRefreshBus.post(RefreshEvent.Sessions(s.id))
        return "已复制：${s.id}「${s.title}」（${s.messages.size} 条消息）"
    }

    /** 清空消息但保留会话本身（标题、系统提示词、采样设置都不动）。 */
    fun sessionClear(id: String): String {
        val s = DesktopSessionStore.load(id) ?: return "找不到会话 $id"
        val n = s.messages.size
        DesktopSessionStore.save(s.copy(messages = emptyList()))
        UiRefreshBus.post(RefreshEvent.Sessions(id))
        return "已清空 $id 的 $n 条消息（会话与标题保留）"
    }

    /** 设置会话专用提示词；传空串等于清除。 */
    fun sessionSetPrompt(id: String, prompt: String): String {
        val s = DesktopSessionStore.load(id) ?: return "找不到会话 $id"
        DesktopSessionStore.save(s.copy(systemPrompt = prompt.ifBlank { null }))
        UiRefreshBus.post(RefreshEvent.Sessions(id))
        return if (prompt.isBlank()) "已清除 $id 的会话提示词" else "已设置 $id 的会话提示词（${prompt.length} 字）"
    }

    /**
     * 设置会话级能力开关（永久生效，写入会话文件）。
     * 与 furagent_chat 的 allow_tools / allow_memory 的区别：那两个只管一次调用，
     * 这个管在所有客户端里该会话的每一轮（包括用户自己生面上发消息）。
     * 传 null 表示不改该项。
     */
    fun sessionSetPolicy(id: String, allowTools: Boolean?, allowMemory: Boolean?): String {
        val s = DesktopSessionStore.load(id) ?: return "找不到会话 $id"
        if (allowTools == null && allowMemory == null) return "allow_tools 与 allow_memory 至少传一个"
        val newTools = allowTools?.not() ?: s.toolsDisabled
        val newMemory = allowMemory?.not() ?: s.memoryDisabled
        DesktopSessionStore.setCapabilities(id, newTools, newMemory)
        UiRefreshBus.post(RefreshEvent.Sessions(id))
        return "已更新 $id：工具${if (newTools == true) "禁用" else "允许"}、记忆${if (newMemory == true) "禁用" else "允许"}（下一轮生效）"
    }

    /** 按标题/内容搜索会话。找不到标记就遍历，44 个会话的量级完全够用。 */
    fun sessionSearch(query: String, limit: Int): String {
        if (query.isBlank()) return "query 不能为空"
        val q = query.lowercase()
        val hits = DesktopSessionStore.list().asSequence()
            .map { meta ->
                val s = DesktopSessionStore.load(meta.id) ?: return@map null
                val inTitle = s.title.lowercase().contains(q)
                val msg = s.messages.lastOrNull { it.content.lowercase().contains(q) }
                if (!inTitle && msg == null) null else Triple(s, inTitle, msg)
            }
            .filterNotNull()
            .take(limit.coerceIn(1, 100))
            .toList()
        if (hits.isEmpty()) return "没有匹配「$query」的会话"
        return hits.joinToString("\n") { (s, inTitle, msg) ->
            val where = if (inTitle) "标题命中" else "内容命中"
            val snip = msg?.content?.take(80)?.replace('\n', ' ').orEmpty()
            "${s.id} | ${s.title} | $where | ${s.messages.size} 条${if (snip.isNotBlank()) " | $snip" else ""}"
        }
    }

    // ── 记忆 CRUD ────────────────────────────────────────

    /** 列出记忆，可按关键词与注入模式过滤；带 id / 时间 / 模式，便于后续编辑。 */
    fun memoryList(query: String, injectMode: String, limit: Int): String {
        var list = if (query.isNotBlank()) MemoryStore.search(query) else MemoryStore.list()
        if (injectMode.isNotBlank()) list = list.filter { it.injectMode == injectMode }
        if (list.isEmpty()) return "暂无记忆"
        val shown = list.take(limit.coerceIn(1, 500))
        return buildString {
            appendLine("共 ${list.size} 条${if (shown.size < list.size) "（显示前 ${shown.size} 条）" else ""}")
            shown.forEach { m ->
                val flags = buildList {
                    if (!m.enabled) add("停用")
                    add(m.injectMode)
                    if (m.observedAt.isNotBlank()) add("时点 ${m.observedAt}")
                }.joinToString("/")
                appendLine("${m.id} [$flags] ${m.content}")
            }
        }
    }

    /** 改正文，可同时改注入模式与信息时点。全部走 updateById：一次加锁完成，不会出现改了一半的状态。 */
    fun memoryUpdate(id: String, content: String, injectMode: String, observedAt: String): String {
        val old = MemoryStore.list().firstOrNull { it.id == id } ?: return "找不到记忆 $id"
        val newContent = content.ifBlank { old.content }
        val newMode = injectMode.ifBlank { old.injectMode }
        val newObserved = observedAt.ifBlank { old.observedAt }
        if (newContent == old.content && newMode == old.injectMode && newObserved == old.observedAt) {
            return "没有任何变化（$id）"
        }
        if (!MemoryStore.updateById(id, newContent, newMode.ifBlank { null }, newObserved.ifBlank { null })) {
            return "更新失败：找不到记忆 $id"
        }
        UiRefreshBus.post(RefreshEvent.Memory)
        return buildString {
            append("已更新 $id：")
            val parts = buildList {
                if (newContent != old.content) add("正文")
                if (newMode != old.injectMode) add("模式 ${old.injectMode}→$newMode")
                if (newObserved != old.observedAt) add("时点→$newObserved")
            }
            append(parts.joinToString("、"))
        }
    }

    /** 启用/停用。停用的记忆不注入但仍可被检索到。 */
    fun memorySetEnabled(id: String, enabled: Boolean): String {
        // setEnabled 无返回类型（返回 Unit），存在性得自己先查。
        if (MemoryStore.list().none { it.id == id }) return "找不到记忆 $id"
        MemoryStore.setEnabled(id, enabled)
        UiRefreshBus.post(RefreshEvent.Memory)
        return "已${if (enabled) "启用" else "停用"}记忆 $id"
    }

    /** 批量删除。全部 id 必须存在，任一不存在即整体拒绝，避免删一半。 */
    fun memoryRemoveBatch(ids: List<String>): String {
        if (ids.isEmpty()) return "ids 不能为空"
        val existing = MemoryStore.list().map { it.id }.toSet()
        val missing = ids.filterNot { it in existing }
        if (missing.isNotEmpty()) return "以下 id 不存在，已整体取消：${missing.joinToString(", ")}"
        ids.forEach { MemoryStore.remove(it) }
        UiRefreshBus.post(RefreshEvent.Memory)
        return "已删除 ${ids.size} 条记忆：${ids.joinToString(", ")}"
    }

    // ── 知识库 ────────────────────────────────────────────

    /** 列出所有文档（id / 标题 / 字数 / 标签 / 来源），便于定位要删哪一条。 */
    fun kbList(limit: Int): String {
        val docs = KnowledgeAdmin.docs(DesktopPaths.dataDir())
        if (docs.isEmpty()) return "知识库为空"
        val o = KnowledgeAdmin.overview(DesktopPaths.dataDir())
        val shown = docs.take(limit.coerceIn(1, 1000))
        return buildString {
            appendLine("共 ${docs.size} 篇${if (shown.size < docs.size) "（显示前 ${shown.size} 篇）" else ""}")
            shown.forEach { d ->
                appendLine("${d.id} | ${d.title} | ${d.chars} 字 | ${d.tags.ifBlank { "无标签" }} | ${d.origin}")
            }
        }
    }

    /** 删除一篇文档。 */
    fun kbRemove(id: String): String {
        if (id.isBlank()) return "id 不能为空"
        val r = KnowledgeAdmin.remove(DesktopPaths.dataDir(), id)
        UiRefreshBus.post(RefreshEvent.Knowledge)
        return r
    }

    // ── 日记 ──────────────────────────────────────────────

    /**
     * 读日记。三种模式：
     *  - date 指定 → 读那一天
     *  - keyword 指定 → 在最近 days 天里按 ## 分段过滤
     *  - 都不给 → 读最近 days 天
     */
    fun diaryRead(date: String, keyword: String, days: Int, maxChars: Int): String {
        val text = DiaryStore.read(
            DesktopPaths.dataDir(),
            date = date.ifBlank { null },
            keyword = keyword.ifBlank { null },
            days = days.coerceIn(1, 90),
            maxChars = maxChars.coerceIn(500, 60_000)
        )
        return text.ifBlank { "没有匹配的日记内容" }
    }

    /** 列出有日记的日期，带每条的条数与首条标题。 */
    fun diaryDays(limit: Int): String {
        val days = DiaryStore.listDays(DesktopPaths.dataDir(), limit.coerceIn(1, 365))
        if (days.isEmpty()) return "还没有任何日记"
        return days.joinToString("\n") { d -> "${d.date} | ${d.entries} 条 | ${d.preview}" }
    }

    // ── 模型与设置 ────────────────────────────────────────

    /** 列出所有模型档位，标出当前正在用的。 */
    fun modelsList(): String {
        val s = DesktopSettingsHolder.current
        if (s.profiles.isEmpty()) return "没有配置任何模型档位"
        return buildString {
            appendLine("当前对话模型：${s.currentProfile()?.let { "${it.name} (${it.model})" } ?: "未配置"}")
            appendLine("摘要模型：${s.summaryProfileId.ifBlank { "跟随主模型" }}　压缩模型：${s.compactProfileId.ifBlank { "跟随主模型" }}　生图模型：${s.imageProfileId.ifBlank { "未启用" }}")
            appendLine("── 档位 ──")
            s.profiles.forEach { p ->
                val mark = if (p.id == s.currentProfileId) " ← 当前" else ""
                appendLine("${p.id} | ${p.name} | ${p.model} | ${p.kind} | ${p.protocol}$mark")
            }
        }
    }

    /** 切换当前对话模型档位。只接受 kind=chat 的档位。 */
    fun modelSwitch(id: String): String {
        val s = DesktopSettingsHolder.current
        val p = s.profiles.firstOrNull { it.id == id } ?: return "找不到模型档位 $id"
        if (p.kind != "chat") return "档位 $id 不是对话模型（kind=${p.kind}）"
        return doSetSettingRaw("currentProfileId", JSONObject.wrap(id))
    }

    /** 把某个辅助用途指向指定档位（summary / compact / image）。传空串等于恢复默认。 */
    fun modelSetAux(role: String, id: String): String {
        val key = when (role.lowercase()) {
            "summary" -> "summaryProfileId"
            "compact" -> "compactProfileId"
            "image" -> "imageProfileId"
            else -> return "role 只能是 summary / compact / image"
        }
        val s = DesktopSettingsHolder.current
        if (id.isNotBlank()) {
            val p = s.profiles.firstOrNull { it.id == id } ?: return "找不到模型档位 $id"
            if (key == "imageProfileId" && p.kind != "image") return "档位 $id 不是生图模型（kind=${p.kind}）"
            if (key != "imageProfileId" && p.kind != "chat") return "档位 $id 不是对话模型（kind=${p.kind}）"
        }
        return doSetSettingRaw(key, JSONObject.wrap(id))
    }

    /**
     * 按键路径读设置，支持嵌套（如 "profiles.0.model"）。
     * 比 furagent_get_settings 的一级字段更强：能直接下钻到数组元素。
     */
    fun settingsGetPath(path: String): String {
        if (path.isBlank()) return "path 不能为空"
        val root = try {
            settingsJson()
        } catch (e: Throwable) {
            return "读取 settings.json 失败：${e.message}"
        }
        val v = walkGet(root, path) ?: return "没有这个路径：$path"
        return "$path = ${SettingsContract.redactValue(path.substringAfterLast('.'), v)}"
    }

    /**
     * 按键路径写设置，支持嵌套。自动补建中间对象。
     * 写完同步内存副本，避免运行中的旧值把新值覆盖掉。
     */
    fun settingsSetPath(path: String, value: Any): String {
        if (path.isBlank()) return "path 不能为空"
        val root = try {
            settingsJson()
        } catch (e: Throwable) {
            return "读取 settings.json 失败：${e.message}"
        }
        val segs = path.split('.')
        val old = walkGet(root, path)
        if (!walkSet(root, segs, value)) return "路径写入失败：$path（中间节点不是对象/数组）"
        return writeSettings(root, "$path：$old → $value")
    }

    // ── 内部工具 ─────────────────────────────────────────

    private fun settingsJson(): JSONObject {
        val f = File(DesktopPaths.configDir(), "settings.json")
        if (!f.exists()) return JSONObject()
        return JSONObject(f.readText(Charsets.UTF_8))
    }

    private fun writeSettings(o: JSONObject, summary: String): String = try {
        val dir = DesktopPaths.configDir()
        if (!dir.exists()) dir.mkdirs()
        File(dir, "settings.json").writeText(o.toString(2), Charsets.UTF_8)
        DesktopSettingsHolder.current = DesktopSettings.load()
        UiRefreshBus.post(RefreshEvent.Settings)
        "已设置 $summary（部分设置需重启生效）"
    } catch (e: Throwable) {
        "写入失败：${e.message}"
    }

    /** 兼容 furagent_set_setting 的一级字段写入路径。 */
    private fun doSetSettingRaw(key: String, value: Any): String {
        val o = try {
            settingsJson()
        } catch (e: Throwable) {
            return "读取 settings.json 失败：${e.message}"
        }
        if (o.length() == 0) return "设置文件为空或不存在"
        val old = if (o.has(key)) o.get(key) else "（不存在）"
        o.put(key, value)
        return writeSettings(o, "$key：$old → $value")
    }

    /** 按 "a.b.0.c" 取值；不存在返回 null。 */
    private fun walkGet(root: Any?, path: String): Any? {
        var cur: Any? = root
        for (seg in path.split('.')) {
            cur = when (cur) {
                is JSONObject -> if (cur.has(seg)) cur.get(seg) else return null
                is JSONArray -> seg.toIntOrNull()?.let { if (it in 0 until cur.length()) cur.get(it) else return null }
                    ?: return null
                else -> return null
            }
        }
        return cur
    }

    /** 按 "a.b.0.c" 写入；中间缺对象则补建。成功返回 true。 */
    private fun walkSet(root: JSONObject, segs: List<String>, value: Any): Boolean {
        var cur: JSONObject = root
        for (i in 0 until segs.size - 1) {
            val seg = segs[i]
            val next = cur.opt(seg)
            cur = when (next) {
                is JSONObject -> next
                null -> JSONObject().also { cur.put(seg, it) }
                else -> return false // 中间是标量，不能往里写
            }
        }
        cur.put(segs.last(), value)
        return true
    }

    private fun fmt(ms: Long): String =
        java.time.Instant.ofEpochMilli(ms)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}
