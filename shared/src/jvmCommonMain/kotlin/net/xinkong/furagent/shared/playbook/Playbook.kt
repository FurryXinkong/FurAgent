package net.xinkong.furagent.shared.playbook

import net.xinkong.furagent.shared.knowledge.KnowledgeIndex
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 程序性记忆：把「做过的事」压成可复用的执行路径。
 *
 * 为什么需要它：长期记忆存的是**事实**，工作日记存的是**过程流水**，
 * 两者都回答不了「这类任务以前是怎么做的、哪里踩过坑」。结果是每遇到相似任务，
 * Agent 都从零试错一遍，同一个坑反复掉进去。
 *
 * 这一层只做三件事：
 *   1. 记录 —— 一轮任务的工具序列与失败点落盘（采集在 [PathRecorder]）；
 *   2. 匹配 —— 按意图签名找最接近的已知路径；
 *   3. 引导 —— 作为「参考」注入 system prompt，并明确要求情况不同时不要硬套。
 *
 * 刻意不调 LLM：路径就是「工具名 + 参数摘要 + 成败」，本地规则足够。
 * 零成本、可预测，也不会因为模型幻觉写出一条根本没发生过的路径。
 */
object Playbook {

    private const val FILE = "playbook.json"
    private const val VERSION = 1
    private const val MAX_ENTRIES = 200
    private const val MAX_SIG_TOKENS = 40
    /** 查询词覆盖率低于这个值就不算「相似任务」，宁可不注入也不要误导。 */
    private const val MIN_COVERAGE = 0.30

    const val HEADER = "【已知路径 · 以前做过类似的事】"

    data class Step(
        val tool: String,
        val digest: String = "",
        val ok: Boolean = true,
        val reason: String = ""
    )

    data class Entry(
        val id: String,
        val intent: String,
        val signature: String,
        val steps: List<Step>,
        val turns: Int,
        /** 被用户明确否定过几次。工具报错是「参数不对」，用户否定是「方向不对」，后者更重。 */
        val penalty: Int = 0,
        /**
         * 连续「一次跑通」的次数（本次执行无任何失败步）。
         *
         * 为什么单独记：失败次数只说明「这条路走得通不通」，
         * 而「连续多次一次通过」才是「这条路已经稳了」的证据——
         * 它是把路径固化成工作流的唯一判据（见 [PathSkill]）。
         * 任何一次出现失败就归零，避免早期运气好攒下的次数一直生效。
         */
        val successes: Int = 0,
        val createdAt: Long,
        val updatedAt: Long,
        /**
         * 适用条件：这条经验在什么场景下才值得参考（AI 写规则/人工编辑均可填）。
         * 为空表示没有明确限制。它是「记住怎么做」升级为「记住什么时候该用」的最小落点。
         */
        val appliesWhen: String = "",
    ) {
        val failures: Int get() = steps.count { !it.ok }

        /** 这条路径是否「已经稳了」：零失败、零负分、连续通过次数达标。 */
        fun isStable(minSuccesses: Int = PathSkill.MIN_SUCCESS): Boolean =
            failures == 0 && penalty == 0 && successes >= minSuccesses
    }

    private val lock = Any()

    fun file(root: File): File = File(root, FILE)

