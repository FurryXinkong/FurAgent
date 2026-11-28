package net.xinkong.furagent.shared.superagent

import org.json.JSONObject

/** 一次 API 调用的结果。ok 表示调用成功，value 才是条件判定的返回值。 */
data class ApiResult(
    val ok: Boolean = false,
    val value: String = "",
    val vars: Map<String, String> = emptyMap(),
    val error: String = ""
) {
    val boolValue: Boolean
        get() = value.equals("true", ignoreCase = true) || value == "1"

    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("value", value)
        if (error.isNotBlank()) put("error", error)
        put("vars", JSONObject().apply { vars.forEach { (k, v) -> put(k, v) } })
    }

    companion object {
        fun error(message: String) = ApiResult(ok = false, error = message)

        fun fromJson(o: JSONObject): ApiResult {
            val vars = mutableMapOf<String, String>()
            o.optJSONObject("vars")?.let { obj ->
                obj.keys().forEach { k -> vars[k] = obj.optString(k, "") }
            }
            val rawValue = o.opt("value")
            val value = when (rawValue) {
                is Boolean -> rawValue.toString()
                is Number -> rawValue.toString()
                is String -> rawValue
                null -> o.optString("result", "")
                else -> rawValue.toString()
            }
            return ApiResult(
                ok = o.optBoolean("ok", false),
                value = value,
                vars = vars,
                error = o.optString("error", "")
            )
        }
    }
}
