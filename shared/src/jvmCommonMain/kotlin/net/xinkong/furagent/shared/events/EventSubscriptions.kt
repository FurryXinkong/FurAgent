package net.xinkong.furagent.shared.events

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 外部事件订阅端点（出站 webhook）配置。
 * 落盘 <configDir>/events.json，双端共用格式：
 * {
 *   "enabled": true,
 *   "endpoints": [
 *     {"url": "http://127.0.0.1:8766/furagent/event", "secret": "...", "events": ["task.completed"]}
 *   ]
 * }
 *
 * 只支持 http/https；secret 用于 HMAC-SHA256 签名，接收方可校验来源。
 */
data class EventEndpoint(
    val url: String,
    val secret: String = "",
    val events: List<String> = listOf("*"),
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("url", url)
        put("secret", secret)
        put("events", JSONArray(events))
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject): EventEndpoint? {
            val url = o.optString("url", "").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) return null
            val arr = o.optJSONArray("events")
            val events = (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optString(it) }
                .filter { it.isNotBlank() }.ifEmpty { listOf("*") }
            return EventEndpoint(
                url = url,
                secret = o.optString("secret", ""),
                events = events,
                enabled = o.optBoolean("enabled", true)
            )
        }
    }
}

data class EventSubscriptions(val enabled: Boolean, val endpoints: List<EventEndpoint>) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("endpoints", JSONArray(endpoints.map { it.toJson() }))
    }

    companion object {
        val DISABLED = EventSubscriptions(false, emptyList())

        fun load(file: File): EventSubscriptions = try {
            if (!file.isFile) DISABLED
            else {
                val o = JSONObject(file.readText(Charsets.UTF_8))
                val arr = o.optJSONArray("endpoints")
                val endpoints = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                    arr?.optJSONObject(i)?.let { EventEndpoint.fromJson(it) }
                }
                EventSubscriptions(o.optBoolean("enabled", endpoints.isNotEmpty()), endpoints)
            }
        } catch (_: Throwable) { DISABLED }

        fun save(file: File, config: EventSubscriptions): Boolean = try {
            file.parentFile?.mkdirs()
            file.writeText(config.toJson().toString(2), Charsets.UTF_8)
            true
        } catch (_: Throwable) { false }

        /** 幂等添加端点：同 url 已存在则覆盖。 */
        fun upsert(file: File, endpoint: EventEndpoint): Boolean {
            val cur = load(file)
            val next = cur.endpoints.filter { it.url != endpoint.url } + endpoint
            return save(file, EventSubscriptions(true, next))
        }

        fun remove(file: File, url: String): Boolean {
            val cur = load(file)
            return save(file, EventSubscriptions(cur.enabled, cur.endpoints.filter { it.url != url }))
        }
    }
}