    fun list(root: File): List<Entry> {
        val f = file(root)
        if (!f.isFile) return emptyList()
        return try {
            val raw = f.readText(Charsets.UTF_8).trim()
            if (raw.isBlank()) return emptyList()
            val arr = if (raw.startsWith("[")) JSONArray(raw)
            else JSONObject(raw).optJSONArray("entries") ?: JSONArray()
            val out = mutableListOf<Entry>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sig = o.optString("signature", "").trim()
                if (sig.isBlank()) continue
                val steps = mutableListOf<Step>()
                o.optJSONArray("steps")?.let { sa ->
                    for (j in 0 until sa.length()) {
                        val so = sa.optJSONObject(j) ?: continue
                        val tool = so.optString("tool", "").trim()
                        if (tool.isBlank()) continue
                        steps.add(
                            Step(
                                tool = tool,
                                digest = so.optString("digest", ""),
                                ok = so.optBoolean("ok", true),
                                reason = so.optString("reason", "")
                            )
                        )
                    }
                }
                if (steps.isEmpty()) continue
                out.add(
                    Entry(
                        id = o.optString("id", "").ifBlank { "p" + i },
                        intent = o.optString("intent", ""),
                        signature = sig,
                        steps = steps,
                        turns = o.optInt("turns", 0),
                        penalty = o.optInt("penalty", 0),
                        successes = o.optInt("successes", 0),
                        createdAt = o.optLong("createdAt", 0L),
                        updatedAt = o.optLong("updatedAt", 0L),
                        appliesWhen = o.optString("appliesWhen", ""),
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun save(root: File, entries: List<Entry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("intent", e.intent)
                put("signature", e.signature)
                put("turns", e.turns)
                if (e.penalty > 0) put("penalty", e.penalty)
                if (e.successes > 0) put("successes", e.successes)
                put("createdAt", e.createdAt)
                put("updatedAt", e.updatedAt)
                if (e.appliesWhen.isNotBlank()) put("appliesWhen", e.appliesWhen)
                put("steps", JSONArray().apply {
                    e.steps.forEach { s ->
                        put(JSONObject().apply {
                            put("tool", s.tool)
                            put("digest", s.digest)
                            put("ok", s.ok)
                            if (s.reason.isNotBlank()) put("reason", s.reason)
                        })
                    }
                })
            })
        }
        JsonFile.atomicWrite(
            file(root),
            JSONObject().apply {
                put("version", VERSION)
                put("entries", arr)
            }.toString()
        )
    }

    /**
     * 意图签名：把一句话归一成排序后的实词集合。
     *
     * 用 [KnowledgeIndex.tokenize]（中文 bigram + 英文词）而不是简单分词，
     * 是为了让「帮我打开微信登录」和「在手机上打开微信并登录」能落到同一组 term 上。
     * 排序保证同义改写得到同一个签名，从而触发合并。
     */
    fun signatureOf(intent: String): String =
        KnowledgeIndex.tokenize(intent)
            // 只留 2~4 字：单字太泛（「的」「开」到处都是），
            // 而 tokenize 会把整句也当成一个长 term 加进来——它在不同措辞之间
            // 永远对不上，只会把覆盖率的分母撑大，必须排除。
            .filter { it.length in 2..4 }
            .distinct()
            .sorted()
            .take(MAX_SIG_TOKENS)
            .joinToString(" ")

    /**
     * 记录一条路径。
     *
     * 同签名视为同一类任务：用最新一次的实际走法覆盖旧步骤，但保留创建时间。
     * 「常走的路」因此始终反映最近的真实做法，而不是被历史平均掉。
     *
     * @return 落盘后的条目；不值得记录（步数太少且无失败）时返回 null
     */
    fun record(root: File, intent: String, steps: List<Step>, turns: Int,
               appliesWhen: String = ""): Entry? {
        val clean = steps.filter { it.tool.isNotBlank() }.take(24)
        if (clean.isEmpty()) return null
        if (clean.size == 1 && clean[0].ok) return null
        val label = intent.replace(Regex("\\s+"), " ").trim().take(120)
        if (label.isBlank()) return null
        val sig = signatureOf(label)
        if (sig.isBlank()) return null
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val all = list(root).toMutableList()
            val newTokens = sig.split(' ').filter { it.isNotBlank() }.toSet()
            // 先找完全同签名；找不到再找「高度重合」的旧条目（同一类任务换个说法）。
            // 不合并的话，同一件事多一种表述就多一条，经验库很快被近似重复灌满。
            var idx = all.indexOfFirst { it.signature == sig }
            if (idx < 0) {
                idx = all.indexOfFirst { e ->
                    val old = e.signature.split(' ').filter { it.isNotBlank() }.toSet()
                    if (old.isEmpty() || newTokens.isEmpty()) false
                    else newTokens.count { it in old }.toDouble() /
                            minOf(old.size, newTokens.size) >= 0.85
                }
            }
            val allOk = clean.none { !it.ok }
            val entry = if (idx >= 0) {
                all[idx].copy(
                    intent = label,
                    steps = clean,
                    turns = turns,
                    // 新走法一次通过时清掉历史负分：用户否定的是旧路径，不是这个任务。
                    penalty = if (allOk) 0 else all[idx].penalty,
                    // 连续通过计数：一次通过 +1，出现任何失败归零。
                    // 「三次都一次跑通」才算这条路稳了，可以固化成工作流。
                    successes = if (allOk) all[idx].successes + 1 else 0,
                    updatedAt = now,
                    appliesWhen = appliesWhen.ifBlank { all[idx].appliesWhen },
                ).also { all[idx] = it }
            } else {
                Entry(
                    // id 由签名派生：两端各自记录同一类任务时会得到同一个 id，
                    // 配置包按 id 合并因此天然幂等，不会越同步越多。
                    id = "pb" + sig.hashCode().toString(16),
                    intent = label,
                    signature = sig,
                    steps = clean,
                    turns = turns,
                    successes = if (allOk) 1 else 0,
                    createdAt = now,
                    updatedAt = now,
                    appliesWhen = appliesWhen,
                ).also { all.add(it) }
            }
            save(root, all.takeLast(MAX_ENTRIES))
            return entry
        }
    }

