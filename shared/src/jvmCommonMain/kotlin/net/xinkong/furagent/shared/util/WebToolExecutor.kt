package net.xinkong.furagent.shared.util

import org.json.JSONObject

/**
 * 双端共用的 web 工具执行体。
 *
 * 桌面端 WebTools 与安卓端 SystemTools.doWeb 之前各自解析同样的 op、
 * 做同样的参数裁剪，唯一差别只是把结果包成 ToolResult 还是普通字符串。
 * 这里只负责执行并返回原有契约字符串（失败以「失败：」开头），
 * 由各端决定怎么包装。
 */
object WebToolExecutor {

    suspend fun execute(args: JSONObject): String {
        return when (args.optString("op", "").lowercase()) {
            "search" -> {
                val query = args.optString("query", "").trim()
                val page = args.optInt("page", 1).coerceAtLeast(1)
                val engine = args.optString("engine", "").trim()
                WebSearchEngine.search(query, page, engine)
            }

            "fetch" -> {
                val url = args.optString("url", "").trim()
                val maxLength = args.optInt("max_length", 8000).coerceIn(500, 2_000_000)
                val selector = args.optString("selector", "").trim()
                WebSearchEngine.fetchContent(url, maxLength, selector)
            }

            "research" -> DeepResearch.run(args.optString("query", "").trim())

            else -> "失败：op 只能是 search / fetch / research"
        }
    }
}
