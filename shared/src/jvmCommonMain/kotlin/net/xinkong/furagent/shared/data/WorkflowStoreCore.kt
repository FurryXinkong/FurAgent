package net.xinkong.furagent.shared.data

import net.xinkong.furagent.shared.util.FileRecovery
import net.xinkong.furagent.shared.util.JsonFile
import net.xinkong.furagent.shared.util.describe
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 工作流存取的共享内核（双端唯一实现）。
 *
 * 两端只提供文件位置与日志通道；解析、容错、落盘、查找全部在这里做一份。
 * 单条脏数据只跳过该条并备份损坏文件，不清空整个列表。
 */
object WorkflowStoreCore {

    fun list(file: File, log: (tag: String, msg: String) -> Unit): List<Workflow> {
        return try {
            if (!file.exists()) return emptyList()
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            val out = mutableListOf<Workflow>()
            var skipped = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                if (o == null) {
                    skipped++
                    continue
                }
                try {
                    val paramsArr = o.optJSONArray("params") ?: JSONArray()
                    val params = (0 until paramsArr.length()).mapNotNull { idx ->
                        paramsArr.optString(idx, "").takeIf { it.isNotBlank() }
                    }
                    val stepsArr = o.optJSONArray("steps") ?: JSONArray()
                    out.add(
                        Workflow(
                            id = o.optString("id", ""),
                            name = o.optString("name", ""),
                            description = o.optString("description", ""),
                            params = params,
                            steps = WorkflowCodec.parseSteps(stepsArr)
                        )
                    )
                } catch (e: Exception) {
                    skipped++
                    log("Workflow", "workflow[$i] 解析失败，已跳过：${e.describe}")
                }
            }
            if (skipped > 0) {
                log("Workflow", "已跳过 $skipped 个异常工作流，保留 ${out.size} 个")
            }
            out
        } catch (e: Exception) {
            log("Workflow", "读取工作流失败，已备份损坏文件：${e.describe}")
            FileRecovery.backupCorrupted(file)
            emptyList()
        }
    }

    fun find(list: List<Workflow>, nameOrId: String): Workflow? =
        list.firstOrNull { it.id == nameOrId }
            ?: list.firstOrNull { it.name == nameOrId }

    fun save(file: File, workflow: Workflow, log: (String, String) -> Unit) {
        val current = list(file, log).toMutableList()
        current.removeAll { it.id == workflow.id }
        current.add(workflow)
        persist(file, current, log)
    }

    fun delete(file: File, id: String, log: (String, String) -> Unit) {
        val current = list(file, log).toMutableList()
        current.removeAll { it.id == id }
        persist(file, current, log)
    }

    fun substitute(template: String, vars: Map<String, String>): String =
        WorkflowCodec.substitute(template, vars)

    private fun persist(file: File, list: List<Workflow>, log: (String, String) -> Unit) {
        try {
            val arr = JSONArray()
            list.forEach { w ->
                arr.put(JSONObject().apply {
                    put("id", w.id)
                    put("name", w.name)
                    put("description", w.description)
                    put("params", JSONArray().apply { w.params.forEach { put(it) } })
                    put("steps", WorkflowCodec.stepsToJson(w.steps))
                })
            }
            JsonFile.atomicWrite(file, arr.toString())
        } catch (e: Exception) {
            log("Workflow", "保存工作流失败（${list.size} 个）：${e.describe}")
        }
    }
}
