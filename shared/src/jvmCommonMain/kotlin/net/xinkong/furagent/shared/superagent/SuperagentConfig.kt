package net.xinkong.furagent.shared.superagent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 主配置是 scripts/apis/config.json：API 目录里的一个文件管总开关与触发器。
 * 旧的 config/superagent 继续兼容；运行时状态直接读工作台工单，不再落盘。
 */
class SuperagentConfig(
    private val baseDir: File,
    scriptsDirOverride: File? = null
) {
    val configDir: File get() = File(File(baseDir, "config"), "superagent")
    val scriptsDir: File = scriptsDirOverride ?: File(File(baseDir, "scripts"), "apis")

    /** 主配置就在 API 目录旁边，和自动注册的脚本放一起。 */
    val masterFile: File get() = File(scriptsDir, "config.json")
    private val manifestFile: File get() = File(configDir, "manifest.json")

    private fun readJson(file: File): JSONObject = try {
        if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
    } catch (_: Exception) { JSONObject() }

    fun masterConfig(): JSONObject = readJson(masterFile)

    fun manifest(): JSONObject {
        val master = masterConfig()
        return if (master.has("enabled") || master.has("triggers") || master.has("apis")) {
            master
        } else readJson(manifestFile)
    }

    fun enabled(): Boolean = manifest().optBoolean("enabled", true)

    /** 先看主 config.json 的 triggers 数组，再合并旧的一物一文件；同 id 以主配置为准。 */
    fun loadTriggers(): List<TriggerSpec> {
        val result = linkedMapOf<String, TriggerSpec>()
        masterConfig().optJSONArray("triggers")?.let { arr: JSONArray ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                TriggerSpec.fromJson(obj)?.let { result[it.id] = it }
            }
        }
        val dir = File(configDir, "triggers")
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".trigger.json") } ?: emptyArray())
            .sortedBy { it.name }
            .forEach { f ->
                val t = TriggerSpec.load(f) ?: return@forEach
                if (!result.containsKey(t.id)) result[t.id] = t
            }
        return result.values.toList()
    }

}
