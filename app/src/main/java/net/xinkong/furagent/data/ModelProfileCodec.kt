package net.xinkong.furagent.data

import org.json.JSONObject

/**
 * [ModelProfile] 与 JSON 的双向映射（唯一真相源）。
 *
 * 这里保持显式类型安全，不做反射泛化。
 */
object ModelProfileCodec {

    fun decode(o: JSONObject, index: Int): ModelProfile = ModelProfile(
        id = o.optString("id", "profile_$index"),
        name = o.optString("name", "模型 $index"),
        apiKey = o.optString("apiKey", ""),
        baseUrl = o.optString("baseUrl", ""),
        model = o.optString("model", ""),
        isBuiltIn = o.optBoolean("isBuiltIn", false),
        supportsDisableThinking = o.optBoolean("supportsDisableThinking", true),
        supportsThinking = o.optBoolean("supportsThinking", true),
        supportsVision = o.optBoolean("supportsVision", true),
        temperature = o.optDouble("temperature", 0.1),
        kind = o.optString("kind", "chat").ifBlank { "chat" },
        protocol = o.optString("protocol", "openai").ifBlank { "openai" },
        balanceUrl = o.optString("balanceUrl", "")
    )

    fun encode(p: ModelProfile): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("apiKey", p.apiKey)
        put("baseUrl", p.baseUrl)
        put("model", p.model)
        put("isBuiltIn", p.isBuiltIn)
        put("supportsDisableThinking", p.supportsDisableThinking)
        put("supportsThinking", p.supportsThinking)
        put("supportsVision", p.supportsVision)
        put("temperature", p.temperature)
        put("kind", p.kind)
        put("protocol", p.protocol)
        put("balanceUrl", p.balanceUrl)
    }
}
