package net.xinkong.furagent.shared.superagent

import org.json.JSONObject
import java.io.File

/**
 * 一个可被调用的 API。builtin 由 Kotlin 实现，python 指向 scripts/apis 下的脚本。
 * name 全大写下划线，一物一文件：apis/GET_TXT.api.json。
 */
data class ApiDescriptor(
    val name: String,
    val kind: String = KIND_BUILTIN,
    val impl: String = "",
    val title: String = "",
    val description: String = "",
    val params: String = "{}",
    val returns: String = "value",
    val timeoutSec: Int = 10,
    val cacheSec: Int = 0,
    val platform: String = "both",
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("kind", kind)
        put("impl", impl)
        put("title", title)
        put("description", description)
        put("params", params)
        put("returns", returns)
        put("timeout_sec", timeoutSec)
        put("cache_sec", cacheSec)
        put("platform", platform)
        put("enabled", enabled)
    }

    companion object {
        const val KIND_BUILTIN = "builtin"
        const val KIND_PYTHON = "python"
        private val NAME_RE = Regex("^[A-Z][A-Z0-9_]*$")

        fun fromJson(o: JSONObject): ApiDescriptor? {
            val name = o.optString("name", "").trim()
            if (!NAME_RE.matches(name)) return null
            val kind = o.optString("kind", KIND_BUILTIN).lowercase()
            if (kind != KIND_BUILTIN && kind != KIND_PYTHON) return null
            return ApiDescriptor(
                name = name,
                kind = kind,
                impl = o.optString("impl", name.lowercase()),
                title = o.optString("title", name),
                description = o.optString("description", ""),
                params = o.optString("params", "{}"),
                returns = o.optString("returns", "value"),
                timeoutSec = o.optInt("timeout_sec", 10).coerceIn(1, 300),
                cacheSec = o.optInt("cache_sec", 0).coerceIn(0, 86_400),
                platform = o.optString("platform", "both"),
                enabled = o.optBoolean("enabled", true)
            )
        }

        fun load(file: File): ApiDescriptor? = try {
            fromJson(JSONObject(file.readText(Charsets.UTF_8)))
        } catch (_: Exception) {
            null
        }
    }
}
