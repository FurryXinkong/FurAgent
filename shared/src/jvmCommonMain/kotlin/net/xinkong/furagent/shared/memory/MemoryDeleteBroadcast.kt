package net.xinkong.furagent.shared.memory

import org.json.JSONArray
import org.json.JSONObject

/**
 * 记忆删除的即时广播契约。
 *
 * 为什么在墓碑之外还要这个：墓碑搭同步车，最快也要等下一轮 15s 自动同步；
 * 而用户删完记忆立刻 list，对端旧副本可能在这 15s 里又被拉回来。
 * 广播负责「在线端即时同步删」，墓碑负责「离线端上线后补删」，两者互补。
 *
 * 防回环：广播只在工具层删除（AI 主动删）之后发出；
 * HTTP 接收端直接调 MemoryStore.remove（不经过工具层），因此不会再次广播。
 */
object MemoryDeleteBroadcast {
    const val PATH = "/memory_delete"
    const val KEY_IDS = "ids"

    fun body(ids: Collection<String>): String = JSONObject().apply {
        put(KEY_IDS, JSONArray().apply { ids.forEach { put(it) } })
    }.toString()

    /** 解析失败返回空表，调用方按「无删除」处理，不能让坏包影响本地数据。 */
    fun parse(text: String): List<String> = try {
        val arr = JSONObject(text).optJSONArray(KEY_IDS) ?: return emptyList()
        (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { s -> s.isNotBlank() } }.distinct()
    } catch (_: Exception) {
        emptyList()
    }
}
