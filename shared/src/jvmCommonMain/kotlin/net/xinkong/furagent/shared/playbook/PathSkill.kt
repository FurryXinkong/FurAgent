package net.xinkong.furagent.shared.playbook

import net.xinkong.furagent.shared.data.Workflow
import net.xinkong.furagent.shared.data.WorkflowCodec
import net.xinkong.furagent.shared.data.WorkflowStep
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 路径 → 技能：把「连续多次一次跑通」的执行路径固化成工作流。
 *
 * 为什么需要这一步：
 *   [Playbook] 已经能让 Agent 在遇到相似任务时「看到」上次怎么走的，
 *   但那仍然只是**参考**——每次都要重新按参考执行一遍，参数还得自己填。
 *   当同一条路径连续 [MIN_SUCCESS] 次一次通过，说明它已经稳定了，
 *   就该从「参考」升级成「可复用的成品」：一条能直接跑、能编辑、能定时触发的工作流。
 *
 * 判据（宁可少固化，也不要造出一堆跑不通的工作流）：
 *   - 最近一次执行零失败步
 *   - 从未被用户否定（penalty == 0）
 *   - 连续一次跑通次数 >= [MIN_SUCCESS]
 *
 * 已知局限：路径记录里只存了参数的**摘要文本**，没有结构化参数，
 * 所以固化出来的工作流步骤默认不带参数，需要用户按需补全。
 * 摘要会写进工作流描述里，保留「当时用的是什么」这条线索。
 * 这比假装参数齐全、生成一个必然报错的工作流要诚实。
 */
object PathSkill {

    /** 连续一次跑通多少次算「稳了」。3 次是刻意选的：2 次可能只是巧合。 */
    const val MIN_SUCCESS = 3

    private const val WORKFLOWS_FILE = "workflows.json"
    private const val NAME_PREFIX = "[经验] "
    private const val MAX_NAME = 40

    /** 找出所有够格固化的路径。 */
    fun promotable(root: File, minSuccesses: Int = MIN_SUCCESS): List<Playbook.Entry> =
        try {
            Playbook.list(root).filter { it.isStable(minSuccesses) }
        } catch (_: Exception) {
            emptyList()
        }

    /**
     * 把一条路径转成工作流。
     *
     * id 由签名派生，与 [Playbook.Entry.id] 同理：两端各自固化同一类任务会得到同一个 id，
     * 配置包同步时按 id 覆盖，不会越同步越多。
     */
    fun toWorkflow(e: Playbook.Entry): Workflow {
        val steps = e.steps.map { s ->
            WorkflowStep(
                stepType = "call",
                toolName = s.tool,
                // 参数模板留空：路径记录里只有摘要文本，没有结构化参数。
                // 硬塞进去只会让工具收到非法参数，直接报错。
                argsTemplate = emptyMap(),
            )
        }
        val chain = e.steps.joinToString(" → ") { s ->
            s.tool + if (s.digest.isBlank()) "" else "(" + s.digest + ")"
        }
        val desc = buildString {
            append("由经验路径自动固化：同一做法连续 ")
            append(e.successes).append(" 次一次跑通。")
            append("原始目标：").append(e.intent)
            append("。当时执行序列：").append(chain)
            append("。步骤参数需要按本次实际情况补全后再运行。")
        }
        val name = (NAME_PREFIX + e.intent.replace(Regex("\\s+"), " ").trim()).take(MAX_NAME)
        return Workflow(
            id = workflowId(e),
            name = name,
            description = desc,
            params = emptyList(),
            steps = steps,
        )
    }

    fun workflowId(e: Playbook.Entry): String = "wfp" + e.signature.hashCode().toString(16)

    /**
     * 执行固化：把够格的路径写进 workflows.json。
     *
     * 已存在同 id 的工作流则跳过（不覆盖用户手动改过的版本）——
     * 用户改过的参数比自动生成的更值钱，自动流程不该把它冲掉。
     *
     * @return 本次新写入的工作流（用于日志与提示）
     */
    fun promote(root: File, minSuccesses: Int = MIN_SUCCESS): List<Workflow> {
        val candidates = promotable(root, minSuccesses)
        if (candidates.isEmpty()) return emptyList()
        val f = File(root, WORKFLOWS_FILE)
        // 文件存在但解析失败时直接放弃：此时把读到的「空列表」写回去
        // 等于清空用户所有工作流，比不固化严重得多。
        val existing = if (f.isFile && f.length() > 0) {
            readWorkflows(f) ?: return emptyList()
        } else {
            emptyList()
        }
        val existingIds = existing.mapNotNull { it.optString("id", "").takeIf { s -> s.isNotBlank() } }.toSet()
        val added = mutableListOf<Workflow>()
        val arr = JSONArray()
        existing.forEach { arr.put(it) }
        for (e in candidates) {
            val w = toWorkflow(e)
            if (w.id in existingIds) continue
            arr.put(JSONObject().apply {
                put("id", w.id)
                put("name", w.name)
                put("description", w.description)
                put("params", JSONArray())
                put("steps", WorkflowCodec.stepsToJson(w.steps))
            })
            added.add(w)
        }
        if (added.isEmpty()) return emptyList()
        JsonFile.atomicWrite(f, arr.toString())
        return added
    }

    /** 已经固化过的工作流 id 集合（供管理页标「已固化」）。 */
    fun promotedIds(root: File): Set<String> =
        (readWorkflows(File(root, WORKFLOWS_FILE)) ?: emptyList())
            .mapNotNull { it.optString("id", "").takeIf { s -> s.startsWith("wfp") } }
            .toSet()

    /** 读取工作流数组。文件不存在返回空列表；**解析失败返回 null**，调用方必须区分这两种情况。 */
    private fun readWorkflows(f: File): List<JSONObject>? {
        if (!f.isFile) return emptyList()
        return try {
            val raw = f.readText(Charsets.UTF_8).trim()
            if (raw.isBlank()) return emptyList()
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        } catch (_: Exception) {
            null
        }
    }
}
