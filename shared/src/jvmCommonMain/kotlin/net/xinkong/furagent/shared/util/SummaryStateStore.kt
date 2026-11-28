package net.xinkong.furagent.shared.util

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 会话摘要的脏标记状态：sessionId -> [消息数, 最后一条消息时间]。
 *
 * 一端改了状态格式、另一端读不回来导致重复摘要或漏摘要。
 */
class SummaryStateStore(
    private val stateFile: File,
    private val logError: (String) -> Unit = {}
) {
    fun load(): MutableMap<String, LongArray> {
        val map = mutableMapOf<String, LongArray>()
        try {
            if (!stateFile.exists()) return map
            val o = JSONObject(stateFile.readText(Charsets.UTF_8))
            o.keys().forEach { k ->
                val arr = o.optJSONArray(k) ?: return@forEach
                if (arr.length() >= 2) {
                    map[k] = longArrayOf(arr.optLong(0), arr.optLong(1))
                }
            }
        } catch (e: Exception) {
            logError("读取摘要状态失败：${e.message}")
        }
        return map
    }

    fun save(map: Map<String, LongArray>) {
        try {
            val o = JSONObject()
            map.forEach { (k, v) ->
                o.put(k, JSONArray().apply { put(v[0]); put(v[1]) })
            }
            JsonFile.atomicWrite(stateFile, o.toString())
        } catch (e: Exception) {
            logError("保存摘要状态失败：${e.message}")
        }
    }
}
