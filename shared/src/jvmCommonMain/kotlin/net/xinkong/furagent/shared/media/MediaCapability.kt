package net.xinkong.furagent.shared.media

import org.json.JSONArray
import org.json.JSONObject

/**
 * 单个云端能力的通用 HTTP 适配配置。
 *
 * TTS / ASR / OCR 共用同一套字段，避免每个能力各写一组 xxxUrl / xxxBody / xxxField。
 * provider=custom 时，url / method / headers / body / resultField 完整描述一次请求，
 * 由 [MediaTemplate] 做占位符替换，Java/OkHttp 执行，无需 Python 或外部脚本。
 */
data class MediaCapabilityConfig(
    /** 能力级开关；全局 enabled 关闭时一律不生效。 */
    val enabled: Boolean = true,
    /** deepseek | openai | custom。 */
    val provider: String = CloudMediaConfig.PROVIDER_DEEPSEEK,
    /** 该能力专用 Key，留空继承全局。 */
    val apiKey: String = "",
    /** 该能力专用基址，留空继承全局。 */
    val baseUrl: String = "",
    /** custom 完整 URL（支持占位符）。 */
    val url: String = "",
    /** POST / GET。 */
    val method: String = "POST",
    /** 请求头 JSON 字符串（支持占位符）。 */
    val headers: String = "",
    /** 请求体 JSON 字符串/模板（支持占位符）。 */
    val body: String = "",
    /** 响应里结果字段的点路径（支持数组下标）；留空 = 响应体即结果。 */
    val resultField: String = "",
    /** base64 | raw；raw 且字段值是 http(s) URL 时会二次下载。 */
    val encoding: String = CloudMediaConfig.ENCODING_BASE64,
    /** multipart 上传的文件字段名；留空 = 不发文件。 */
    val fileField: String = ""
) {
    fun sanitized(): MediaCapabilityConfig = copy(
        provider = provider.trim().lowercase().ifBlank { CloudMediaConfig.PROVIDER_DEEPSEEK },
        apiKey = apiKey.trim(),
        baseUrl = baseUrl.trim().trimEnd('/'),
        url = url.trim(),
        method = method.trim().uppercase().ifBlank { "POST" },
        headers = headers.trim(),
        body = body.trim(),
        resultField = resultField.trim(),
        encoding = encoding.trim().lowercase().ifBlank { CloudMediaConfig.ENCODING_BASE64 },
        fileField = fileField.trim()
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("provider", provider)
        put("apiKey", apiKey)
        put("baseUrl", baseUrl)
        put("url", url)
        put("method", method)
        put("headers", headers)
        put("body", body)
        put("resultField", resultField)
        put("encoding", encoding)
        put("fileField", fileField)
    }

    companion object {
        fun fromJson(o: JSONObject?): MediaCapabilityConfig {
            if (o == null) return MediaCapabilityConfig()
            return MediaCapabilityConfig(
                enabled = o.optBoolean("enabled", true),
                provider = o.optString("provider", CloudMediaConfig.PROVIDER_DEEPSEEK),
                apiKey = o.optString("apiKey", ""),
                baseUrl = o.optString("baseUrl", ""),
                url = o.optString("url", ""),
                method = o.optString("method", "POST"),
                headers = o.optString("headers", ""),
                body = o.optString("body", ""),
                resultField = o.optString("resultField", ""),
                encoding = o.optString("encoding", CloudMediaConfig.ENCODING_BASE64),
                fileField = o.optString("fileField", "")
            ).sanitized()
        }
    }
}

/**
 * custom 模板的纯逻辑：占位符替换 + 响应点路径取值。
 * 双端共用、无网络依赖，可独立单测。
 */
object MediaTemplate {
    /**
     * 替换 {{text}} {{voice}} {{format}} {{apiKey}} {{file}} {{filePath}}。
     * 文本类值做 JSON 字符串转义（不含两侧引号），可直接放进 JSON 模板的 "..." 里；
     * format 是枚举值（wav/pcm），原样替换。
     */
    fun fill(template: String, vars: Map<String, String>): String {
        var out = template
        for ((k, v) in vars) {
            out = out.replace("{{$k}}", if (k == "format") v else jsonEscaped(v))
        }
        return out
    }

    /** JSON 字符串转义（不含两侧引号），供模板占位符直接嵌入 "..." 内。 */
    fun jsonEscaped(s: String): String = JSONObject().put("v", s).toString()
        .removePrefix("{\"v\":\"").removeSuffix("\"}")

    /** 点路径取值，支持数组下标，如 data.0.audio / result.1。 */
    fun getByPath(root: Any?, path: String): Any? {
        var cur = root
        for (seg in path.trim().split('.')) {
            if (seg.isBlank()) continue
            cur = when (cur) {
                is JSONObject -> if (cur.has(seg)) cur.get(seg) else return null
                is JSONArray -> {
                    val i = seg.toIntOrNull() ?: return null
                    if (i in 0 until cur.length()) cur.get(i) else return null
                }
                else -> return null
            }
        }
        return cur
    }
}
