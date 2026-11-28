package net.xinkong.furagent.shared.superagent

import net.xinkong.furagent.shared.workbench.AgentWorkBoard
import org.json.JSONObject
import java.io.File

/** expect 只做结构化比较，不解析自然语言。 */
data class TriggerExpect(
    val op: String = OP_TRUE,
    val varName: String = "",
    val value: String = "",
    val regex: String = ""
) {
    companion object {
        const val OP_TRUE = "true"
        const val OP_VAR_EXISTS = "var_exists"
        const val OP_VAR_EQ = "var_eq"
        const val OP_VAR_CONTAINS = "var_contains"
        const val OP_VAR_MATCHES = "var_matches"
        const val OP_VALUE_MATCHES = "value_matches"

        fun fromJson(o: JSONObject?): TriggerExpect {
            if (o == null) return TriggerExpect()
            return TriggerExpect(
                op = o.optString("op", OP_TRUE).lowercase(),
                varName = o.optString("var", ""),
                value = o.optString("value", ""),
                regex = o.optString("regex", "")
            )
        }
    }
}

/** 一个触发器：API 返回 true（或 expect 命中）就排一张工作台工单。 */
data class TriggerSpec(
    val id: String,
    val api: String,
    val args: JSONObject = JSONObject(),
    val expect: TriggerExpect = TriggerExpect(),
    val pollSec: Int = 60,
    val action: String = AgentWorkBoard.ACTION_WAKE,
    val prompt: String = "",
    val cooldownSec: Long = 300L,
    val enabled: Boolean = true,
    val sessionId: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("api", api)
        put("args", args)
        put("expect", JSONObject().apply {
            put("op", expect.op)
            if (expect.varName.isNotBlank()) put("var", expect.varName)
            if (expect.value.isNotBlank()) put("value", expect.value)
            if (expect.regex.isNotBlank()) put("regex", expect.regex)
        })
        put("poll_sec", pollSec)
        put("action", action)
        put("prompt", prompt)
        put("cooldown_sec", cooldownSec)
        put("enabled", enabled)
        put("session_id", sessionId)
    }

    companion object {
        fun fromJson(o: JSONObject): TriggerSpec? {
            val id = o.optString("id", "").trim()
            val api = o.optString("api", "").trim()
            if (id.isBlank() || api.isBlank()) return null
            return TriggerSpec(
                id = id,
                api = api,
                args = o.optJSONObject("args") ?: JSONObject(),
                expect = TriggerExpect.fromJson(o.optJSONObject("expect")),
                pollSec = o.optInt("poll_sec", 60).coerceIn(5, 86_400),
                action = o.optString("action", AgentWorkBoard.ACTION_WAKE),
                prompt = o.optString("prompt", ""),
                cooldownSec = o.optLong("cooldown_sec", 300L).coerceIn(0L, 604_800L),
                enabled = o.optBoolean("enabled", true),
                sessionId = o.optString("session_id", "")
            )
        }

        fun load(file: File): TriggerSpec? = try {
            fromJson(JSONObject(file.readText(Charsets.UTF_8)))
        } catch (_: Exception) {
            null
        }
    }
}

/** 把 API 结果里的变量代进 prompt，例如「新版本 $ver 出现了」。 */
fun interpolate(text: String, vars: Map<String, String>): String {
    var out = text
    vars.forEach { (k, v) -> out = out.replace('$' + k, v) }
    return out
}