    /**
     * 按当前问题匹配最接近的已知路径。
     *
     * 打分 = 覆盖率 0.6 + 质量 0.2 + 新鲜度 0.2。
     * 覆盖率用「query 实词有多少出现在签名里」，而不是签名命中多少——
     * 后者会让签名短的条目（步骤少、词少）占便宜。
     */
    fun match(root: File, query: String, topK: Int = 1): List<Entry> =
        matchScored(root, query, topK).map { it.first }

    /** 带分数的匹配。统一检索层（MemoryHub）需要分数才能和其他来源合并排序。 */
    fun matchScored(root: File, query: String, topK: Int = 1): List<Pair<Entry, Double>> {
        val q = KnowledgeIndex.tokenize(query)
            .filter { it.length in 2..4 }
            .toSet()
        if (q.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val scored = list(root).mapNotNull { e ->
            val sig = e.signature.split(' ').filter { it.isNotBlank() }.toSet()
            if (sig.isEmpty()) return@mapNotNull null
            val hit = q.count { it in sig }
            // 至少两个实词重合才算「相似任务」：只共享一个 bigram（比如都含「打开」）
            // 太容易撞上，注入一条无关路径比不注入更糟。
            if (hit < 2) return@mapNotNull null
            val coverage = hit.toDouble() / q.size
            if (coverage < MIN_COVERAGE) return@mapNotNull null
            // 用户否定计 2 倍于普通失败：「工具报错」可能只是参数问题，「用户说不对」是方向错了。
            val bad = e.failures + e.penalty * 2
            val quality = 1.0 - (bad.coerceAtMost(3) / 3.0)
            val days = ((now - e.updatedAt).toDouble() / 86_400_000.0).coerceAtLeast(0.0)
            val recency = 1.0 / (1.0 + days / 30.0)
            (coverage * 0.6 + quality * 0.2 + recency * 0.2) to e
        }.sortedByDescending { it.first }
        return scored.take(topK.coerceIn(1, 5)).map { it.second to it.first }
    }

    /**
     * 注入 system prompt 的紧凑版。匹配不到时返回空串，不占上下文。
     *
     * 注入时顺手记下「这轮用了哪条路径」，供下一轮判定用户是否否定它。
     * 这是唯一能拿到「方向错了」信号的入口，没有它经验库只会从工具报错里学习。
     */
    fun renderForPrompt(root: File, query: String, markInjected: Boolean = true): String {
        if (query.isBlank()) return ""
        val e = try { match(root, query, 1).firstOrNull() } catch (_: Exception) { null } ?: return ""
        if (markInjected) markInjected(root, e.id)
        return buildString {
            appendLine(HEADER)
            appendLine("目标：" + e.intent)
            if (e.appliesWhen.isNotBlank()) appendLine("适用条件：" + e.appliesWhen)
            appendLine("上次实际执行序列（" + e.steps.size + " 步 / " + e.turns + " 轮）：")
            e.steps.forEachIndexed { i, s ->
                val mark = if (s.ok) "✓" else "✗"
                val arg = if (s.digest.isBlank()) "" else "(" + s.digest + ")"
                appendLine((i + 1).toString() + ". " + s.tool + arg + " " + mark)
            }
            val pitfalls = e.steps.filter { !it.ok && it.reason.isNotBlank() }
            if (pitfalls.isNotEmpty()) {
                appendLine("当时踩过的坑：")
                pitfalls.forEach { appendLine("- " + it.tool + "：" + it.reason) }
            }
            appendLine(
                "这是过去一次真实执行的记录，只作参考。若本次环境、用户要求或前置条件不同，" +
                        "按自己的判断走，不要硬套；走出更好的路径后，新记录会覆盖这一条。"
            )
        }.trim()
    }

    /** 一句话描述一条路径，供统一检索（MemoryHub）展示。 */
    fun brief(e: Entry): String {
        val chain = e.steps.joinToString(" → ") { s -> s.tool + if (s.ok) "" else "(失败)" }
        return e.steps.size.toString() + " 步：" + chain
    }

    // region 反馈闭环

    private const val STATE_FILE = "playbook.state.json"
    /** 注入到用户否定之间的有效期。隔了两小时再说「不对」多半不是针对这条路径。 */
    private const val STATE_TTL_MS = 60 * 60 * 1000L

    private data class State(val id: String = "", val at: Long = 0L)

    private fun stateFile(root: File): File = File(root, STATE_FILE)

    private fun readState(root: File): State {
        val f = stateFile(root)
        if (!f.isFile) return State()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            State(o.optString("id", ""), o.optLong("at", 0L))
        } catch (_: Exception) {
            State()
        }
    }

