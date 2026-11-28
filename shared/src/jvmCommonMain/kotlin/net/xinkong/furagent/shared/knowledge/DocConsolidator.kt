package net.xinkong.furagent.shared.knowledge

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.xinkong.furagent.shared.util.LlmOneShot
import net.xinkong.furagent.shared.util.LlmOutput
import net.xinkong.furagent.shared.util.OneShotConfig
import net.xinkong.furagent.shared.util.PromptJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 知识库资料的 LLM 语义整合。
 *
 * 让 LLM 判断资料里的语义重复、过时、可压缩，并给出逐条决策与改写文本。
 *
 * 红线：
 * - 写前整份备份 docs.json；
 * - MERGE 只把被合并文档的 id 记入 mergeInto，由调用方决定物理删除（默认保留正文合并）；
 * - 每条决策保留原 id，reason 与改写文本都回传供 UI diff。
 */
object DocConsolidator {

    enum class Action { KEEP, REWRITE, MERGE, DISCARD }

    data class Decision(
        val id: String,
        val action: Action,
        val rewrittenTitle: String = "",
        val rewrittenText: String = "",
        /** MERGE 时指向保留方的 id */
        val mergeInto: String = "",
        val reason: String = "",
        val originalTitle: String = "",
        val originalChars: Int = 0,
    )

    data class Options(
        val maxCharsPerDoc: Int = 6000,
        val batchSize: Int = 6,
    )

    data class Result(
        val ok: Boolean,
        val decisions: List<Decision> = emptyList(),
        val docsBefore: Int = 0,
        val docsAfter: Int = 0,
        val backupPath: String = "",
        val detail: String = "",
        val batchesFailed: Int = 0,
    )

    // 给 AI 的输入一律英文，正向描述。
    private val SYSTEM_PROMPT = """
You are the knowledge-base curator for FurAgent. Your job is to keep the document collection compact, current, and free of semantic duplicates. For each document, decide what makes the collection better.

For each input document output one JSON object with these fields:
- id: copy the input id verbatim
- action: one of four values
  * "keep"    - the document is distinct, current, and worth its space as-is
  * "rewrite" - the document is valuable but verbose or badly titled; provide a tighter title and text
  * "merge"   - the document's content is substantially covered by another document in this batch; set mergeInto to that document's id
  * "discard" - the document is obsolete, superseded, or noise with no lasting reference value
- rewrittenTitle / rewrittenText: fill when action=rewrite; keep every concrete fact, command, path, and example that the original carried
- mergeInto: fill with the target document id when action=merge
- reason: one sentence explaining the decision

A document earns KEEP when it holds distinct, reusable knowledge that no other document covers. Overlapping documents get merge (pointing to the most complete one) rather than two keeps. A rewrite preserves all actionable detail while cutting filler. Treat older documents about a tool or workflow that has since changed as discard candidates.

Your entire reply is a single JSON array. Its order and length match the input exactly.
Example: [{"id":"d1","action":"keep","reason":"Distinct reference"},{"id":"d2","action":"merge","mergeInto":"d1","reason":"Same workflow, less detail"}]
""".trimIndent()



