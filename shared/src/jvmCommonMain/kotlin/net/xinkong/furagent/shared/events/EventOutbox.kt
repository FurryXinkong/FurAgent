package net.xinkong.furagent.shared.events

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 投递失败队列：JSONL 落盘，每行一条待重投事件。
 * secret 不落盘（AgentEventBus 配置里已有），重投时按 url 重新查配置。
 */
class EventOutbox(private val file: File) {
    data class Pending(
        val url: String,
        val payload: String,
        val attempts: Int,
        val nextAt: Long,
        val raw: JSONObject
    )

    @Synchronized
    fun append(url: String, payload: String, attempt: Int = 0, nextAt: Long = 0L) {
        val o = JSONObject().apply {
            put("url", url)
            put("payload", payload)
            put("attempts", attempt)
            put("next_at", nextAt)
        }
        file.parentFile?.mkdirs()
        file.appendText(o.toString() + "\n", Charsets.UTF_8)
    }

    @Synchronized
    fun readAll(): List<Pending> = try {
        if (!file.isFile) emptyList()
        else file.readLines(Charsets.UTF_8).mapNotNull { line ->
            try {
                val o = JSONObject(line)
                Pending(
                    url = o.optString("url", ""),
                    payload = o.optString("payload", ""),
                    attempts = o.optInt("attempts", 0),
                    nextAt = o.optLong("next_at", 0L),
                    raw = o
                ).takeIf { it.url.isNotBlank() && it.payload.isNotBlank() }
            } catch (_: Throwable) { null }
        }
    } catch (_: Throwable) { emptyList() }

    @Synchronized
    fun remove(pending: Pending) {
        val keep = readAllRaw().filter { o ->
            !(o.optString("url") == pending.url && o.optString("payload") == pending.payload)
        }
        rewrite(keep)
    }

    @Synchronized
    fun bump(pending: Pending, attempts: Int, nextAt: Long) {
        val next = readAllRaw().map { o ->
            if (o.optString("url") == pending.url && o.optString("payload") == pending.payload) {
                o.put("attempts", attempts).put("next_at", nextAt)
            } else o
        }
        rewrite(next)
    }

    @Synchronized
    fun clear() { if (file.isFile) file.writeText("", Charsets.UTF_8) }

    private fun readAllRaw(): List<JSONObject> = try {
        if (!file.isFile) emptyList()
        else file.readLines(Charsets.UTF_8).mapNotNull { line ->
            try { JSONObject(line) } catch (_: Throwable) { null }
        }
    } catch (_: Throwable) { emptyList() }

    private fun rewrite(items: List<JSONObject>) {
        file.parentFile?.mkdirs()
        val sb = StringBuilder()
        items.forEach { sb.append(it.toString()).append('\n') }
        file.writeText(sb.toString(), Charsets.UTF_8)
    }
}
