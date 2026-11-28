package net.xinkong.furagent.shared.tools

import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具 schema 的「分散注意力」压缩。
 *
 * 背景：agent loop 每轮都把完整 tools 数组重发给模型。100 个工具里常用的没几个，
 * 但每个工具的 description（有的上千字）+ 每个参数的 description 累积起来，
 * 每轮固定烧掉大几千 token，而且一轮对话要重发十几轮。
 *
 * 策略：常驻只给「工具名 + 参数名 + 类型 + enum + required」——足够 AI 正确填参；
 * 冗长的文字说明全部去掉，真需要细节时 AI 自己 tool_load(name) 拿完整定义。
 * tool_load 的数据源（ToolCatalog.renderToolDetail）不走这里，所以永远返回完整版。
 *
 * 按需加载的提示只在 system prompt 的 [Tool Discovery] 里说一次，不再往每个工具的
 * description 尾部拼一句——那个后缀会被所有工具继承并在每轮请求里重复发送。
 *
 * 白名单工具保留完整 schema：元工具本身要展示目录/协议，压缩会破坏功能。
 */
object ToolSchemaCompact {

    /** 这些工具常驻完整定义：压缩会破坏其协议展示或本就极短。 */
    val KEEP_FULL = setOf(
        "time", "calculate", "tool_search", "tool_load", "reexecute", "ask_user"
    )

    /**
     * 压缩一个完整的 function tool JSON（{"type":"function","function":{...}}）。
     * 非 function 结构、白名单工具原样返回。
     */
    fun compact(tool: JSONObject): JSONObject {
        val fn = tool.optJSONObject("function") ?: return tool
        val name = fn.optString("name", "")
        if (name.isBlank() || name in KEEP_FULL) return tool

        val shortDesc = firstSentence(fn.optString("description", ""), 100)
        val compactParams = compactParams(fn.optJSONObject("parameters"))

        return JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", name)
                put("description", shortDesc)
                if (compactParams != null) put("parameters", compactParams)
            })
        }
    }

    /** 压缩整个 tools 数组，返回新数组，不改入参。 */
    fun compactAll(tools: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            if (!t.has("function")) continue // 非 function 项不是工具定义，跳过
            out.put(compact(t))
        }
        return out
    }

    /** 取第一句，最多 maxChars 字符；去掉换行与多余空白。 */
    private fun firstSentence(text: String, maxChars: Int): String {
        if (text.isBlank()) return ""
        val flat = text.replace('\n', ' ').replace('\r', ' ').trim()
        // 在第一个句子边界截断，保证是一句完整的话。
        // 兼容英文句点+空格与中文句号——中文协议描述用「。」结尾，旧逻辑只认". "导致整段被硬砍到 maxChars 出现半句。
        // 只在「靠后」的句子边界收尾。原来用 10 作下界，像 "Text processing. op=..." 会在
        // 第一个短句就截断，把 op=参数说明全砍掉，模型常驻 schema 就看不到配套参数。
        val enEnd = flat.indexOf(". ")
        val zhEnd = flat.indexOf("。")
        val candidates = listOf(enEnd, zhEnd).filter { it in 60 until maxChars }
        val end = candidates.maxOrNull() ?: -1
        val sentence = if (end >= 0) flat.substring(0, end + 1) else flat
        return if (sentence.length <= maxChars) sentence else sentence.substring(0, maxChars).trimEnd() + "..."
    }

    /**
     * 参数 schema：保留每个参数的名字/type/enum/items/required，删掉 description。
     * enum 必须保留——AI 靠它知道可选值；items（数组元素类型）也保留。
     */
    private fun compactParams(params: JSONObject?): JSONObject? {
        if (params == null) return null
        val out = JSONObject()
        out.put("type", params.optString("type", "object"))

        val props = params.optJSONObject("properties")
        if (props != null) {
            val compactProps = JSONObject()
            for (key in props.keys()) {
                val p = props.optJSONObject(key) ?: continue
                val cp = JSONObject()
                val type = p.optString("type", "")
                if (type.isNotBlank()) cp.put("type", type)
                p.optJSONArray("enum")?.let { cp.put("enum", it) }
                // items 自身也可能是 object（如 write_file.files 的元素），
                // 必须递归保留其 properties，否则 AI 看不到 path/content/append 等子字段。
                p.optJSONObject("items")?.let { items ->
                    cp.put("items", compactParams(items) ?: JSONObject())
                }
                compactProps.put(key, cp)
            }
            out.put("properties", compactProps)
        }

        params.optJSONArray("required")?.let { out.put("required", it) }
        return out
    }
}