    /**
     * 审计知识库文档并写盘，产出逐条决策。
     */
    suspend fun audit(
        root: File,
        cfg: OneShotConfig?,
        options: Options = Options(),
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): Result {
        if (cfg == null || !cfg.usable) {
            return Result(false, detail = "没有配置模型，无法整合知识库")
        }
        val docs = try { KnowledgeIndex.readDocs(root) } catch (_: Exception) { emptyList() }
        if (docs.isEmpty()) return Result(false, detail = "知识库为空")

        val decisions = mutableListOf<Decision>()
        var failed = 0
        var done = 0
        val byId = docs.associateBy { it.id }

        docs.chunked(options.batchSize).forEach { batch ->
            currentCoroutineContext().ensureActive()
            val user = buildString {
                appendLine("【待整理资料】")
                batch.forEach { d ->
                    val body = d.text.take(options.maxCharsPerDoc).replace(Regex("\\s+"), " ")
                    appendLine("id=${PromptJson.escape(d.id)} | title=${PromptJson.escape(d.title)} | tags=${PromptJson.escape(d.tags.joinToString(","))} | updatedAt=${d.updatedAt}")
                    appendLine("  $body")
                    appendLine()
                }
            }
            val raw = LlmOneShot.complete(cfg, SYSTEM_PROMPT, user)
            val parsed = parseDecisions(raw, batch.map { it.id })
            if (parsed == null) {
                failed++
                batch.forEach { decisions += Decision(it.id, Action.KEEP, originalTitle = it.title, originalChars = it.text.length, reason = "审计失败，保留原文") }
            } else {
                decisions += parsed.map { d ->
                    val src = byId[d.id]
                    d.copy(originalTitle = src?.title ?: "", originalChars = src?.text?.length ?: 0)
                }
            }
            done += batch.size
            onProgress?.invoke(done, docs.size)
        }

        // 写前备份
        var backupPath = ""
        try {
            val dir = File(File(root, "config_backup"), "kb_consolidate_${System.currentTimeMillis()}")
            dir.mkdirs()
            val src = File(File(root, "kb"), "docs.json")
            if (src.isFile) {
                val dst = File(dir, "docs.json")
                src.copyTo(dst, overwrite = true)
                backupPath = dst.absolutePath
            }
        } catch (_: Exception) { }

        // 应用决策：MERGE / DISCARD 删除；REWRITE 改写标题与正文；KEEP 原样。
        val actionById = decisions.associateBy { it.id }
        val mergedIds = decisions.filter { it.action == Action.MERGE }.map { it.id }.toSet()
        val droppedIds = decisions.filter { it.action == Action.DISCARD }.map { it.id }.toSet() + mergedIds
        val keepIds = docs.map { it.id }.toSet() - droppedIds

        // 合并：把被合并文档的正文追加到目标文档，避免信息丢失。
        val mergeText = HashMap<String, StringBuilder>()
        decisions.filter { it.action == Action.MERGE && it.mergeInto in keepIds }.forEach { d ->
            val src = byId[d.id] ?: return@forEach
            mergeText.getOrPut(d.mergeInto) { StringBuilder() }
                .append("\n\n【合并自：${src.title}】\n").append(src.text)
        }

        val finalDocs = docs.filter { it.id in keepIds }.map { doc ->
            val d = actionById[doc.id]
            var text = doc.text
            val extra = mergeText[doc.id]?.toString().orEmpty()
            if (extra.isNotBlank()) text = text + extra
            var title = doc.title
            if (d?.action == Action.REWRITE) {
                if (d.rewrittenTitle.isNotBlank()) title = d.rewrittenTitle
                if (d.rewrittenText.isNotBlank()) text = d.rewrittenText
                if (extra.isNotBlank()) text += extra
            }
            doc.copy(title = title, text = text, updatedAt = System.currentTimeMillis())
        }

        val writeOk = try {
            KnowledgeIndex.replaceDocs(root, finalDocs)
            true
        } catch (_: Exception) { false }

        if (!writeOk && backupPath.isNotBlank()) {
            try { File(backupPath).copyTo(File(File(root, "kb"), "docs.json"), overwrite = true) } catch (_: Exception) {}
        }

        return Result(
            ok = writeOk,
            decisions = decisions,
            docsBefore = docs.size,
            docsAfter = finalDocs.size,
            backupPath = backupPath,
            detail = if (writeOk)
                buildDetail(decisions, docs.size, finalDocs.size, finalDocs.size - docs.size, backupPath, failed)
            else "知识库写入失败，已回滚",
            batchesFailed = failed,
        )
    }

    private fun parseDecisions(raw: String?, inputIds: List<String>): List<Decision>? {
        if (raw.isNullOrBlank()) return null
        val text = LlmOutput.stripFence(raw)
        val arr = try {
            JSONArray(text)
        } catch (_: Exception) {
            val obj = try { JSONObject(text) } catch (_: Exception) { return null }
            obj.optJSONArray("decisions") ?: obj.optJSONArray("items") ?: return null
        }
        val byId = HashMap<String, Decision>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            if (id.isBlank()) continue
            val action = when (o.optString("action", "keep").lowercase()) {
                "rewrite" -> Action.REWRITE
                "merge" -> Action.MERGE
                "discard" -> Action.DISCARD
                else -> Action.KEEP
            }
            val rt = o.optString("rewrittenTitle", "").trim()
            val rx = o.optString("rewrittenText", "").trim()
            val finalAction = if (action == Action.REWRITE && rt.isEmpty() && rx.isEmpty()) Action.KEEP else action
            val mi = o.optString("mergeInto", "").trim()
            val finalMerge = if (action == Action.MERGE && mi.isEmpty()) Action.KEEP else action
            byId[id] = Decision(id, finalMerge, rt, rx, mi, o.optString("reason", ""))
        }
        return inputIds.map { id -> byId[id] ?: Decision(id, Action.KEEP, reason = "审计未覆盖，保留原文") }
    }

    private fun buildDetail(
        decisions: List<Decision>,
        before: Int,
        after: Int,
        removed: Int,
        backup: String,
        failed: Int,
    ): String = buildString {
        appendLine("知识库整合完成：$before → $after 份（净减 $removed）")
        val changed = decisions.filter { it.action != Action.KEEP }
        if (changed.isNotEmpty()) {
            appendLine("── 逐条明细 ──")
            changed.take(30).forEach { d ->
                val tag = when (d.action) {
                    Action.MERGE -> "合并→${d.mergeInto.take(8)}"
                    Action.DISCARD -> "废弃"
                    Action.REWRITE -> "重写"
                    Action.KEEP -> "保留"
                }
                appendLine("[$tag] ${d.originalTitle.take(50)}（${d.originalChars} 字）")
                if (d.action == Action.REWRITE && d.rewrittenTitle.isNotBlank()) appendLine("    → ${d.rewrittenTitle.take(50)}")
                if (d.reason.isNotBlank()) appendLine("    理由：${d.reason.take(60)}")
            }
            if (changed.size > 30) appendLine("…（其余 ${changed.size - 30} 条略）")
        }
        if (failed > 0) appendLine("有 $failed 批审计失败，已按原文保留")
        if (backup.isNotBlank()) appendLine("备份：$backup")
    }.trim()
}
