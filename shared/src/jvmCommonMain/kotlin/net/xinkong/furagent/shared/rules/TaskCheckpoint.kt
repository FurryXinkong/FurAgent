package net.xinkong.furagent.shared.rules

import net.xinkong.furagent.shared.PlanTasks
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 跨唤醒任务检查点。
 *
 * 唤醒轮执行完工具后，把回复里的任务清单落盘成一张紧凑卡；下次唤醒即使
 * 历史被压缩，也能直接从这里恢复「做到哪、下一步是什么、产物在哪」。
 *
 * 这是派生快照，不是第二真相源：始终标注「以会话历史和用户当前说法为准」，
 * 带时间戳，旧卡自动失效（见 [isFresh]）。
 */
object TaskCheckpoint {

    private const val FILE = "checkpoint.json"
    /** 24 小时以上的检查点视为过期，不再注入。 */
    private const val FRESH_MS = 24 * 60 * 60 * 1000L

    fun fileOf(baseDir: File): File = File(File(baseDir, "rules"), FILE)

    data class Card(
        val sessionId: String,
        val tasks: List<PlanTasks.Task>,
        val updatedAt: Long,
        val note: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("sessionId", sessionId)
            put("updatedAt", updatedAt)
            if (note.isNotBlank()) put("note", note)
            put("tasks", JSONArray().apply {
                tasks.forEach { t ->
                    put(JSONObject().apply {
                        put("title", t.title)
                        put("status", t.status.name)
                        if (t.verify.isNotBlank()) put("verify", t.verify)
                        if (t.artifact.isNotBlank()) put("artifact", t.artifact)
                    })
                }
            })
        }
    }

    /** 从一次 agent 输出里提取任务清单，落盘为新卡。没有清单时不改动旧卡。 */
    fun updateFromOutput(baseDir: File, sessionId: String, output: String, note: String = ""): Card? {
        val tasks = PlanTasks.parse(output)
        if (tasks.isEmpty()) return null
        val card = Card(sessionId, tasks, System.currentTimeMillis(), note)
        JsonFile.atomicWrite(fileOf(baseDir), card.toJson().toString(2))
        return card
    }

    fun load(baseDir: File): Card? {
        val f = fileOf(baseDir)
        if (!f.isFile) return null
        return runCatching {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val tasks = mutableListOf<PlanTasks.Task>()
            o.optJSONArray("tasks")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    val status = runCatching { PlanTasks.Status.valueOf(t.optString("status", "PENDING")) }
                        .getOrDefault(PlanTasks.Status.PENDING)
                    tasks.add(PlanTasks.Task(
                        title = t.optString("title", ""),
                        status = status,
                        verify = t.optString("verify", ""),
                        artifact = t.optString("artifact", "")
                    ))
                }
            }
            Card(
                sessionId = o.optString("sessionId", ""),
                tasks = tasks,
                updatedAt = o.optLong("updatedAt", 0L),
                note = o.optString("note", "")
            )
        }.getOrNull()
    }

    fun isFresh(card: Card, nowMs: Long = System.currentTimeMillis()): Boolean =
        card.tasks.isNotEmpty() && nowMs - card.updatedAt in 0..FRESH_MS

    /** 渲染成注入文本。纯信息，不命令续跑。 */
    fun renderForPrompt(card: Card): String = buildString {
        appendLine("[Task Checkpoint · saved ${net.xinkong.furagent.shared.util.DateFormats.formatDate(card.updatedAt)}]")
        appendLine("Last known task state from a previous session. Reference only — the current conversation and the user's latest words take priority.")
        card.tasks.forEachIndexed { i, t ->
            val mark = when (t.status) {
                PlanTasks.Status.DONE -> "done"
                PlanTasks.Status.DOING -> "in progress"
                PlanTasks.Status.PENDING -> "pending"
            }
            appendLine("${i + 1}. [$mark] ${t.title}")
            if (t.verify.isNotBlank()) appendLine("   verify: ${t.verify}")
            if (t.artifact.isNotBlank()) appendLine("   artifact: ${t.artifact}")
        }
        if (card.note.isNotBlank()) appendLine("note: ${card.note}")
    }.trim()
}
