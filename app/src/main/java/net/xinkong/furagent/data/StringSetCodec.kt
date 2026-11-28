package net.xinkong.furagent.data

/**
 * 「|」分隔的字符串集合编解码。
 *
 * disabled_tools / notify_tools / hidden_settings 等在 SharedPreferences 与
 * （如一端加 trim、一端不加）用户设置会静默丢失。集中到一处。
 *
 * 注意：分隔符必须保持「|」，否则老用户配置无法读取。
 */
object StringSetCodec {
    const val SEP = "|"

    fun decode(raw: String?): Set<String> =
        raw?.split(SEP)?.map { it.trim() }?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

    fun encode(values: Collection<String>): String =
        values.joinToString(SEP) { it.trim() }.let { if (it.isBlank()) "" else it }

    /** 从 JSONArray 解码（全量备份格式）。 */
    fun decodeJsonArray(arr: org.json.JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        val out = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    /** 编码为 JSONArray（全量备份格式）。 */
}
