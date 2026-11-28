package net.xinkong.furagent.shared.superagent

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalTime

/** 平台能力注入：进程查询等无法在 shared 里直接实现的探测。 */
data class BuiltinApiContext(
    val processProbe: (String) -> Boolean = { false }
)

/** 内置 API 目录。返回 ok 表示调用成功，value 才是条件判定值。 */
object BuiltinApis {

    private const val MAX_FILE_CHARS = 2_000_000
    private const val MAX_HTTP_CHARS = 200_000

    fun names(): Set<String> = setOf(
        "GET_TXT", "FILE_EXISTS", "FILE_CONTAINS", "HTTP_GET",
        "PROCESS_RUNNING", "TIME_BETWEEN"
    )

    fun invoke(name: String, args: JSONObject, ctx: BuiltinApiContext): ApiResult = try {
        when (name) {
            "GET_TXT" -> getTxt(args)
            "FILE_EXISTS" -> {
                val f = File(args.optString("path", ""))
                ApiResult(true, f.isFile.toString())
            }
            "FILE_CONTAINS" -> fileContains(args)
            "HTTP_GET" -> httpGet(args)
            "PROCESS_RUNNING" -> {
                val keyword = args.optString("name", "").trim()
                if (keyword.isBlank()) ApiResult.error("PROCESS_RUNNING needs name")
                else ApiResult(true, ctx.processProbe(keyword).toString())
            }
            "TIME_BETWEEN" -> timeBetween(args)
            else -> ApiResult.error("unknown builtin API: $name")
        }
    } catch (e: Exception) {
        ApiResult.error(e.message ?: e.toString())
    }

    private fun getTxt(args: JSONObject): ApiResult {
        val path = args.optString("path", "")
        if (path.isBlank()) return ApiResult.error("GET_TXT needs path")
        val f = File(path)
        if (!f.isFile) return ApiResult.error("file not found: $path")
        val text = f.readText(Charsets.UTF_8).take(MAX_FILE_CHARS)
        val tail = args.optInt("tail", 1).coerceIn(1, 200)
        val lines = text.trimEnd().lineSequence().map { it.trimEnd() }.toList().takeLast(tail)
        val value = lines.joinToString("\n")
        val vars = mutableMapOf<String, String>()
        args.optJSONObject("vars")?.let { spec ->
            spec.keys().forEach { key ->
                val pattern = spec.optString(key, "")
                if (pattern.isBlank()) return@forEach
                val match = Regex(pattern).find(value)
                if (match != null) {
                    vars[key] = match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                        ?: match.value
                }
            }
        }
        return ApiResult(ok = true, value = value, vars = vars)
    }

    private fun fileContains(args: JSONObject): ApiResult {
        val path = args.optString("path", "")
        if (path.isBlank()) return ApiResult.error("FILE_CONTAINS needs path")
        val f = File(path)
        if (!f.isFile) return ApiResult.error("file not found: $path")
        val text = f.readText(Charsets.UTF_8).take(MAX_FILE_CHARS)
        val hit = when {
            args.optString("contains", "").isNotBlank() ->
                text.contains(args.optString("contains"))
            args.optString("regex", "").isNotBlank() ->
                runCatching { Regex(args.optString("regex")).containsMatchIn(text) }
                    .getOrDefault(false)
            else -> text.isNotBlank()
        }
        return ApiResult(true, hit.toString())
    }

    private fun httpGet(args: JSONObject): ApiResult {
        val url = args.optString("url", "")
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return ApiResult.error("HTTP_GET needs an http(s) url")
        }
        val timeout = args.optInt("timeout_sec", 10).coerceIn(1, 60) * 1000
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeout
        conn.readTimeout = timeout
        conn.requestMethod = "GET"
        return conn.inputStream.use { stream ->
            val text = stream.bufferedReader(Charsets.UTF_8).readText().take(MAX_HTTP_CHARS)
            ApiResult(true, text)
        }
    }

    private fun timeBetween(args: JSONObject): ApiResult {
        val raw = args.optString("window", "")
        val parts = raw.split("-")
        if (parts.size != 2) return ApiResult.error("TIME_BETWEEN needs window HH:mm-HH:mm")
        val start = LocalTime.parse(parts[0].trim())
        val end = LocalTime.parse(parts[1].trim())
        val now = LocalTime.now()
        val hit = if (start <= end) now in start..end else now >= start || now <= end
        return ApiResult(true, hit.toString())
    }
}
