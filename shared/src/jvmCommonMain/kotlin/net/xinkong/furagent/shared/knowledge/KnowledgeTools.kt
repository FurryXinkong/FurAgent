package net.xinkong.furagent.shared.knowledge

import net.xinkong.furagent.shared.memory.MemoryHub
import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 知识库工具（双端共用）。
 *
 * 分两个工具名，是为了配合分层工具系统：
 *   - kb_search 进 CORE_TOOL_NAMES，每轮常驻：AI 回答「以前怎么做」「项目约定」
 *     这类问题前先检索，而不是凭印象编。
 *   - kb 走 tool_search 按需加载：导入资料、列清单、删资料、看统计。
 *     这些操作低频，不该常驻占 tools 数组。
 *
 * 两者共用同一份 [KnowledgeIndex]，只是 kb_search 固定 op=search。
 */
object KnowledgeTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "kb_search",
            displayName = "知识库检索",
            description = "Unified search across long-term memories, imported materials, and past task execution paths." +
                    "涉及用户过往偏好、项目约定、历史决策、以前做过的事、" +
                    "已导入文档里的内容时，先用它按当前问题检索再回答，不要凭印象猜，" +
                    "也不要只翻最近几条记忆。工作日记是按天流水，需要时用 scope=diary 单独检索。" +
                    "返回每条的来源、标题、原文片段和 id（可用 kb 工具 op=remove 删除）。" +
                    "scope 可选 memory/diary/doc/playbook/all，默认不含日记。",
            paramsSchema = """{"type":"object","properties":{"query":{"type":"string","description":"Question or keywords to search (natural language is fine)"},"top_k":{"type":"integer","description":"Number of results, default 6"},"scope":{"type":"string","enum":["memory","diary","doc","playbook","all"],"description":"Restrict source; default searches memories, docs, and execution paths. Use diary only for day-by-day work logs"}},"required":["query"]}"""
        ),
        ToolDef(
            name = "kb",
            displayName = "知识库管理",
            description = "Import / browse / delete / count knowledge base materials, plus vector search configuration." +
                    "op=search 检索（query）；op=add 导入一段文字（title + content，可选 tags）；" +
                    "op=add_file 导入本地纯文本文件（path，可选 title/tags，上限 2MB，UTF-8）；" +
                    "op=list 列出已导入资料；op=update 按 id 原地修改（title/content/tags，保留 id 以免向量重算）；" +
                    "op=remove 按 id 或 keyword 删除；op=stats 查看索引规模、向量状态与记忆治理体检；" +
                    "op=configure 配置向量检索（enabled / base_url / api_key / model / protocol=openai|ollama）；" +
                    "op=test_embedding 测试 embedding 连通性；op=rebuild_vectors 清空并重建向量索引。" +
                    "长期记忆和工作日记由系统自动纳入索引，不需要也不支持在这里写入。" +
                    "用户说「把这个文档记到知识库」「以后查这个资料」时用 op=add_file / op=add；" +
                    "用户说「语义搜不到」「开了向量检索没效果」时用 op=stats / op=test_embedding 排查。",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["search","add","add_file","update","list","remove","stats","configure","test_embedding","rebuild_vectors"]},"query":{"type":"string"},"title":{"type":"string"},"content":{"type":"string"},"path":{"type":"string"},"tags":{"type":"array","items":{"type":"string"}},"id":{"type":"string"},"keyword":{"type":"string"},"top_k":{"type":"integer"},"scope":{"type":"string"},"enabled":{"type":"boolean"},"base_url":{"type":"string"},"api_key":{"type":"string"},"model":{"type":"string"},"protocol":{"type":"string","enum":["openai","ollama"]}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()


    private fun tagsOf(args: JSONObject): List<String> {
        val arr = args.optJSONArray("tags") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val t = arr.optString(i, "").trim()
            if (t.isNotBlank()) out.add(t)
        }
        return out
    }

    private fun scopesOf(raw: String): Set<String> = when (raw.trim().lowercase()) {
        KnowledgeIndex.SCOPE_MEMORY -> setOf(KnowledgeIndex.SCOPE_MEMORY)
        KnowledgeIndex.SCOPE_DIARY -> setOf(KnowledgeIndex.SCOPE_DIARY)
        KnowledgeIndex.SCOPE_DOC -> setOf(KnowledgeIndex.SCOPE_DOC)
        MemoryHub.SCOPE_PLAYBOOK -> setOf(MemoryHub.SCOPE_PLAYBOOK)
        // 默认检索记忆 / 资料 / 执行路径，不含工作日记。
        // 日记是按天的工作流水，属于选择性检索的数据：查它要显式 scope=diary，
        // 避免回答「记忆里有什么」时把流水账混进来当成记忆。
        else -> setOf(
            KnowledgeIndex.SCOPE_MEMORY,
            KnowledgeIndex.SCOPE_DOC,
            MemoryHub.SCOPE_PLAYBOOK
        )
    }

    private fun scopeLabel(scope: String): String = when (scope) {
        KnowledgeIndex.SCOPE_MEMORY -> "记忆"
        KnowledgeIndex.SCOPE_DIARY -> "日记"
        KnowledgeIndex.SCOPE_DOC -> "资料"
        MemoryHub.SCOPE_PLAYBOOK -> "路径"
        else -> scope
    }

    /**
     * 统一检索结果渲染：跨来源，分数已按来源归一到 0~1。
     *
     * 跨来源统一打分，因此不展示「词面 / 语义」标签——那对路径条目没有意义。
     */
    fun renderUnified(query: String, items: List<MemoryHub.Item>, maxChars: Int = 4000): String {
        if (items.isEmpty()) {
            return "未命中「" + query + "」。可以换个说法再搜，或用 kb 工具 op=add / op=add_file 先导入相关资料。"
        }
        val sb = StringBuilder()
        sb.append("统一检索「").append(query).append("」命中 ").append(items.size).append(" 条：\n")
        for ((idx, h) in items.withIndex()) {
            sb.append("\n").append(idx + 1).append(". [").append(scopeLabel(h.scope)).append("] ")
                .append(h.title)
                .append("  (").append(String.format("%.2f", h.score))
                .append(", id=").append(h.id).append(")\n")
            sb.append("   ").append(h.snippet.replace("\n", " ")).append('\n')
            if (sb.length >= maxChars) break
        }
        return sb.toString().trim()
    }

    /**
     * 给 system prompt 用的紧凑版：只注入记忆 / 资料，不注入流水账日记，
     * 且不带相关度等给 AI 看的元信息。
     *
     * 与 MemoryStore.toPromptString(query) 配合：后者负责把命中的记忆按三层分类，
     * 这里只补「导入资料」这一类 MemoryStore 里没有的命中。
     */
    fun renderForPrompt(root: File, query: String, topK: Int = 3, groupId: String? = null): String {
        if (query.isBlank()) return ""
        val hits = try {
            search(root, query, topK, setOf(KnowledgeIndex.SCOPE_DOC), groupId)
        } catch (_: Exception) {
            return ""
        }
        if (hits.isEmpty()) return ""
        return buildString {
            append("【与当前问题相关的知识库资料】\n")
            hits.forEach { h ->
                append("- ").append(h.title).append("：")
                    .append(h.snippet.replace("\n", " ").take(220)).append('\n')
            }
        }.trim()
    }

    fun search(
        root: File,
        query: String,
        topK: Int,
        scopes: Set<String> = KnowledgeIndex.ALL_SCOPES,
        groupId: String? = null
    ): List<KnowledgeIndex.Hit> = KnowledgeIndex.search(root, query, topK, scopes, groupId)

    /**
     * 带混合检索的执行入口。
     *
     * 工具调用场景下 AI 明确在「查东西」，值得为这一次查询付一次 embedding 请求。
     * 没启用向量检索时 warmup 直接返回 false，行为与 [execute] 完全一致（零回归）。
     */
    suspend fun executeWithHybrid(
        name: String,
        args: JSONObject,
        root: File,
        cfg: EmbeddingConfig?,
        groupId: String? = null
    ): ToolResult? {
        if (name !in NAMES) return null
        // 真实连通测试需要发请求，只能在 suspend 上下文做。
        if (name == "kb" && args.optString("op", "").trim().lowercase() == "test_embedding") {
            val live = EmbeddingConfigStore.load(root)
            val err = EmbeddingClient.test(live)
            return if (err == null) ToolResult.ok(
                "embedding 连通正常：${live.protocol} · ${live.model}"
            ) else ToolResult.fail("embedding 测试失败：$err")
        }
        val query = args.optString("query", "").trim()
        if (query.isNotBlank() && cfg != null && cfg.usable) {
            try {
                KnowledgeIndex.warmup(root, query, cfg)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // 预热失败不影响正常检索：execute 内部会退回 BM25
            }
        }
        return execute(name, args, root, groupId)
    }

    /** 双端统一执行入口。name 不在 [NAMES] 里返回 null，交给调用方继续分发。 */
    fun execute(name: String, args: JSONObject, root: File, groupId: String? = null): ToolResult? {
        if (name !in NAMES) return null
        // kb_search 是专用检索入口，忽略传进来的 op，避免 AI 拿它去做写操作
        val op = if (name == "kb_search") "search"
        else args.optString("op", "").trim().lowercase().ifBlank { "search" }

        return try {
            when (op) {
                "search" -> {
                    val query = args.optString("query", "").trim()
                    if (query.isBlank()) ToolResult.fail("未提供 query（要检索什么）")
                    else {
                        val topK = args.optInt("top_k", 6).coerceIn(1, 20)
                        val scopes = scopesOf(args.optString("scope", ""))
                        ToolResult.ok(renderUnified(query, MemoryHub.search(root, query, topK, scopes, groupId)))
                    }
                }
                "add" -> {
                    val content = args.optString("content", "").trim()
                    if (content.isBlank()) ToolResult.fail("op=add 需要 content（资料正文）")
                    else {
                        val scope = args.optString("scope", "").trim().lowercase()
                        val saveGroupId = if (scope == "global") "" else (groupId ?: "")
                        val doc = KnowledgeIndex.addDoc(
                            root,
                            args.optString("title", ""),
                            content,
                            tagsOf(args),
                            groupId = saveGroupId
                        )
                        ToolResult.ok(
                            "已导入资料「${doc.title}」（${doc.text.length} 字，id=${doc.id}）。" +
                                    "已纳入知识库索引，可用 kb_search 检索到。"
                        )
                    }
                }
                "add_file" -> {
                    val path = args.optString("path", "").trim()
                    if (path.isBlank()) ToolResult.fail("op=add_file 需要 path（本地文本文件路径）")
                    else {
                        val scope = args.optString("scope", "").trim().lowercase()
                        val saveGroupId = if (scope == "global") "" else (groupId ?: "")
                        val doc = KnowledgeIndex.addFile(
                            root, path, args.optString("title", ""), tagsOf(args),
                            groupId = saveGroupId
                        )
                        ToolResult.ok(
                            "已导入文件 ${doc.origin} 为资料「${doc.title}」" +
                                    "（${doc.text.length} 字，id=${doc.id}）。"
                        )
                    }
                }
                "update" -> {
                    val id = args.optString("id", "").trim()
                    if (id.isBlank()) {
                        ToolResult.fail("op=update 需要 id（可先用 op=list 查）")
                    } else {
                        val tags = if (args.has("tags")) tagsOf(args) else null
                        val doc = KnowledgeIndex.updateDoc(
                            root, id,
                            args.optString("title", ""),
                            args.optString("content", ""),
                            tags
                        )
                        if (doc == null) {
                            ToolResult.fail("没有 id=$id 的资料（先用 op=list 确认）")
                        } else {
                            ToolResult.ok(
                                "已更新资料「" + doc.title + "」（" + doc.text.length + " 字，id=" + doc.id + "）。" +
                                        "id 未变，向量索引只重算内容变化的块。"
                            )
                        }
                    }
                }
                "list" -> {
                    val docs = KnowledgeIndex.readDocs(root)
                        .filter { groupId == null || net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, groupId) }
                    if (docs.isEmpty()) {
                        ToolResult.ok("知识库暂无手动导入的资料。长期记忆与工作日记由系统自动纳入索引，无需导入。")
                    } else {
                        ToolResult.ok(buildString {
                            append("已导入 ").append(docs.size).append(" 份资料：\n")
                            docs.forEach { d ->
                                append("- ").append(d.title).append(" | ").append(d.text.length)
                                    .append(" 字 | id=").append(d.id)
                                if (d.tags.isNotEmpty()) append(" | 标签：").append(d.tags.joinToString("、"))
                                if (d.origin.isNotBlank()) append(" | 来源：").append(d.origin)
                                append('\n')
                            }
                        }.trim())
                    }
                }
                "remove" -> {
                    val id = args.optString("id", "").trim()
                    val keyword = args.optString("keyword", "").trim()
                    if (id.isBlank() && keyword.isBlank()) {
                        ToolResult.fail("op=remove 需要 id 或 keyword（可先用 op=list 查 id）")
                    } else {
                        // 只删当前组可见的资料，避免跨组误删。
                        val visibleIds = if (groupId == null) null else KnowledgeIndex.readDocs(root)
                            .filter { net.xinkong.furagent.shared.data.GroupScope.isVisible(it.groupId, groupId) }
                            .map { it.id }.toSet()
                        if (id.isNotBlank() && visibleIds != null && id !in visibleIds) {
                            ToolResult.fail("没有匹配的资料（该 id 不属于当前分组）")
                        } else {
                            val removed = KnowledgeIndex.removeDoc(root, id, keyword)
                            if (removed.isEmpty()) ToolResult.fail("没有匹配的资料（id=$id keyword=$keyword）")
                            else ToolResult.ok("已删除 ${removed.size} 份资料：${removed.joinToString("、")}")
                        }
                    }
                }
                "stats" -> {
                    val s = KnowledgeIndex.stats(root)
                    val vec = EmbeddingConfigStore.describe(root)
                    ToolResult.ok(
                        "知识库索引：共 ${s.chunks} 个检索块 / ${s.docs} 份导入资料。\n" +
                                "- 长期记忆：${s.memory} 块\n- 工作日记：${s.diary} 块\n- 导入资料：${s.kb} 块\n" +
                                "- $vec\n" +
                                "- 已缓存向量：${s.vectors} 条" +
                                (if (s.dims > 0) "（${s.dims} 维）" else "") + "\n" +
                                "索引按源文件时间戳自动重建；向量按「块 id + 内容哈希」增量更新。\n\n" +
                                MemoryHub.audit(root)
                    )
                }
                "test_embedding" -> {
                    // 同步入口只做配置自检，不发网络请求（真实连通测试在 executeWithHybrid）。
                    val cfg = EmbeddingConfigStore.load(root)
                    if (!cfg.usable) ToolResult.fail(
                        "embedding 配置不完整：需要端点、模型名，OpenAI 协议还需要 API Key"
                    ) else ToolResult.ok(
                        "embedding 配置完整：${cfg.protocol} · ${cfg.model}\n" +
                                "实际连通性请在对话中让 AI 调用 kb_search 触发一次检索，或到知识库管理页点「测试连接」。"
                    )
                }
                "rebuild_vectors" -> {
                    val cfg = EmbeddingConfigStore.load(root)
                    if (!cfg.usable) ToolResult.fail(
                        "向量检索未启用或配置不完整，先用 op=configure 配置端点与模型"
                    ) else {
                        VectorIndex.clear(root)
                        val s = KnowledgeIndex.stats(root)
                        ToolResult.ok(
                            "已清空向量索引，下次检索会重建（约 ${s.chunks} 个块）。" +
                                    "首次重建需要一些时间，期间自动走 BM25。"
                        )
                    }
                }
                "configure" -> {
                    val cur = EmbeddingConfigStore.load(root)
                    val enabled = if (args.has("enabled")) args.optBoolean("enabled") else cur.enabled
                    val next = cur.copy(
                        enabled = enabled,
                        baseUrl = args.optString("base_url", cur.baseUrl),
                        apiKey = args.optString("api_key", cur.apiKey),
                        model = args.optString("model", cur.model),
                        protocol = args.optString("protocol", cur.protocol)
                    )
                    EmbeddingConfigStore.save(root, next)
                    ToolResult.ok(
                        "已更新向量检索配置：${EmbeddingConfigStore.describe(root)}\n" +
                                "可用 op=test_embedding 验证连通性；更换模型后需要 op=rebuild_vectors。\n" +
                                "提示：API Key 会混淆后存盘，但仍是本机文件，不要把它贴到公开场合。"
                    )
                }
                else -> ToolResult.fail(
                    "op 只能是 search / add / add_file / update / list / remove / stats / " +
                            "configure / test_embedding / rebuild_vectors"
                )
            }
        } catch (e: Exception) {
            ToolResult.fail("知识库操作失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
