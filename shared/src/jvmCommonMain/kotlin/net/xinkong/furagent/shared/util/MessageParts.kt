package net.xinkong.furagent.shared.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenAI 风格消息 content 结构的统一遍历。
 *
 * token 统计与 Anthropic 协议转换都在解析同一套 content parts（text / image_url），
 */
object MessageParts {

    const val TYPE_TEXT = "text"
    const val TYPE_IMAGE_URL = "image_url"

    /** 纯字符串直接回调一次；数组逐 part 回调。 */
    inline fun forEachText(content: Any?, onText: (String) -> Unit) {
        when (content) {
            is String -> onText(content)
            is JSONArray -> {
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i) ?: continue
                    if (part.optString("type", "") == TYPE_TEXT) {
                        onText(part.optString("text", ""))
                    }
                }
            }
        }
    }

    /** 数组中每个 image_url part 回调其 data URL（非 data: 开头的为空串）。 */
    inline fun forEachImageUrl(content: Any?, onImage: (String) -> Unit) {
        if (content !is JSONArray) return
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i) ?: continue
            if (part.optString("type", "") != TYPE_IMAGE_URL) continue
            val url = part.optJSONObject(TYPE_IMAGE_URL)?.optString("url", "") ?: ""
            onImage(url)
        }
    }

    /** 消息中所有 tool_calls 的 function 对象。 */
    inline fun forEachToolCall(message: JSONObject, onFunction: (JSONObject) -> Unit) {
        val calls = message.optJSONArray("tool_calls") ?: return
        for (i in 0 until calls.length()) {
            val fn = calls.optJSONObject(i)?.optJSONObject("function") ?: continue
            onFunction(fn)
        }
    }
}