    private fun writeState(root: File, id: String) {
        try {
            JsonFile.atomicWrite(
                stateFile(root),
                JSONObject().apply {
                    put("id", id)
                    put("at", System.currentTimeMillis())
                }.toString()
            )
        } catch (_: Exception) {
            // 状态写失败只影响下一轮的否定判定，不影响本轮
        }
    }

    private fun markInjected(root: File, id: String) {
        writeState(root, id)
    }

    private val REJECT_HINTS = listOf(
        "不对", "不是这样", "不是这个", "错了", "搞错", "别这样", "不要这样",
        "撤销", "回退", "退回", "重新来", "重来", "重做", "不是我要的", "你理解错"
    )

    /**
     * 本地判定：这句话是不是在否定上一轮的做法。
     *
     * 限制长度是为了防误判——长消息里顺带出现「不对」很常见，
     * 但真正的否定通常是一句短话。
     */
    fun detectRejection(text: String): Boolean {
        val t = text.trim()
        if (t.isBlank() || t.length > 80) return false
        return REJECT_HINTS.any { t.contains(it) }
    }

    /**
     * 消费上一轮注入的路径：本轮用户明确否定，就给那条路径记一次负分。
     *
     * @return 是否真的扣了分（供日志使用）
     */
    fun applyRejection(root: File, userText: String): Boolean {
        if (!detectRejection(userText)) return false
        val st = readState(root)
        if (st.id.isBlank()) return false
        if (System.currentTimeMillis() - st.at > STATE_TTL_MS) return false
        val ok = penalize(root, st.id, 1)
        writeState(root, "")
        return ok
    }

    fun penalize(root: File, id: String, amount: Int = 1): Boolean = synchronized(lock) {
        val all = list(root)
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        val next = all.toMutableList()
        next[idx] = next[idx].copy(penalty = (next[idx].penalty + amount).coerceAtMost(9))
        save(root, next)
        true
    }

    // endregion

}
