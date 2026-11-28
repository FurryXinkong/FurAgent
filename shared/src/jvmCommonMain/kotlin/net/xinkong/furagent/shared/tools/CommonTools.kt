package net.xinkong.furagent.shared.tools

import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.util.ContentHandleStore
import net.xinkong.furagent.shared.util.DateFormats
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.collections.minus
import kotlin.collections.plus
import kotlin.collections.toList
import kotlin.math.*
import kotlin.minus
import kotlin.plus
import kotlin.sequences.minus
import kotlin.sequences.plus
import kotlin.sequences.toList
import kotlin.text.plus
import kotlin.text.toList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.toList

object CommonTools {

    private const val MAX_BINARY_FILE_SIZE = 10L * 1024 * 1024
    private const val MAX_TEXT_FILE_SIZE = 1L * 1024 * 1024
    private const val MAX_SLEEP_MS = 300_000L

    private const val SPILL_PREVIEW_LINES = 200

    private val SPILL_TOOLS = setOf(
        "list_files", "read_file",
        "execute_command", "web", "pytool_ds_web",
        "ui", "sub_session", "run_sub_session",
        "view_image", "screenshot", "document",
        // Android 上真正的大列表工具是 app / device（不是 apps / system）；
        // history 是 HistoryTools 入口，CommonTools.execute 返回 null，走不到 maybeSpill。
        "app", "device", "http_request"
    )

    private fun isSpillTool(name: String): Boolean =
        name in SPILL_TOOLS || ToolPrefixes.isMcp(name) || ToolPrefixes.isPytool(name)

    private val SPILL_FILE_MARKER = Regex("[/\\\\]temp[/\\\\]tool_[^/\\\\]+\\.txt$")

    /**
     * 读写失败时附带路径诊断，让 AI 能自助判断是路径写错、目标是目录、还是父目录不存在，
     * 而不是只看到一句「读取失败」。（host 的 Boolean 返回值不带原因，故这里从路径侧补信息。）
     */
    private suspend fun ioFail(prefix: String, path: String, host: ToolHost): ToolResult {
        val exists = host.exists(path)
        val isDir = if (exists) host.isDirectory(path) else false
        val parent = java.io.File(path).parentFile?.absolutePath ?: "(无父目录)"
        val parentExists = host.exists(parent)
        val hint = buildString {
            append("路径=$path")
            append("，存在=$exists")
            if (exists) append("，是目录=$isDir")
            append("，父目录=$parent（存在=$parentExists）")
        }
        return ToolResult.fail("$prefix（$hint）")
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private val httpClientByTimeout = ConcurrentHashMap<Int, OkHttpClient>()

    private fun getHttpClientForTimeout(timeoutSec: Int): OkHttpClient =
        httpClientByTimeout.getOrPut(timeoutSec) {
            httpClient.newBuilder()
                .connectTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                .build()
        }

    suspend fun execute(name: String, args: JSONObject, host: ToolHost): ToolResult? {
        val result = when (name) {
            "time" -> doTime(args, host)
            "calculate" -> doCalculate(args)
            "convert" -> doConvert(args)
            "statistics" -> doStatistics(args)
            "text" -> doText(args, host)
            "json" -> doJson(args)
            "hash" -> doHash(args, host)
            "list_files" -> doListFiles(args, host)
            "read_file" -> doReadFile(args, host)
            "write_file" -> doWriteFile(args, host)
            "http_request" -> doHttpRequest(args)
            "env_store" -> doEnvStore(args, host)
            "handle" -> doHandle(args)
            "sleep" -> doSleep(args)
            "chat_history_search" -> ToolResult.fail("chat_history_search 需要端侧上下文支持，当前执行环境未接入会话能力")
            "wait_sub_agents" -> ToolResult.fail("wait_sub_agents 需要端侧上下文支持，当前执行环境未接入子会话能力")
            "run_sub_session" -> ToolResult.fail("run_sub_session 需要端侧上下文支持，当前执行环境未接入子会话能力")
            "sub_session" -> ToolResult.fail("sub_session 需要端侧上下文支持，当前执行环境未接入子会话能力")
            else -> null
        } ?: return null

        return if (isSpillTool(name)) maybeSpill(name, args, result, host) else result
    }

    private suspend fun maybeSpill(
        toolName: String,
        args: JSONObject,
        result: ToolResult,
        host: ToolHost
    ): ToolResult {
        if (!result.success) return result

        if (toolName == "read_file") {
            val rawPath = args.optString("path", "")
            if (SPILL_FILE_MARKER.containsMatchIn(rawPath)) return result
        }
        // 任何工具读 temp 下的落盘文件都不再二次落盘。
        // 否则会出现套娃：read_file 读 tool_xxx.txt → 又超阈值 → 又落盘成
        // tool_read_file_yyy.txt，模型照着提示读，永远读不到正文。
        run {
            val p = args.optString("path", "")
            if (p.isNotEmpty() && SPILL_FILE_MARKER.containsMatchIn(p)) return result
            val ps = args.optJSONArray("paths")
            if (ps != null && ps.length() > 0) {
                var allSpill = true
                for (i in 0 until ps.length()) {
                    if (!SPILL_FILE_MARKER.containsMatchIn(ps.optString(i, ""))) {
                        allSpill = false
                        break
                    }
                }
                if (allSpill) return result
            }
        }

        val text = result.output
        // max_bytes 显式控制落盘阈值：
        //   不传（或传 0 / 负数）→ 无限制，永不落盘，全文直接返回
        //   传了正数 → 超过该字节数才落盘
        // 之前是写死 64KB，模型无法控制，大文件永远只能看到前 200 行。
        val maxBytes = args.optInt("max_bytes", 0)
        if (maxBytes <= 0) return result
        if (text.length > maxBytes) {
            // 直接落盘
        } else if (text.length * 4 <= maxBytes) {
            return result
        } else {
            if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return result
        }

        return try {
            // 优先用 host 提供的 temp 目录（trashDir 的上一级），避免 Android 上 "~"
            // 展开成 /sdcard 导致落到 /sdcard/.furagent/temp（隐藏目录用户看不见）。
            val trashDir = host.trashDir()
            val dir = if (trashDir != null) {
                File(trashDir).parentFile?.absolutePath
            } else {
                host.resolvePath("~/.furagent/temp")
            } ?: return result
            val stamp = DateFormats.formatFileTs()
            val filePath = "$dir/tool_${toolName}_$stamp.txt"
            if (!host.ensureParentDir(filePath)) return result
            if (!host.writeTextFile(filePath, text)) return result

            val preview = text.lineSequence().take(SPILL_PREVIEW_LINES).joinToString("\n")
            val totalLines = text.count { it == '\n' } + if (text.endsWith("\n")) 0 else 1
            val totalKb = text.length / 1024

            val summary = buildString {
                append("【结果过大，已落盘】共 $totalLines 行 / ${totalKb}KB，")
                append("上下文只保留前 $SPILL_PREVIEW_LINES 行。\n")
                append("要看全文：read_file(path=\"$filePath\", offset=1, limit=200)\n")
                append("要直接拿全文：重调原工具并传 max_bytes=0（无限制）\n")
                append("---- 前 $SPILL_PREVIEW_LINES 行预览 ----\n")
                append(preview)
            }
            ToolResult.ok(summary)
        } catch (_: Exception) {
            result
        }
    }

    private fun doTime(args: JSONObject, host: ToolHost): ToolResult {
        return when (val op = args.optString("op", "now").lowercase(Locale.ROOT)) {
            "now" -> {
                val now = host.now()
                val sdf = DateFormats.dateTimeWeekdayFormatter()
                val tz = TimeZone.getDefault()
                ToolResult.ok(
                    buildString {
                        append("当前时间：").append(sdf.format(Date(now))).append("\n")
                        append("时区：").append(tz.id).append("\n")
                        append("时间戳（毫秒）：").append(now)
                    }
                )
            }
            "diff", "add", "info" -> doTimeDateOp(op, args)
            "to_date", "to_timestamp" -> doTimeTimestampOp(op, args)
            else -> ToolResult.fail("op 只能是 now / diff / add / info / to_date / to_timestamp")
        }
    }

    private fun parseDate(s: String): Date? {
        val sdf1 = DateFormats.dateFormatter()
        val sdf2 = DateFormats.dateTimeFormatter()
        return try {
            sdf2.parse(s) ?: sdf1.parse(s)
        } catch (_: Exception) {
            try { sdf1.parse(s) } catch (_: Exception) { null }
        }
    }

    private fun doTimeDateOp(op: String, args: JSONObject): ToolResult {
        val date1Str = args.optString("date1", "").trim()
        if (date1Str.isBlank()) return ToolResult.fail("未提供 date1")

        return when (op) {
            "diff" -> {
                val d2 = args.optString("date2", "").trim()
                if (d2.isBlank()) return ToolResult.fail("diff 模式需要 date2")
                val a = parseDate(date1Str) ?: return ToolResult.fail("无法解析 $date1Str")
                val b = parseDate(d2) ?: return ToolResult.fail("无法解析 $d2")
                val diffMs = kotlin.math.abs(b.time - a.time)
                ToolResult.ok(
                    "$date1Str 与 $d2 相差：\n" +
                            "- ${diffMs / 86_400_000L} 天\n" +
                            "- ${diffMs / 3_600_000L} 小时\n" +
                            "- ${diffMs / 60_000L} 分钟"
                )
            }
            "add" -> {
                val days = args.optInt("days", 0)
                val a = parseDate(date1Str) ?: return ToolResult.fail("无法解析 $date1Str")
                val cal = Calendar.getInstance().apply {
                    time = a
                    add(Calendar.DAY_OF_YEAR, days)
                }
                val df = DateFormats.dateWeekdayFormatter()
                ToolResult.ok("$date1Str 加 $days 天 = ${df.format(cal.time)}")
            }
            "info" -> {
                val a = parseDate(date1Str) ?: return ToolResult.fail("无法解析 $date1Str")
                val df = DateFormats.dateTimeWeekdayCNFormatter()
                val dayOfYear = SimpleDateFormat("D", Locale.getDefault()).format(a)
                val weekOfYear = SimpleDateFormat("w", Locale.getDefault()).format(a)
                ToolResult.ok("日期：${df.format(a)}\n年内第 $dayOfYear 天\n年内第 $weekOfYear 周")
            }
            else -> ToolResult.fail("不支持的日期操作：$op")
        }
    }

    private fun doTimeTimestampOp(op: String, args: JSONObject): ToolResult {
        val value = args.optString("value", "").trim()
        if (value.isBlank()) return ToolResult.fail("未提供 value")
        val sdf = DateFormats.dateTimeFormatter()
        sdf.timeZone = TimeZone.getDefault()

        return when (op) {
            "to_date" -> {
                val ts = value.toLongOrNull() ?: return ToolResult.fail("无法解析时间戳 $value")
                val ms = if (value.length >= 13) ts else ts * 1000L
                ToolResult.ok("时间戳 $value → ${sdf.format(Date(ms))}\n（时区：${TimeZone.getDefault().id}）")
            }
            "to_timestamp" -> {
                val d = try { sdf.parse(value) } catch (_: Exception) { null }
                    ?: return ToolResult.fail("无法解析日期 $value，请用 yyyy-MM-dd HH:mm:ss")
                ToolResult.ok("日期 $value →\n秒：${d.time / 1000}\n毫秒：${d.time}")
            }
            else -> ToolResult.fail("不支持的操作：$op")
        }
    }

    private fun doCalculate(args: JSONObject): ToolResult {
        val type = args.optString("type", "expr").lowercase(Locale.ROOT)
        return when (type) {
            "expr" -> doCalcExpr(args)
            "random" -> doCalcRandom(args)
            else -> ToolResult.fail("type 只能是 expr 或 random")
        }
    }

    private fun doCalcExpr(args: JSONObject): ToolResult {
        val rawExpr = args.optString("expression", "").trim()
        if (rawExpr.isBlank()) return ToolResult.fail("未提供 expression")
        val precision = args.optInt("precision", 10).coerceIn(0, 30)

        val exprs = rawExpr.split('\n', ';').map { it.trim() }.filter { it.isNotBlank() }
        if (exprs.isEmpty()) return ToolResult.fail("未提供有效表达式")

        val sb = StringBuilder()
        for (e in exprs) {
            try {
                val v = evalBigDecimalExpr(e)
                sb.append("$e = ${formatBigDecimal(v, precision)}\n")
            } catch (ex: Exception) {
                sb.append("$e = [错误：${ex.message}]\n")
            }
        }
        return ToolResult.ok(sb.toString().trim())
    }

    private fun doCalcRandom(args: JSONObject): ToolResult {
        val randomType = args.optString("random_type", "int").lowercase(Locale.ROOT)
        return try {
            when (randomType) {
                "int" -> {
                    val min = args.optInt("min", 0)
                    val max = args.optInt("max", 100)
                    if (min > max) return ToolResult.fail("min 不能大于 max")
                    ToolResult.ok("随机整数（$min..$max）：${(min..max).random()}")
                }
                "float" -> {
                    val min = args.optDouble("min", 0.0)
                    val max = args.optDouble("max", 1.0)
                    if (min >= max) return ToolResult.fail("min 必须小于 max")
                    ToolResult.ok("随机小数（$min..$max）：${formatDouble(min + Math.random() * (max - min))}")
                }
                "string" -> {
                    val len = args.optInt("length", 16).coerceIn(1, 4096)
                    val charset = args.optString("charset", "alnum").lowercase(Locale.ROOT)
                    val chars = when (charset) {
                        "alpha" -> "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                        "digit" -> "0123456789"
                        "hex" -> "0123456789abcdef"
                        else -> "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
                    }
                    val sb = StringBuilder()
                    repeat(len) { sb.append(chars.random()) }
                    ToolResult.ok("随机字符串（长度 $len，字符集 $charset）：\n$sb")
                }
                "uuid" -> ToolResult.ok("UUID：${UUID.randomUUID()}")
                "choice" -> {
                    val optionsRaw = args.optString("options", "").trim()
                    if (optionsRaw.isBlank()) return ToolResult.fail("choice 模式需要 options")
                    val opts = optionsRaw.split(',', '，', '|').map { it.trim() }.filter { it.isNotBlank() }
                    if (opts.isEmpty()) return ToolResult.fail("options 为空")
                    ToolResult.ok("从 ${opts.size} 个选项中随机选出：${opts.random()}")
                }
                else -> ToolResult.fail("不支持的 random_type：$randomType")
            }
        } catch (e: Exception) {
            ToolResult.fail("生成失败：${e.message}")
        }
    }

    private fun formatBigDecimal(v: BigDecimal, precision: Int): String {
        if (v.compareTo(BigDecimal.ZERO) == 0) return "0"
        val stripped = v.stripTrailingZeros()
        if (stripped.scale() <= 0) return stripped.toBigInteger().toString()
        val target = stripped.setScale(
            maxOf(precision, stripped.scale()),
            RoundingMode.HALF_UP
        )
        var s = target.toPlainString()
        if (s.contains('.')) s = s.trimEnd('0').trimEnd('.')
        return if (s.isEmpty() || s == "-") "0" else s
    }

    private fun evalBigDecimalExpr(expr: String): BigDecimal {
        class Parser(val s: String) {
            var i = 0
            fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

            fun parseExpr(): BigDecimal {
                var v = parseTerm()
                while (true) {
                    ws(); if (i >= s.length) break
                    when (s[i]) {
                        '+' -> { i++; v = v.add(parseTerm()) }
                        '-' -> { i++; v = v.subtract(parseTerm()) }
                        else -> break
                    }
                }
                return v
            }

            fun parseTerm(): BigDecimal {
                var v = parseUnary()
                while (true) {
                    ws(); if (i >= s.length) break
                    when (s[i]) {
                        '*' -> { i++; v = v.multiply(parseUnary()) }
                        '/' -> {
                            i++
                            val r = parseUnary()
                            if (r.compareTo(BigDecimal.ZERO) == 0) throw ArithmeticException("除数为零")
                            v = v.divide(r, 30, RoundingMode.HALF_UP)
                        }
                        '%' -> {
                            i++
                            val r = parseUnary()
                            if (r.compareTo(BigDecimal.ZERO) == 0) throw ArithmeticException("取模除数为零")
                            v = v.remainder(r)
                        }
                        else -> break
                    }
                }
                return v
            }

            fun parseUnary(): BigDecimal {
                ws()
                if (i < s.length && s[i] == '-') { i++; return parseUnary().negate() }
                if (i < s.length && s[i] == '+') { i++; return parseUnary() }
                return parsePow()
            }

            fun parsePow(): BigDecimal {
                val base = parsePrimary()
                ws()
                if (i < s.length && s[i] == '^') {
                    i++
                    val exp = parsePow()
                    val expInt = try { exp.intValueExact() } catch (_: Exception) { null }
                    return if (expInt != null && expInt in 0..10000) base.pow(expInt)
                    else BigDecimal(base.toDouble().pow(exp.toDouble()))
                }
                return base
            }

            fun parsePrimary(): BigDecimal {
                ws()
                if (i < s.length && s[i] == '(') {
                    i++
                    val v = parseExpr()
                    ws()
                    if (i >= s.length || s[i] != ')') throw IllegalArgumentException("缺少右括号")
                    i++
                    ws()
                    if (i < s.length && s[i] == '%') {
                        val save = i
                        i++
                        ws()
                        if (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == '(')) {
                            throw IllegalArgumentException(
                                "'%' 是百分号后缀（如 50% = 0.5），不是取模运算符。" +
                                        "取模请写成 x - (x / y) * y"
                            )
                        }
                        i = save + 1
                        return v.divide(BigDecimal(100), 30, RoundingMode.HALF_UP)
                    }
                    return v
                }

                if (i < s.length && (s[i].isDigit() || s[i] == '.')) {
                    val start = i
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                    if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                        val save = i
                        i++
                        if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                        var hasDigit = false
                        while (i < s.length && s[i].isDigit()) { i++; hasDigit = true }
                        if (!hasDigit) i = save
                    }
                    val numStr = s.substring(start, i)
                    var v = try { BigDecimal(numStr) }
                    catch (e: Exception) { throw IllegalArgumentException("无效数字 $numStr") }
                    ws()
                    if (i < s.length && s[i] == '%') {
                        val save = i
                        i++
                        ws()
                        if (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == '(')) {
                            throw IllegalArgumentException(
                                "'$numStr%' 后面跟了数字/括号，" +
                                        "'%' 在 FurAgent 中是百分号后缀（如 50% = 0.5），" +
                                        "不是取模运算符。取模请写成 x - (x / y) * y"
                            )
                        }
                        i = save + 1
                        v = v.divide(BigDecimal(100), 30, RoundingMode.HALF_UP)
                    }
                    return v
                }

                if (i < s.length && (s[i].isLetter() || s[i] == '_')) {
                    val start = i
                    while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                    val name = s.substring(start, i).lowercase()
                    ws()
                    if (i < s.length && s[i] == '(') {
                        i++
                        val arg = parseExpr()
                        ws()
                        if (i >= s.length || s[i] != ')') {
                            throw IllegalArgumentException("函数 $name 缺少右括号")
                        }
                        i++
                        return applyFunction(name, arg)
                    }
                    return when (name) {
                        "pi", "π" -> BigDecimal(Math.PI)
                        "e" -> BigDecimal(Math.E)
                        else -> throw IllegalArgumentException("未知标识符：$name")
                    }
                }

                throw IllegalArgumentException("位置 $i 处无法解析")
            }

            fun applyFunction(name: String, arg: BigDecimal): BigDecimal {
                val d = arg.toDouble()
                return when (name) {
                    "sqrt" -> {
                        if (arg < BigDecimal.ZERO) throw ArithmeticException("sqrt 参数不能为负")
                        BigDecimal(sqrt(d))
                    }
                    "abs" -> arg.abs()
                    "sin" -> BigDecimal(sin(Math.toRadians(d)))
                    "cos" -> BigDecimal(cos(Math.toRadians(d)))
                    "tan" -> BigDecimal(tan(Math.toRadians(d)))
                    "asin" -> BigDecimal(Math.toDegrees(asin(d)))
                    "acos" -> BigDecimal(Math.toDegrees(acos(d)))
                    "atan" -> BigDecimal(Math.toDegrees(atan(d)))
                    "ln" -> BigDecimal(ln(d))
                    "log" -> BigDecimal(log10(d))
                    "exp" -> BigDecimal(exp(d))
                    "floor" -> arg.setScale(0, RoundingMode.FLOOR)
                    "ceil" -> arg.setScale(0, RoundingMode.CEILING)
                    "round" -> arg.setScale(0, RoundingMode.HALF_UP)
                    else -> throw IllegalArgumentException("未知函数：$name")
                }
            }
        }

        val p = Parser(expr)
        val v = p.parseExpr()
        p.ws()
        if (p.i < expr.length) {
            throw IllegalArgumentException("位置 ${p.i} 处有意外字符 '${expr[p.i]}'")
        }
        return v
    }

    private fun formatDouble(v: Double): String {
        if (v.isNaN() || v.isInfinite()) return v.toString()
        if (v == v.toLong().toDouble() && kotlin.math.abs(v) < 1e15) return v.toLong().toString()
        val s = String.format(Locale.US, "%.10f", v).trimEnd('0').trimEnd('.')
        return s.ifEmpty { "0" }
    }

    private fun doConvert(args: JSONObject): ToolResult {
        val type = args.optString("type", "").lowercase(Locale.ROOT)
        return when (type) {
            "unit" -> doConvertUnit(args)
            "base" -> doConvertBase(args)
            "color" -> doConvertColor(args)
            else -> ToolResult.fail("type 只能是 unit / base / color")
        }
    }

    private fun doConvertUnit(args: JSONObject): ToolResult {
        val value = args.optString("value", "").trim().toDoubleOrNull()
            ?: return ToolResult.fail("value 必须是数字")
        val from = args.optString("from", "").trim()
        val to = args.optString("to", "").trim()
        if (from.isBlank() || to.isBlank()) return ToolResult.fail("需提供 from 和 to")

        val tempAliases = mapOf(
            "c" to "C", "°c" to "C", "摄氏度" to "C", "摄氏" to "C",
            "f" to "F", "°f" to "F", "华氏度" to "F", "华氏" to "F",
            "k" to "K", "开尔文" to "K", "开氏度" to "K"
        )
        val fromT = tempAliases[from.lowercase()]
        val toT = tempAliases[to.lowercase()]
        if (fromT != null || toT != null) {
            if (fromT == null || toT == null) return ToolResult.fail("温度单位必须都是 C/F/K")
            val c = when (fromT) {
                "C" -> value
                "F" -> (value - 32) * 5.0 / 9.0
                "K" -> value - 273.15
                else -> value
            }
            val result = when (toT) {
                "C" -> c
                "F" -> c * 9.0 / 5.0 + 32
                "K" -> c + 273.15
                else -> c
            }
            return ToolResult.ok("${formatDouble(value)} °$fromT = ${formatDouble(result)} °$toT")
        }

        data class U(val category: String, val factor: Double)
        val units = mapOf(
            "m" to U("length", 1.0), "米" to U("length", 1.0),
            "km" to U("length", 1000.0), "千米" to U("length", 1000.0), "公里" to U("length", 1000.0),
            "cm" to U("length", 0.01), "厘米" to U("length", 0.01),
            "mm" to U("length", 0.001), "毫米" to U("length", 0.001),
            "um" to U("length", 1e-6), "μm" to U("length", 1e-6), "微米" to U("length", 1e-6),
            "nm" to U("length", 1e-9), "纳米" to U("length", 1e-9),
            "mile" to U("length", 1609.344), "mi" to U("length", 1609.344), "英里" to U("length", 1609.344),
            "yard" to U("length", 0.9144), "yd" to U("length", 0.9144), "码" to U("length", 0.9144),
            "foot" to U("length", 0.3048), "ft" to U("length", 0.3048), "英尺" to U("length", 0.3048),
            "inch" to U("length", 0.0254), "in" to U("length", 0.0254), "英寸" to U("length", 0.0254),
            "kg" to U("weight", 1.0), "千克" to U("weight", 1.0), "公斤" to U("weight", 1.0),
            "g" to U("weight", 0.001), "克" to U("weight", 0.001),
            "mg" to U("weight", 1e-6), "毫克" to U("weight", 1e-6),
            "ton" to U("weight", 1000.0), "t" to U("weight", 1000.0), "吨" to U("weight", 1000.0),
            "jin" to U("weight", 0.5), "斤" to U("weight", 0.5),
            "liang" to U("weight", 0.05), "两" to U("weight", 0.05),
            "lb" to U("weight", 0.45359237), "磅" to U("weight", 0.45359237),
            "oz" to U("weight", 0.028349523125), "盎司" to U("weight", 0.028349523125),
            "b" to U("storage", 1.0), "byte" to U("storage", 1.0), "字节" to U("storage", 1.0),
            "kb" to U("storage", 1024.0), "千字节" to U("storage", 1024.0),
            "mb" to U("storage", 1048576.0), "兆字节" to U("storage", 1048576.0),
            "gb" to U("storage", 1073741824.0), "吉字节" to U("storage", 1073741824.0),
            "tb" to U("storage", 1099511627776.0), "太字节" to U("storage", 1099511627776.0),
            "s" to U("time", 1.0), "sec" to U("time", 1.0), "秒" to U("time", 1.0),
            "ms" to U("time", 0.001), "毫秒" to U("time", 0.001),
            "min" to U("time", 60.0), "分钟" to U("time", 60.0),
            "h" to U("time", 3600.0), "hr" to U("time", 3600.0), "hour" to U("time", 3600.0), "小时" to U("time", 3600.0),
            "d" to U("time", 86400.0), "day" to U("time", 86400.0), "天" to U("time", 86400.0),
            "week" to U("time", 604800.0), "周" to U("time", 604800.0),
            "m2" to U("area", 1.0), "平方米" to U("area", 1.0),
            "km2" to U("area", 1e6), "平方千米" to U("area", 1e6), "平方公里" to U("area", 1e6),
            "cm2" to U("area", 1e-4), "平方厘米" to U("area", 1e-4),
            "mu" to U("area", 666.6667), "亩" to U("area", 666.6667),
            "ha" to U("area", 10000.0), "公顷" to U("area", 10000.0)
        )

        val fromU = units[from.lowercase()] ?: return ToolResult.fail("未知单位 $from")
        val toU = units[to.lowercase()] ?: return ToolResult.fail("未知单位 $to")
        if (fromU.category != toU.category) {
            return ToolResult.fail("$from 和 $to 不属于同一类别（${fromU.category} vs ${toU.category}）")
        }
        val baseValue = value * fromU.factor
        val result = baseValue / toU.factor
        return ToolResult.ok("${formatDouble(value)} $from = ${formatDouble(result)} $to")
    }

    private fun doConvertBase(args: JSONObject): ToolResult {
        val raw = args.optString("value", "").trim()
        var fromBase = args.optInt("from_base", -1)
        var toBase = args.optInt("to_base", -1)
        if (raw.isBlank()) return ToolResult.fail("未提供 value")

        var v = raw
        if (fromBase !in 2..36) {
            when {
                v.startsWith("0x", true) -> { fromBase = 16; v = v.substring(2) }
                v.startsWith("0b", true) -> { fromBase = 2; v = v.substring(2) }
                v.startsWith("0o", true) -> { fromBase = 8; v = v.substring(2) }
                else -> fromBase = 10
            }
        }
        if (toBase !in 2..36) toBase = 10

        return try {
            val big = BigInteger(v.replace(" ", "").replace("_", ""), fromBase)
            val result = big.toString(toBase).uppercase(Locale.ROOT)
            val prefix = when (toBase) { 2 -> "0b"; 8 -> "0o"; 16 -> "0x"; else -> "" }
            if (prefix.isNotBlank()) {
                ToolResult.ok("$fromBase 进制的 $raw = $toBase 进制的 $result\n带前缀：${prefix}${result.lowercase()}")
            } else {
                ToolResult.ok("$fromBase 进制的 $raw = $toBase 进制的 $result")
            }
        } catch (e: Exception) {
            ToolResult.fail("无法解析 $raw 为 $fromBase 进制（${e.message}）")
        }
    }

    private fun doConvertColor(args: JSONObject): ToolResult {
        val input = args.optString("input", "").trim()
        if (input.isBlank()) return ToolResult.fail("未提供 input")
        val rgb = parseColorInput(input) ?: return ToolResult.fail("无法解析颜色：$input")
        val (r, g, b) = rgb
        val hex = String.format(Locale.US, "#%02X%02X%02X", r, g, b)
        val (h, s, l) = rgbToHsl(r, g, b)
        return ToolResult.ok(
            buildString {
                append("输入：$input\n")
                append("HEX：$hex\n")
                append("RGB：rgb($r, $g, $b)\n")
                append("HSL：hsl(${h.toInt()}, ${(s * 100).toInt()}%, ${(l * 100).toInt()}%)\n")
                append("Android：0xFF${String.format(Locale.US, "%02X%02X%02X", r, g, b)}")
            }
        )
    }

    private fun parseColorInput(input: String): Triple<Int, Int, Int>? {
        val t = input.trim()
        if (t.startsWith("#")) {
            val hex = t.substring(1)
            return try {
                when (hex.length) {
                    3 -> Triple(
                        hex[0].toString().repeat(2).toInt(16),
                        hex[1].toString().repeat(2).toInt(16),
                        hex[2].toString().repeat(2).toInt(16)
                    )
                    6 -> Triple(
                        hex.substring(0, 2).toInt(16),
                        hex.substring(2, 4).toInt(16),
                        hex.substring(4, 6).toInt(16)
                    )
                    8 -> Triple(
                        hex.substring(2, 4).toInt(16),
                        hex.substring(4, 6).toInt(16),
                        hex.substring(6, 8).toInt(16)
                    )
                    else -> null
                }
            } catch (_: Exception) { null }
        }
        val rgbMatch = Regex("""rgb\s*\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*\)""", RegexOption.IGNORE_CASE)
            .matchEntire(t)
        if (rgbMatch != null) {
            return try {
                Triple(
                    rgbMatch.groupValues[1].toInt().coerceIn(0, 255),
                    rgbMatch.groupValues[2].toInt().coerceIn(0, 255),
                    rgbMatch.groupValues[3].toInt().coerceIn(0, 255)
                )
            } catch (_: Exception) { null }
        }
        return null
    }

    private fun rgbToHsl(r: Int, g: Int, b: Int): Triple<Float, Float, Float> {
        val rf = r / 255f; val gf = g / 255f; val bf = b / 255f
        val max = maxOf(rf, gf, bf); val min = minOf(rf, gf, bf)
        val l = (max + min) / 2f
        if (max == min) return Triple(0f, 0f, l)
        val d = max - min
        val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
        val h = when (max) {
            rf -> ((gf - bf) / d + (if (gf < bf) 6f else 0f)) * 60f
            gf -> ((bf - rf) / d + 2f) * 60f
            else -> ((rf - gf) / d + 4f) * 60f
        }
        return Triple(h, s, l)
    }

    private fun doStatistics(args: JSONObject): ToolResult {
        val raw = args.optString("numbers", "").trim()
        val jsonArrayStr = args.optString("json_array", "").trim()
        val field = args.optString("field", "").trim()

        val nums = mutableListOf<Double>()

        if (jsonArrayStr.isNotBlank() && field.isNotBlank()) {
            try {
                val arr = JSONArray(jsonArrayStr)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null) {
                        val v = obj.optDouble(field, Double.NaN)
                        if (!v.isNaN()) nums.add(v)
                    }
                }
            } catch (e: Exception) {
                return ToolResult.fail("JSON 解析失败：${e.message}")
            }
        } else if (raw.isNotBlank()) {
            val parts = raw.split(',', ' ', '\n', '\t', ';').map { it.trim() }.filter { it.isNotBlank() }
            val parsed = parts.mapNotNull { try { it.toDouble() } catch (_: Exception) { null } }
            if (parsed.size != parts.size) return ToolResult.fail("部分项不是数字（${parts.size - parsed.size} 项无效）")
            nums.addAll(parsed)
        } else {
            return ToolResult.fail("需要提供 numbers 或 json_array+field")
        }

        if (nums.isEmpty()) return ToolResult.fail("没有有效数字")

        val count = nums.size
        val sum = nums.sum()
        val mean = sum / count
        val sorted = nums.sorted()
        val median = if (count % 2 == 1) sorted[count / 2]
        else (sorted[count / 2 - 1] + sorted[count / 2]) / 2.0
        val min = sorted.first()
        val max = sorted.last()
        val range = max - min
        val variance = if (count > 1) nums.sumOf { (it - mean) * (it - mean) } / (count - 1) else 0.0
        val stddev = sqrt(variance)

        return ToolResult.ok(
            buildString {
                append("个数：$count\n")
                append("总和：${formatDouble(sum)}\n")
                append("均值：${formatDouble(mean)}\n")
                append("中位数：${formatDouble(median)}\n")
                append("最小：${formatDouble(min)}\n")
                append("最大：${formatDouble(max)}\n")
                append("极差：${formatDouble(range)}\n")
                append("样本方差：${formatDouble(variance)}\n")
                append("样本标准差：${formatDouble(stddev)}")
            }
        )
    }

    private suspend fun doText(args: JSONObject, host: ToolHost): ToolResult {
        val op = args.optString("op", "").lowercase(Locale.ROOT)
        return when (op) {
            "regex" -> doTextRegex(args)
            "diff" -> doTextDiffFiles(args, host) ?: doTextDiff(args)
            "url_encode" -> doUrlCodec(args, encode = true)
            "url_decode" -> doUrlCodec(args, encode = false)
            "batch_replace" -> doBatchReplace(args, host)
            else -> ToolResult.fail("op 只能是 regex / diff / url_encode / url_decode / batch_replace")
        }
    }

    /** batch_replace 的预览结果，供端侧在真正写入前弹确认。 */
    data class BatchReplacePreview(
        val matchedFiles: List<String>,
        val totalMatches: Int,
        val sample: String
    )

    /**
     * 预览 text op=batch_replace 将要改动哪些文件（不写盘）。
     * 双端分发层在 requireConfirmWrite 时调用它，把命中清单展示给用户确认，
     * 堵住"批量替换绕过写确认"的口子。非 batch_replace 返回 null。
     */
    fun previewBatchReplace(args: JSONObject, host: ToolHost): BatchReplacePreview? {
        if (args.optString("op", "").trim().lowercase(Locale.ROOT) != "batch_replace") return null
        val dirRaw = args.optString("dir", "").trim()
        if (dirRaw.isBlank()) return null
        val dir = host.resolvePath(dirRaw) ?: return null
        val pattern = args.optString("pattern", "").trim()
        if (pattern.isBlank()) return null
        val regex = try { Regex(pattern) } catch (_: Exception) { return null }
        val replacement = args.optString("replacement", "")
        val glob = args.optString("glob", "*").trim()
        val globRegex = BatchTargets.globToRegex(glob)

        val matched = ArrayList<String>()
        var total = 0
        val sampleSb = StringBuilder()
        try {
            java.io.File(dir).walkTopDown().maxDepth(15).forEach { f ->
                if (!f.isFile || (globRegex != null && !globRegex.matches(f.name))) return@forEach
                try {
                    val text = f.readText(Charsets.UTF_8)
                    val n = regex.findAll(text).count()
                    if (n > 0) {
                        matched.add(f.absolutePath)
                        total += n
                        if (sampleSb.lines().size < 8) {
                            val firstOld = regex.find(text)?.value ?: ""
                            sampleSb.append("· ${f.name}（$n 处）: ")
                                .append(firstOld.take(60))
                                .append(" → ").append(replacement.take(60)).append('\n')
                        }
                    }
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { return null }
        if (matched.isEmpty()) return null
        return BatchReplacePreview(matched, total, sampleSb.toString().trim())
    }

    private suspend fun doBatchReplace(args: JSONObject, host: ToolHost): ToolResult {
        val dirRaw = args.optString("dir", "").trim()
        if (dirRaw.isBlank()) return ToolResult.fail("未提供 dir")
        val dir = host.resolvePath(dirRaw) ?: return ToolResult.fail("路径无效或为空：$dirRaw")
        val pattern = args.optString("pattern", "").trim()
        if (pattern.isBlank()) return ToolResult.fail("未提供 pattern")
        val replacement = args.optString("replacement", "")
        val glob = args.optString("glob", "*").trim()

        val regex = try { Regex(pattern) } catch (e: Exception) {
            return ToolResult.fail("正则语法错误：${e.message}")
        }

        var filesChanged = 0
        var totalReplacements = 0
        var failedFiles = 0
        val details = StringBuilder()

        // glob 改成 Regex 匹配，之前 "*" -> "" 加 contains 会误匹配 foo.kt.bak。
        // 与 ToolCodeNav.buildNameMatcher 语义一致。
        val globRegex: Regex? = if (glob.isBlank() || glob == "*") null else {
            val sb = StringBuilder()
            for (c in glob) {
                when (c) {
                    '*' -> sb.append(".*")
                    '?' -> sb.append('.')
                    '.' -> sb.append("\\.")
                    else -> if (c.isLetterOrDigit() || c == '_' || c == '-') sb.append(c)
                    else sb.append(Regex.escape(c.toString()))
                }
            }
            try { Regex("^$sb$", RegexOption.IGNORE_CASE) } catch (_: Exception) { null }
        }

        try {
            java.io.File(dir).walkTopDown().maxDepth(15).forEach { f ->
                if (f.isFile && (globRegex == null || globRegex.matches(f.name))) {
                    try {
                        val text = f.readText(Charsets.UTF_8)
                        val matchCount = regex.findAll(text).count()
                        if (matchCount > 0) {
                            val newText = regex.replace(text, replacement)
                            f.writeText(newText, Charsets.UTF_8)
                            filesChanged++
                            totalReplacements += matchCount
                            details.append("- ${f.name}: 替换 $matchCount 处\n")
                        }
                    } catch (e: Exception) {
                        // 单个文件读/写失败（权限、占用、非 UTF-8）此前被静默吞掉，
                        // 导致成功数与失败数不符。计数并回报。
                        failedFiles++
                        details.append("- ${f.name}: 跳过（${e.message ?: "读写失败"}）\n")
                    }
                }
            }
        } catch (e: Exception) {
            return ToolResult.fail("批量替换失败：${e.message}")
        }

        if (filesChanged == 0) {
            return if (failedFiles > 0) ToolResult.fail("批量替换失败：0 个文件成功，$failedFiles 个跳过。\n\n$details")
            else ToolResult.ok("未找到匹配的文件内容。")
        }
        val summary = "批量替换完成：修改了 $filesChanged 个文件，共替换 $totalReplacements 处" +
            (if (failedFiles > 0) "，跳过 $failedFiles 个" else "") + "。\n\n$details"
        return if (failedFiles > filesChanged) ToolResult.fail(summary) else ToolResult.ok(summary)
    }

    private fun doTextRegex(args: JSONObject): ToolResult {
        val text = args.optString("text", "")
        val pattern = args.optString("pattern", "")
        val mode = args.optString("mode", "find").lowercase(Locale.ROOT)
        val replacement = args.optString("replacement", "")
        val limit = args.optInt("limit", 0).coerceAtLeast(0)
        if (pattern.isBlank()) return ToolResult.fail("未提供 pattern")

        val regex = try { Regex(pattern) } catch (e: Exception) {
            return ToolResult.fail("正则语法错误（${e.message}）")
        }

        return try {
            when (mode) {
                "find" -> {
                    val m = regex.find(text) ?: return ToolResult.ok("未匹配到内容")
                    val groups = m.groupValues
                    ToolResult.ok(
                        buildString {
                            append("匹配到：${m.value}\n")
                            append("位置：${m.range.first}..${m.range.last}\n")
                            if (groups.size > 1) {
                                append("捕获组：\n")
                                for (i in 1 until groups.size) append("  $i: ${groups[i]}\n")
                            }
                        }.trim()
                    )
                }
                "match_all" -> {
                    val seq = regex.findAll(text)
                    val all = if (limit > 0) seq.take(limit).toList() else seq.toList()
                    if (all.isEmpty()) return ToolResult.ok("未匹配到内容")
                    ToolResult.ok(
                        buildString {
                            append("共 ${all.size} 个匹配：\n")
                            all.forEachIndexed { i, m ->
                                append("${i + 1}. [${m.range.first}..${m.range.last}] ${m.value}\n")
                            }
                        }.trim()
                    )
                }
                "replace" -> {
                    val count = regex.findAll(text).count()
                    val out = regex.replace(text, replacement)
                    ToolResult.ok("替换了 $count 处。\n结果：\n$out")
                }
                "split" -> {
                    val parts = regex.split(text)
                    ToolResult.ok("分割为 ${parts.size} 段：\n${parts.joinToString("\n")}")
                }
                else -> ToolResult.fail("不支持的模式 $mode")
            }
        } catch (e: Exception) {
            ToolResult.fail("处理失败：${e.message}")
        }
    }

    /**
     * op=diff 的 file1/file2 分支：直接比较两个文件，省去先 read_file 再传文本。
     * 返回 null 表示没传文件路径，调用方回退到 text1/text2 比较。
     * 大文件（>2000 行）改用 LineDiff 的 unified patch，避免 text1/text2 分支的 O(m×n) 爆内存。
     */
    private suspend fun doTextDiffFiles(args: JSONObject, host: ToolHost): ToolResult? {
        val f1 = args.optString("file1", "").trim()
        val f2 = args.optString("file2", "").trim()
        if (f1.isBlank() && f2.isBlank()) return null
        if (f1.isBlank() || f2.isBlank()) return ToolResult.fail("file1/file2 必须成对提供")
        val p1 = host.resolvePath(f1) ?: return ToolResult.fail("路径无效：$f1")
        val p2 = host.resolvePath(f2) ?: return ToolResult.fail("路径无效：$f2")
        if (!host.exists(p1)) return ToolResult.fail("文件不存在：$p1")
        if (!host.exists(p2)) return ToolResult.fail("文件不存在：$p2")
        if (host.isDirectory(p1) || host.isDirectory(p2)) {
            return ToolResult.fail("file1/file2 必须是文件；目录比较暂不支持")
        }
        val a = host.readTextFile(p1) ?: return ioFail("读取失败", p1, host)
        val b = host.readTextFile(p2) ?: return ioFail("读取失败", p2, host)
        if (a == b) return ToolResult.ok("两个文件内容完全相同：$p1 与 $p2")
        val la = a.lines().size
        val lb = b.lines().size
        if (la > 2000 || lb > 2000) {
            // 大文件交给 LineDiff，它裁公共前后缀后只对差异区做 LCS，不会 O(m×n) 爆内存。
            val r = net.xinkong.furagent.shared.tools.LineDiff.diff(a, b, p1)
            val sb = StringBuilder("比较：$p1 与 $p2（$la 行 vs $lb 行）\n")
            sb.append("unified diff（+新增 / -删除）：\n\n").append(r.patch)
            sb.append("\n\n共 +${r.added} / -${r.removed} 行")
            return ToolResult.ok(sb.toString())
        }
        // 小文件沿用现有逐行 diff，但把标签换成真实文件名
        val labelled = JSONObject(args.toString()).apply {
            put("text1", a); put("text2", b)
        }
        val r = doTextDiff(labelled)
        return if (r.success) {
            ToolResult.ok("比较：$p1 与 $p2\n\n" + r.output)
        } else r
    }

    private fun doTextDiff(args: JSONObject): ToolResult {
        val a = args.optString("text1", "")
        val b = args.optString("text2", "")
        if (a.isEmpty() && b.isEmpty()) return ToolResult.fail("两个文本都为空")

        val linesA = a.split('\n')
        val linesB = b.split('\n')
        val m = linesA.size
        val n = linesB.size

        // 5000 行时 O(m×n) 需要 ~100MB，Android 中端机可能 OOM；降到 2000。
        val MAX_DIFF_LINES = 2000
        if (m > MAX_DIFF_LINES || n > MAX_DIFF_LINES) {
            return ToolResult.fail(
                "文本过大（${m} 行 vs ${n} 行），LCS 算法需要 O(m×n) 内存。" +
                        "请用 offset/limit 分段比较，或缩小范围到 ${MAX_DIFF_LINES} 行以内。"
            )
        }

        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 1..m) for (j in 1..n) {
            dp[i][j] = if (linesA[i - 1] == linesB[j - 1]) dp[i - 1][j - 1] + 1
            else maxOf(dp[i - 1][j], dp[i][j - 1])
        }

        var i = m; var j = n
        val result = mutableListOf<String>()
        while (i > 0 && j > 0) {
            if (linesA[i - 1] == linesB[j - 1]) {
                result.add(0, "  ${linesA[i - 1]}")
                i--; j--
            } else if (dp[i - 1][j] >= dp[i][j - 1]) {
                result.add(0, "- ${linesA[i - 1]}")
                i--
            } else {
                result.add(0, "+ ${linesB[j - 1]}")
                j--
            }
        }
        while (i > 0) { result.add(0, "- ${linesA[i - 1]}"); i-- }
        while (j > 0) { result.add(0, "+ ${linesB[j - 1]}"); j-- }

        val sb = StringBuilder()
        sb.append("差异（+ 新增，- 删除）：\n\n")
        result.forEach { sb.append(it).append("\n") }
        return ToolResult.ok(sb.toString())
    }

    private fun doUrlCodec(args: JSONObject, encode: Boolean): ToolResult {
        val text = args.optString("text", "")
        if (text.isBlank()) return ToolResult.fail("未提供 text")
        val component = args.optBoolean("component", true)

        return try {
            if (encode) {
                if (component) {
                    ToolResult.ok(java.net.URLEncoder.encode(text, "UTF-8").replace("+", "%20"))
                } else {
                    val keep = ":/?#[]@!$&'()*+,;="
                    val result = text.split(Regex("([$keep])"))
                        .joinToString("") { seg ->
                            if (seg.length == 1 && keep.contains(seg)) seg
                            else java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
                        }
                    ToolResult.ok(result)
                }
            } else {
                ToolResult.ok(java.net.URLDecoder.decode(text, "UTF-8"))
            }
        } catch (e: Exception) {
            ToolResult.fail("${e.message}")
        }
    }

    private fun doJson(args: JSONObject): ToolResult {
        val op = args.optString("op", "").lowercase(Locale.ROOT)
        val text = args.optString("text", "")
        if (text.isBlank()) return ToolResult.fail("未提供 text")
        val path = args.optString("path", "").trim()

        return when (op) {
            "format", "minify", "validate", "extract" -> doJsonBasic(op, text, path)
            "csv_to_json" -> doCsvToJson(text)
            "json_to_csv" -> doJsonToCsv(text)
            else -> ToolResult.fail("op 只能是 format / minify / validate / extract / csv_to_json / json_to_csv")
        }
    }

    private fun doJsonBasic(op: String, text: String, path: String): ToolResult {
        return try {
            val trimmed = text.trimStart()
            val root: Any = when {
                trimmed.startsWith("{") -> JSONObject(text)
                trimmed.startsWith("[") -> JSONArray(text)
                else -> return ToolResult.fail("不是合法 JSON（必须以 { 或 [ 开头）")
            }
            when (op) {
                "format" -> ToolResult.ok(
                    when (root) {
                        is JSONObject -> root.toString(2)
                        is JSONArray -> root.toString(2)
                        else -> text
                    }
                )
                "minify" -> ToolResult.ok(
                    when (root) {
                        is JSONObject -> root.toString()
                        is JSONArray -> root.toString()
                        else -> text
                    }
                )
                "validate" -> ToolResult.ok("JSON 合法。顶层类型：${if (root is JSONObject) "对象" else "数组"}")
                "extract" -> {
                    if (path.isBlank()) return ToolResult.fail("extract 模式需要 path")
                    var cur: Any? = root
                    for (seg in path.split('.')) {
                        cur = when (cur) {
                            is JSONObject -> cur.opt(seg)
                            is JSONArray -> seg.toIntOrNull()?.let { i ->
                                if (i in 0 until cur.length()) cur.opt(i) else null
                            }
                            else -> null
                        }
                        if (cur == null) return ToolResult.fail("路径 $path 在 $seg 处中断")
                    }
                    ToolResult.ok(
                        when (cur) {
                            is JSONObject -> cur.toString(2)
                            is JSONArray -> cur.toString(2)
                            else -> cur.toString()
                        }
                    )
                }
                else -> ToolResult.fail("不支持的 op：$op")
            }
        } catch (e: Exception) {
            ToolResult.fail("JSON 解析错误（${e.message}）")
        }
    }

    private fun doCsvToJson(text: String): ToolResult {
        return try {
            val lines = text.split('\n').filter { it.isNotBlank() }
            if (lines.isEmpty()) return ToolResult.fail("无有效数据")
            val headers = lines[0].split(',').map { it.trim().trim('"') }
            val arr = JSONArray()
            for (i in 1 until lines.size) {
                val values = lines[i].split(',').map { it.trim().trim('"') }
                val obj = JSONObject()
                headers.forEachIndexed { idx, h -> obj.put(h, values.getOrNull(idx) ?: "") }
                arr.put(obj)
            }
            ToolResult.ok(arr.toString(2))
        } catch (e: Exception) {
            ToolResult.fail("${e.message}")
        }
    }

    private fun doJsonToCsv(text: String): ToolResult {
        return try {
            val arr = JSONArray(text)
            if (arr.length() == 0) return ToolResult.fail("空 JSON 数组")
            val first = arr.getJSONObject(0)
            val headers = first.keys().asSequence().toList()
            val sb = StringBuilder()
            sb.append(headers.joinToString(",")).append("\n")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                sb.append(headers.joinToString(",") { h ->
                    val v = o.optString(h, "")
                    if (v.contains(',') || v.contains('"')) "\"${v.replace("\"", "\"\"")}\"" else v
                }).append("\n")
            }
            ToolResult.ok(sb.toString())
        } catch (e: Exception) {
            ToolResult.fail("${e.message}")
        }
    }

    private suspend fun doHash(args: JSONObject, host: ToolHost): ToolResult {
        val text = args.optString("text", "")
        val pathRaw = args.optString("path", "").trim()
        val algo = args.optString("algorithm", "sha256").lowercase(Locale.ROOT)

        if (text.isBlank() && pathRaw.isBlank()) {
            return ToolResult.fail("需要提供 text 或 path")
        }

        val algorithmName = when (algo) {
            "md5" -> "MD5"
            "sha1", "sha-1" -> "SHA-1"
            "sha256", "sha-256" -> "SHA-256"
            "sha512", "sha-512" -> "SHA-512"
            else -> return ToolResult.fail("不支持的算法 $algo")
        }

        if (text.isNotBlank()) {
            return try {
                val digest = MessageDigest.getInstance(algorithmName)
                val hex = digest.digest(text.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                ToolResult.ok("$algo(\"$text\") = $hex")
            } catch (e: Exception) {
                ToolResult.fail("${e.message}")
            }
        }

        val path = host.resolvePath(pathRaw) ?: return ToolResult.fail("路径无效或为空：$pathRaw")
        if (!host.exists(path)) return ToolResult.fail("文件不存在")
        if (host.isDirectory(path)) return ToolResult.fail("这是目录")
        return try {
            val bytes = host.readBytes(path) ?: return ioFail("读取失败", path, host)
            val digest = MessageDigest.getInstance(algorithmName)
            val hex = digest.digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val fileName = path.substringAfterLast('/').substringAfterLast('\\')
            ToolResult.ok("$algo($fileName) = $hex\n（${host.formatSize(bytes.size.toLong())}）")
        } catch (e: Exception) {
            ToolResult.fail("失败：${e.message}")
        }
    }

    private suspend fun pathHint(target: String, wantDir: Boolean, host: ToolHost): String {
        return try {
            val f = File(target)
            val parent = f.parent ?: return ""
            if (!host.exists(parent) || !host.isDirectory(parent)) return ""
            val entries = host.listDirectory(parent) ?: return ""
            if (entries.isEmpty()) return ""

            val wanted = f.name.lowercase(Locale.ROOT)
            val candidates = entries
                .filter { if (wantDir) it.isDirectory else !it.isDirectory }
                .map { it to similarity(wanted, it.name.lowercase(Locale.ROOT)) }
                .filter { it.second > 0.3 }
                .sortedByDescending { it.second }
                .take(5)
                .map { it.first.name }

            if (candidates.isEmpty()) {
                val all = entries.take(10).joinToString("、") { it.name }
                return "\n父目录 $parent 下有：$all"
            }
            return "\n你是不是想找：${candidates.joinToString("、")}"
        } catch (_: Exception) {
            ""
        }
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var common = 0
        val n = minOf(a.length, b.length)
        while (common < n && a[common] == b[common]) common++
        val prefixScore = common.toDouble() / maxOf(a.length, b.length)
        val containScore = if (a.contains(b) || b.contains(a)) 0.5 else 0.0
        val lenScore = 1.0 - kotlin.math.abs(a.length - b.length).toDouble() / maxOf(a.length, b.length)
        return maxOf(prefixScore, containScore) * 0.7 + lenScore * 0.3
    }

    private suspend fun doListFiles(args: JSONObject, host: ToolHost): ToolResult {
        val raw = args.optString("path", "").trim()
        val keyword = args.optString("keyword", "").trim()
        val maxResults = args.optInt("max_results", 100).coerceIn(1, 2000)
        val offset = args.optInt("offset", 0).coerceAtLeast(0)

        val mode = if (args.has("mode")) {
            args.optString("mode", "name").trim().lowercase(Locale.ROOT)
        } else {
            // 与 schema / 描述对齐：不传 mode 默认按文件名搜。
            // 旧实现「给了 keyword 就按内容搜」与文档不一致，AI 传 keyword
            // 想找文件时会去搜所有文件内容，几乎必然搜不到。
            "name"
        }

        val path = if (raw.isBlank()) {
            host.resolvePath("~") ?: host.resolvePath("sdcard")
            ?: return ToolResult.fail("无法确定根目录")
        } else {
            host.resolvePath(raw) ?: return ToolResult.fail("路径无效或为空：$raw")
        }

        if (mode == "content") {
            return doContentSearch(args, host, path, keyword, maxResults)
        }
        if (mode == "tree") {
            return doTree(host, path, args, maxResults)
        }
        if (mode != "name") {
            return ToolResult.fail("mode 只能是 name（按文件名）/ content（搜正文）/ tree（树形结构）")
        }

        if (keyword.isNotBlank()) {
            // keyword 含通配符时按 glob 全匹配文件名（*.kt / Foo?.kt），否则维持子串匹配。
            val nameGlobRegex = if (keyword.contains('*') || keyword.contains('?'))
                BatchTargets.globToRegex(keyword) else null
            // 修复分页：host.searchFiles 内部会 take(maxResults)，若这里只传 maxResults，
            // 第二页(offset>=maxResults)必然为空。多取 offset 条再在下面 drop，分页才真正生效。
            val hits = host.searchFiles(path, keyword, offset + maxResults, nameGlobRegex)
            if (hits.isEmpty()) {
                return ToolResult.ok(
                    "未找到文件名匹配 \"$keyword\" 的文件\n" +
                            "搜索范围：$path\n" +
                            "提示：这是按【文件名】搜。要搜文件【内容】请传 mode=content。"
                )
            }
            val page = if (offset >= hits.size) emptyList() else hits.drop(offset).take(maxResults)
            val sb = StringBuilder("找到 ${hits.size} 个匹配，显示第 ${offset + 1}-${offset + page.size} 条：\n\n")
            page.forEach { sb.append("$it\n") }
            if (offset + page.size < hits.size) sb.append("\n（还有 ${hits.size - offset - page.size} 条，用 offset=${offset + maxResults} 继续）")
            return ToolResult.ok(sb.toString().trim())
        }

        if (!host.exists(path)) return ToolResult.fail("目录不存在：$path" + pathHint(path, true, host))
        if (!host.isDirectory(path)) return ToolResult.fail("这不是一个目录：$path" + pathHint(path, true, host))

        val files = host.listDirectory(path) ?: return ToolResult.fail("无法读取目录内容")
        if (files.isEmpty()) return ToolResult.ok("目录为空：$path")

        val sortBy = args.optString("sort_by", "name").lowercase(Locale.ROOT)
        val descending = args.optBoolean("descending", false)
        val withSize = args.optBoolean("with_size", false)

        // 目录体积汇总（with_size=true）只对【当前页】的子目录做递归统计，
        // 避免一次给上千个目录各跑一遍 walkTopDown 把工具拖死。
        val total = files.size
        val page = if (offset >= total) emptyList() else files.drop(offset).take(maxResults)

        val sb = StringBuilder()
        sb.append("目录：$path\n共 $total 项，显示第 ${offset + 1}-${offset + page.size} 条\n\n")

        val comparator: Comparator<FileEntry> = when (sortBy) {
            "time" -> compareBy { java.io.File(it.absolutePath).lastModified() }
            "size" -> compareBy { it.size }
            else -> compareBy { it.name.lowercase(Locale.ROOT) }
        }
        val sorted = if (descending) {
            files.sortedWith(compareByDescending<FileEntry> { it.isDirectory }.then(comparator.reversed()))
        } else {
            files.sortedWith(compareByDescending<FileEntry> { it.isDirectory }.then(comparator))
        }

        for (entry in page) {
            val name = entry.name
            val isDirectory = entry.isDirectory
            val size1 = entry.size
            val type = if (isDirectory) "[目录]" else "[文件]"
            val size = if (isDirectory) {
                if (withSize) {
                    val r = FileTree.directorySize(java.io.File(entry.absolutePath))
                    val mark = if (r.truncated) "+" else ""
                    " (${host.formatSize(r.bytes)}$mark, ${r.files}文件)"
                } else ""
            } else " (${host.formatSize(size1)})"
            // 之前 File(name) 用的是文件名不是绝对路径，lastModified 读的是 cwd 同名文件，
            // 时间列几乎总是错的。必须用 absolutePath。
            val time = java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                .format(java.util.Date(java.io.File(entry.absolutePath).lastModified()))
            sb.append("$type $name$size  [$time]\n")
        }
        if (offset + page.size < total) {
            sb.append("\n（还有 ${total - offset - page.size} 条，用 offset=${offset + maxResults} 继续；" +
                "要看体积加 with_size=true，要看结构用 mode=tree）")
        }
        return ToolResult.ok(sb.toString().trim())
    }

    /** mode=tree：树形展示目录结构，自带各文件大小，受深度/条目上限保护。 */
    private suspend fun doTree(host: ToolHost, path: String, args: JSONObject, maxResults: Int): ToolResult {
        if (!host.exists(path)) return ToolResult.fail("目录不存在：$path" + pathHint(path, true, host))
        if (!host.isDirectory(path)) return ToolResult.fail("这不是一个目录：$path" + pathHint(path, true, host))
        val maxDepth = args.optInt("max_depth", 4).coerceIn(1, 20)
        val dirsOnly = args.optBoolean("dirs_only", false)
        val opts = FileTree.Options(
            maxDepth = maxDepth,
            maxEntries = maxResults,
            includeFiles = !dirsOnly
        )
        val body = FileTree.render(java.io.File(path), opts) { host.formatSize(it) }
        return ToolResult.ok("目录树：$path（深度≤$maxDepth）\n\n$body")
    }

    private suspend fun doContentSearch(
        args: JSONObject,
        host: ToolHost,
        root: String,
        keyword: String,
        maxResults: Int
    ): ToolResult {
        if (keyword.isBlank()) {
            return ToolResult.fail("搜正文需要提供 keyword")
        }
        val regex = resolveRegexFlag(args, keyword)
        val nameGlob = args.optString("glob", "").trim()
        val maxFileSizeKb = args.optInt("max_file_size_kb", 2048).coerceIn(1, 102400)
        val contextLines = args.optInt("context", 0).coerceIn(0, 10)
        val maxDepth = args.optInt("max_depth", 15).coerceIn(1, 50)

        val (searchRoot, searchGlob) = if (!host.isDirectory(root)) {
            val f = File(root)
            (f.parent ?: root) to f.name
        } else {
            root to nameGlob
        }

        val hits = host.searchInFiles(
            root = searchRoot,
            keyword = keyword,
            regex = regex,
            nameGlob = searchGlob,
            maxResults = maxResults,
            maxFileSize = maxFileSizeKb.toLong() * 1024,
            contextLines = contextLines,
            maxDepth = maxDepth
        )
        return ToolResult.ok(renderContentHits(hits, root, keyword, searchGlob, maxResults, regex))
    }

    private fun resolveRegexFlag(args: JSONObject, keyword: String): Boolean {
        if (args.has("regex")) return args.optBoolean("regex", false)
        val looksRegex = keyword.any { it in "|\\()[]{}^$*+?" }
        if (!looksRegex) return false
        return try {
            Regex(keyword)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun renderContentHits(
        hits: List<ContentMatch>,
        root: String,
        keyword: String,
        nameGlob: String,
        maxResults: Int,
        regex: Boolean = false
    ): String {
        if (hits.isEmpty()) {
            val hasMeta = keyword.any { it in "|\\()[]{}^$*+?" }
            val hint = when {
                !regex && hasMeta -> "\n提示：keyword 里含正则特征字符，已按纯文本搜。要按正则搜请传 regex=true。"
                regex -> "\n提示：已按正则搜（忽略大小写）。没命中可能是正则写法问题。"
                else -> ""
            }
            return "未找到包含 \"$keyword\" 的文件" +
                    (if (nameGlob.isNotBlank()) "（限定文件名 $nameGlob）" else "") +
                    "\n搜索范围：$root" + hint
        }
        val byFile = LinkedHashMap<String, MutableList<ContentMatch>>()
        hits.forEach { h -> byFile.getOrPut(h.path) { mutableListOf() }.add(h) }

        val sb = StringBuilder()
        sb.append("在 $root 中搜 \"$keyword\"")
        if (regex) sb.append("（正则）")
        if (nameGlob.isNotBlank()) sb.append("（文件名 $nameGlob）")
        sb.append("：命中 ${hits.size} 行，分布在 ${byFile.size} 个文件\n\n")
        byFile.forEach { (file, list) ->
            sb.append("$file\n")
            list.forEach { h ->
                h.before.forEachIndexed { i, t ->
                    val ln = h.line - h.before.size + i
                    sb.append("  $ln- $t\n")
                }
                sb.append("  ${h.line}: ${h.text}\n")
                h.after.forEachIndexed { i, t ->
                    sb.append("  ${h.line + i + 1}- $t\n")
                }
            }
            sb.append("\n")
        }
        if (hits.size >= maxResults) {
            sb.append("（已达 max_results=$maxResults 上限，可能还有更多。）")
        }
        return sb.toString().trim()
    }

    private suspend fun doReadFile(args: JSONObject, host: ToolHost): ToolResult {
        val pathsArr = args.optJSONArray("paths")
        if (pathsArr != null && pathsArr.length() > 0) {
            val sb = StringBuilder()
            var okCount = 0
            var failCount = 0
            // 批量 outline 时总长度可能很大（10 个文件 × 40 行骨架），
            // 超过阈值就自动降级：每个文件只给前 20 个声明。
            val isOutline = args.optString("mode", "text").lowercase(Locale.ROOT) == "outline"
            val outlineCap = if (pathsArr.length() > 5) 20 else Int.MAX_VALUE
            for (i in 0 until pathsArr.length()) {
                val p = pathsArr.optString(i, "").trim()
                if (p.isBlank()) continue
                val one = doReadFile(
                    JSONObject().apply {
                        put("path", p)
                        args.keys().forEach { k ->
                            if (k != "path" && k != "paths") put(k, args.opt(k))
                        }
                    },
                    host
                )
                if (one.success) okCount++ else failCount++
                sb.append("\n========== [").append(i + 1).append('/').append(pathsArr.length())
                    .append("] ").append(p).append(" ==========\n")
                var body = one.output
                if (isOutline && outlineCap != Int.MAX_VALUE) {
                    // 只保留前 outlineCap 个「L数字」开头的声明行
                    val kept = mutableListOf<String>()
                    var declCount = 0
                    for (ln in body.lineSequence()) {
                        if (ln.trimStart().startsWith("L") && ln.contains("  ")) {
                            if (declCount >= outlineCap) continue
                            declCount++
                        }
                        kept.add(ln)
                    }
                    body = kept.joinToString("\n")
                    if (declCount >= outlineCap) {
                        body += "\n（已截断，只显示前 $outlineCap 个声明。单独读该文件看完整骨架）"
                    }
                }
                sb.append(body).append('\n')
            }
            sb.append("\n========== 共 ").append(pathsArr.length())
                .append(" 个文件：成功 ").append(okCount).append("，失败 ").append(failCount)
                .append(" ==========\n")
            return if (okCount > 0) ToolResult.ok(sb.toString()) else ToolResult.fail(sb.toString())
        }

        val raw = args.optString("path", "").trim()
        val mode = args.optString("mode", "text").lowercase(Locale.ROOT)
        val length = args.optInt("length", 512).coerceIn(1, 4096)
        if (raw.isBlank()) return ToolResult.fail("未提供 path（批量读多个文件用 paths:[...]）")

        val path = host.resolvePath(raw) ?: return ToolResult.fail("路径无效或为空：$raw")
        if (!host.exists(path)) return ToolResult.fail("文件不存在：$path" + pathHint(path, false, host))
        if (host.isDirectory(path)) return ToolResult.fail("这是一个目录而非文件：$path" + pathHint(path, false, host))

        return when (mode) {
            "text" -> {
                val offset = args.optInt("offset", 1)
                val limit = args.optInt("limit", 0)

                if (offset > 1 || limit > 0) {
                    return readFileRange(host, path, offset, limit)
                }

                val size = host.fileSize(path)
                if (size > MAX_TEXT_FILE_SIZE) {
                    val total = host.textLineCount(path)
                    val lines = if (total > 0) "\n当前文件共 $total 行。" else ""
                    return ToolResult.fail(
                        "文件过大（${host.formatSize(size)}），超过 1MB 上限，不整文件返回。" +
                                "请改用行区间分页读：read_file(path=..., offset=1, limit=200)" + lines
                    )
                }
                val content = host.readTextFile(path) ?: return ioFail("读取失败", path, host)
                val total = if (content.isEmpty()) 0
                else content.count { it == '\n' } +
                        if (content.endsWith("\n")) 0 else 1
                val lineInfo = if (total > 0) "\n行数：$total" else ""
                ToolResult.ok("文件：$path\n大小：${host.formatSize(size)}$lineInfo\n内容：\n$content")
            }
            "outline" -> {
                // 只返回结构骨架：类/函数/顶层声明 + 行号。
                // 大文件（几千行）先看骨架再按行号读具体实现，
                // 比直接读全文省一个数量级的 token。
                val size = host.fileSize(path)
                if (size > MAX_TEXT_FILE_SIZE) {
                    return ToolResult.fail(
                        "文件过大（${host.formatSize(size)}），outline 也需先读入内存。" +
                                "请用 offset/limit 分页读。"
                    )
                }
                val content = host.readTextFile(path) ?: return ioFail("读取失败", path, host)
                return buildOutline(path, content, size, host)
            }
            "base64" -> {
                val size = host.fileSize(path)
                if (size > MAX_BINARY_FILE_SIZE) {
                    return ToolResult.fail("文件过大（${host.formatSize(size)}），上限 ${host.formatSize(MAX_BINARY_FILE_SIZE)}")
                }
                val bytes = host.readBytes(path) ?: return ioFail("读取失败", path, host)
                val b64 = Base64.getEncoder().encodeToString(bytes)
                ToolResult.ok(b64)
            }
            "tail" -> {
                val tailLines = args.optInt("tail_lines", 100).coerceIn(1, 2000)
                // 反向读：只读尾部字节，不再「先数行数再从头跳到 start」读两遍
                val (total, lines) = host.readTailLines(path, tailLines)
                    ?: return ToolResult.fail("文件为空或读取失败")
                if (total <= 0) return ToolResult.fail("文件为空或读取失败")
                val sb = StringBuilder()
                sb.append("文件：$path\n")
                sb.append("读取最后 $tailLines 行（原文件共 $total 行）\n\n")
                val width = lines.lastOrNull()?.number?.toString()?.length ?: 4
                lines.forEach { l ->
                    sb.append(l.number.toString().padStart(width)).append("| ").append(l.text).append("\n")
                }
                return ToolResult.ok(sb.toString().trimEnd())
            }
            "hex" -> {
                val bytes = host.readBytes(path) ?: return ioFail("读取失败", path, host)
                val shown = bytes.take(length).toByteArray()
                if (shown.isEmpty()) return ToolResult.ok("文件为空")
                val sb = StringBuilder()
                sb.append("文件：$path\n")
                sb.append("显示前 ${shown.size} 字节（共 ${bytes.size} 字节）\n\n")
                for (i in shown.indices step 16) {
                    val chunk = shown.copyOfRange(i, minOf(i + 16, shown.size))
                    sb.append(String.format(Locale.US, "%08X  ", i))
                    for (b in chunk) sb.append(String.format(Locale.US, "%02X ", b))
                    for (j in chunk.size until 16) sb.append("   ")
                    sb.append(" |")
                    for (b in chunk) {
                        val c = b.toInt() and 0xFF
                        sb.append(if (c in 32..126) c.toChar() else '.')
                    }
                    sb.append("|\n")
                }
                ToolResult.ok(sb.toString())
            }
            else -> ToolResult.fail("mode 只能是 text / outline / base64 / hex / tail")
        }
    }

    // ── 结构骨架提取 ────────────────────────────────────────────

    /** 各语言的结构声明正则。只抓顶层或类内一级（缩进 ≤ 4 空格）。 */
    private val OUTLINE_PATTERNS: Map<String, List<Pair<String, Regex>>> = mapOf(
        // 注意：所有正则必须以 ^\\s* 开头。
        // 之前是 ^ 直接接修饰符，结果类内成员（缩进 4 空格）全部匹配不上，
        // outline 对 Kotlin 文件只能返回 1 行 class 声明，完全没用。
        ".kt" to listOf(
            "class" to Regex("^\\s*(?:@\\w+\\s+)*(?:public |private |internal |protected |abstract |open |sealed |data |enum |annotation |value )*(?:class|interface|object|enum class)\\s+(\\w+)"),
            "fun" to Regex("^\\s*(?:@\\w+\\s+)*(?:public |private |internal |protected |suspend |inline |operator |override |open |abstract )*fun\\s+(?:<[^>]+>\\s*)?(\\w+)"),
            "val" to Regex("^\\s*(?:public |private |internal |protected |const |override )*(?:val|var)\\s+(\\w+)"),
            "typealias" to Regex("^\\s*(?:public |private |internal )*typealias\\s+(\\w+)")
        ),
        ".java" to listOf(
            "class" to Regex("^\\s*(?:public |private |protected |abstract |final |static )*(?:class|interface|enum|record)\\s+(\\w+)"),
            "method" to Regex("^\\s*(?:public |private |protected |static |final |synchronized |abstract )*[\\w<>\\[\\],\\s\\.]+\\s+(\\w+)\\s*\\([^;]*\\)\\s*(?:throws [\\w,\\s]+)?\\{\\s*$")
        ),
        ".py" to listOf(
            "class" to Regex("^\\s*class\\s+(\\w+)"),
            "def" to Regex("^\\s*(?:async\\s+)?def\\s+(\\w+)")
        ),
        ".js" to listOf(
            "func" to Regex("^\\s*(?:export\\s+)?(?:async\\s+)?function\\s+(\\w+)"),
            "class" to Regex("^\\s*(?:export\\s+)?class\\s+(\\w+)"),
            "const" to Regex("^\\s*(?:export\\s+)?const\\s+(\\w+)\\s*=")
        ),
        ".ts" to listOf(
            "func" to Regex("^\\s*(?:export\\s+)?(?:async\\s+)?function\\s+(\\w+)"),
            "class" to Regex("^\\s*(?:export\\s+)?(?:abstract\\s+)?class\\s+(\\w+)"),
            "interface" to Regex("^\\s*(?:export\\s+)?interface\\s+(\\w+)"),
            "const" to Regex("^\\s*(?:export\\s+)?const\\s+(\\w+)\\s*=")
        )
    )

    /**
     * 从文件内容提取结构骨架。
     *
     * 返回格式：
     *   文件：xxx.kt
     *   大小：80KB / 共 2108 行
     *   L57    fun EmptyStatePlaceholder
     *   L119   fun ChatBubble
     *   ...
     *   —— 共 36 个声明。用 offset/limit 读具体实现
     */
    private fun buildOutline(
        path: String,
        content: String,
        size: Long,
        host: ToolHost
    ): ToolResult {
        val lines = content.split('\n')
        val total = lines.size
        val ext = "." + path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val patterns = OUTLINE_PATTERNS[ext]

        val sb = StringBuilder()
        sb.append("文件：$path\n")
        sb.append("大小：${host.formatSize(size)} / 共 $total 行\n\n")

        if (patterns == null) {
            // 未知语言：退化成「非空非注释行」抽样，最多 200 条
            var count = 0
            lines.forEachIndexed { idx, ln ->
                val s = ln.trim()
                if (s.isEmpty()) return@forEachIndexed
                if (s.startsWith("//") || s.startsWith("#") ||
                    s.startsWith("*") || s.startsWith("/*")
                ) return@forEachIndexed
                val indent = ln.length - ln.trimStart().length
                if (indent > 0) {
                    val looksLikeDecl = s.contains("=") || s.endsWith(":") || s.endsWith("=>")
                    if (!looksLikeDecl) return@forEachIndexed
                }
                if (count >= 300) return@forEachIndexed
                val depth = (indent / 2).coerceIn(0, 6)
                sb.append("  ".repeat(depth))
                sb.append("L").append(idx + 1).append("  ").append(s.take(110)).append('\n')
                count++
            }
            if (count == 0) sb.append("（未识别到结构声明）\n")
            else sb.append("\n—— 共 $count 条（未知语言，按非空行抽样）。用 offset/limit 读具体实现")
            return ToolResult.ok(sb.toString())
        }

        var hits = 0
        lines.forEachIndexed { idx, ln ->
            // 缩进超过 8 空格视为嵌套内部，跳过。
            //
            // 之前是 > 4，结果把「类内一级成员」全跳过了：
            //   class Foo {          <- 缩进 0，能抓到
            //       fun bar() {      <- 缩进 4，被跳过（bug）
            //           val x = 1    <- 缩进 8，应该跳过
            //       }
            //   }
            // 改成 > 8 后，类内一级成员能抓到，函数体内部仍然跳过。
            val indent = ln.length - ln.trimStart().length
            for ((kind, pat) in patterns) {
                val m = pat.find(ln)
                if (m != null) {
                    val depth = (indent / 2).coerceIn(0, 4)
                    sb.append("  ".repeat(depth))
                    sb.append("L").append(idx + 1).append("  ")
                    sb.append(kind).append(' ').append(m.groupValues[1]).append('\n')
                    hits++
                    break
                }
            }
        }

        if (hits == 0) {
            sb.append("（未识别到结构声明，建议用 mode=text 或 offset/limit 读）")
        } else {
            sb.append("\n—— 共 $hits 个声明。用 offset/limit 读具体实现")
        }
        return ToolResult.ok(sb.toString())
    }

    private suspend fun readFileRange(
        host: ToolHost,
        path: String,
        offset: Int,
        limit: Int
    ): ToolResult {
        val start = if (offset <= 0) 1 else offset
        // 防 token 炸弹：limit 无上限时，任意正数都会绕过 1MB 检查把整个大文件读进上下文。
        // 单次最多读 4000 行；需要更多用 offset 分页。0 表示调用方未指定，也按上限处理。
        val take = if (limit <= 0) 8000 else limit.coerceIn(1, 8000)
        val total = host.textLineCount(path)
        val lines = host.readTextLines(path, start, take)
            ?: return ToolResult.fail("读取失败（可能不是文本文件）")

        if (lines.isEmpty()) {
            if (total in 1 until start) {
                return ToolResult.fail("offset=$start 超出文件范围（共 $total 行）")
            }
            return ToolResult.ok("文件：$path\n（该区间无内容）")
        }

        val end = lines.last().number
        val width = end.toString().length
        val nextLimit = if (take > 0) take else 200
        val size = host.fileSize(path)
        val sb = StringBuilder()
        sb.append("文件：$path\n")
        sb.append("行 $start-$end")
        if (total >= 0) sb.append(" / 共 $total 行")
        if (size > 0) sb.append(" / ${host.formatSize(size)}")
        sb.append("\n\n")
        lines.forEach { l ->
            sb.append(l.number.toString().padStart(width))
                .append("| ")
                .append(l.text)
                .append("\n")
        }
        if (total >= 0 && end < total) {
            sb.append("\n（未完，还有 ${total - end} 行。继续读：")
                .append("read_file(path=..., offset=${end + 1}, limit=$nextLimit)）")
        }
        return ToolResult.ok(sb.toString().trimEnd())
    }

    private suspend fun doWriteFile(args: JSONObject, host: ToolHost): ToolResult {
        val filesArr = args.optJSONArray("files")
        if (filesArr != null && filesArr.length() > 0) {
            val sb = StringBuilder()
            var okCount = 0
            for (i in 0 until filesArr.length()) {
                val fObj = filesArr.optJSONObject(i) ?: continue
                val p = fObj.optString("path", "").trim()
                if (p.isBlank()) continue
                val c = fObj.optString("content", "")
                val app = fObj.optBoolean("append", false)
                val pRes = host.resolvePath(p)
                if (pRes == null) {
                    sb.append("[失败] 路径无效或为空：$p\n")
                    continue
                }
                val success = if (app) {
                    // 大文件 append 不应全量读进内存。ToolHost 接口没有 appendTextFile，
                    // 这里直接用 File.appendText 追加（宿主层不需要改动）。
                    try {
                        val f = java.io.File(pRes)
                        f.parentFile?.mkdirs()
                        f.appendText(c, Charsets.UTF_8)
                        true
                    } catch (_: Exception) { false }
                } else {
                    host.writeTextFile(pRes, c)
                }
                if (success) {
                    okCount++
                    sb.append("[成功] 已写入 $p (${c.length} 字符)\n")
                } else {
                    sb.append("[失败] 写入失败：$p\n")
                }
            }
            // 全部失败不能报成功——上层据 success 决定写历史/继续推理，会制造假象。
            return if (okCount == 0) ToolResult.fail("批量写入失败：0 个文件成功。\n\n$sb")
            else ToolResult.ok("批量写入完成：成功 $okCount 个文件。\n\n$sb")
        }

        val raw = args.optString("path", "").trim()
        val mode = args.optString("mode", "text").lowercase(Locale.ROOT)
        if (raw.isBlank()) return ToolResult.fail("未提供 path")

        val path = host.resolvePath(raw) ?: return ToolResult.fail("路径无效或为空：$raw")

        return when (mode) {
            "text" -> {
                val content = args.optString("content", "")
                val append = args.optBoolean("append", false)
                if (append) {
                    // 性能 原实现 readTextFile + writeTextFile 会把整个文件读进内存，
                    // 追加 1 行也要全量 IO。改用 File.appendText 流式追加，
                    // 与批量写入路径保持一致。
                    try {
                        val f = java.io.File(path)
                        f.parentFile?.mkdirs()
                        f.appendText(content, Charsets.UTF_8)
                        ToolResult.ok("已追加 ${content.length} 字符到 $path")
                    } catch (e: Exception) {
                        ToolResult.fail("追加失败：${e.describe}")
                    }
                } else {
                    val existed = host.exists(path)
                    if (host.writeTextFile(path, content)) {
                        val tag = if (existed) "（覆盖已有文件）" else "（新建）"
                        ToolResult.ok("已写入 ${content.length} 字符到 $path$tag")
                    } else {
                        ioFail("写入失败", path, host)
                    }
                }
            }
            "base64" -> {
                val data = args.optString("data", "")
                if (data.isBlank()) return ToolResult.fail("未提供 data")
                try {
                    val bytes = Base64.getDecoder().decode(data)
                    if (bytes.size > MAX_BINARY_FILE_SIZE) {
                        return ToolResult.fail("数据过大（${host.formatSize(bytes.size.toLong())}）")
                    }
                    host.ensureParentDir(path)
                    if (host.writeBytes(path, bytes)) {
                        ToolResult.ok("已写入 ${bytes.size} 字节到 $path")
                    } else {
                        ioFail("写入失败", path, host)
                    }
                } catch (e: Exception) {
                    ToolResult.fail("解码/写入失败：${e.message}")
                }
            }
            else -> ToolResult.fail("mode 只能是 text / base64")
        }
    }

    /** HTTP 响应体回传上限，防止大响应灌爆上下文。超限截断并明确提示 AI。 */
    private const val HTTP_BODY_MAX_CHARS = 262_144

    private fun truncateHttpBody(body: String): String =
        if (body.length <= HTTP_BODY_MAX_CHARS) body
        else body.substring(0, HTTP_BODY_MAX_CHARS) +
            "\n\n…（响应体共 ${body.length} 字符，已截断到 $HTTP_BODY_MAX_CHARS。要取局部请加查询参数缩小范围，或用 download_file 下载后 read_file 分段读）"

    private suspend fun doHttpRequest(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        val url = args.optString("url", "").trim()
        val urlsArr = args.optJSONArray("urls")
        val timeout = args.optInt("timeout", 30).coerceIn(1, 120)
        val headers = args.optJSONObject("headers")
        val client = getHttpClientForTimeout(timeout)

        if (url.isBlank() && urlsArr != null && urlsArr.length() > 0) {
            val urlsList = (0 until urlsArr.length()).mapNotNull { urlsArr.optString(it, "").takeIf { u -> u.isNotBlank() } }
            if (urlsList.isEmpty()) return@withContext ToolResult.fail("urls 数组为空")

            val results = coroutineScope {
                urlsList.map { u ->
                    async {
                        // URL 构造移进 try：非法 URL（如 "abc"）此前在 try 外抛异常，
                        // 经 awaitAll 冒泡让整批失败，连已成功的请求结果都丢弃。
                        try {
                            val builder = Request.Builder().url(u)
                            headers?.keys()?.forEach { k ->
                                try { builder.header(k, headers.optString(k, "")) } catch (_: Exception) {}
                            }
                            client.newCall(builder.build()).execute().use { resp ->
                                val body = truncateHttpBody(resp.body.string())
                                "[$u] HTTP ${resp.code}\n$body"
                            }
                        } catch (e: Exception) {
                            "[$u] 请求失败：${e.message}"
                        }
                    }
                }.awaitAll()
            }
            return@withContext ToolResult.ok(results.joinToString("\n\n---\n\n"))
        }

        if (url.isBlank()) return@withContext ToolResult.fail("未提供 url 或 urls")
        val method = args.optString("method", "GET").uppercase(Locale.ROOT)
        val body = args.optString("body", "")

        val builder = try {
            Request.Builder().url(url)
        } catch (e: Exception) {
            return@withContext ToolResult.fail("非法 URL：$url（${e.message}）")
        }
        headers?.keys()?.forEach { k ->
            try {
                builder.header(k, headers.optString(k, ""))
            } catch (e: Exception) {
                ToolLogger.log("CommonTools", "HTTP header '$k' 非法，已跳过：${e.message}")
            }
        }
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "HEAD" -> builder.head()
            "POST", "PUT", "PATCH" -> {
                val ct = headers?.optString("Content-Type") ?: "application/json"
                val mt = try { ct.toMediaTypeOrNull() } catch (e: Exception) {
                    ToolLogger.log("CommonTools", "Content-Type '$ct' 非法：${e.message}")
                    null
                }
                builder.method(method, body.toRequestBody(mt))
            }
            else -> return@withContext ToolResult.fail("不支持的 method：$method")
        }

        return@withContext try {
            val resp = client.newCall(builder.build()).execute()

            val code = resp.code
            val headersStr = resp.headers.names().take(20).joinToString("\n") { n ->
                "$n: ${resp.headers[n]}"
            }
            val bodyStr = resp.use { truncateHttpBody(it.body.string()) }

            val text = buildString {
                append("HTTP $code\n")
                if (headersStr.isNotBlank()) append("响应头：\n$headersStr\n\n")
                append("响应体：\n")
                append(bodyStr)
            }
            // 4xx/5xx 必须算失败，否则 AI 拿到 success=true 会当成接口调用成功；
            // 完整响应体仍保留在文案里，便于 AI 读错误详情自我纠正。
            if (code >= 400) ToolResult.fail(text) else ToolResult.ok(text)
        } catch (e: Exception) {
            ToolResult.fail("请求失败：${e.message}")
        }
    }

    private fun doHandle(args: JSONObject): ToolResult {
        return when (val op = args.optString("op", "list").lowercase(Locale.ROOT)) {
            "info" -> {
                val id = args.optString("id", "").trim()
                if (id.isBlank()) {
                    ToolResult.fail("handle(op=info) requires an id, e.g. \$v1")
                } else {
                    val desc = ContentHandleStore.describe(id)
                    if (desc == null) {
                        ToolResult.fail(
                            "Handle $id is not available in this session. " +
                                "It may have expired after a restart; re-read the source with the original tool."
                        )
                    } else {
                        ToolResult.ok(desc)
                    }
                }
            }
            "read" -> {
                val id = args.optString("id", "").trim()
                if (id.isBlank()) {
                    ToolResult.fail("handle(op=read) requires an id, e.g. \$v1")
                } else {
                    val content = ContentHandleStore.resolve(id)
                    if (content == null) {
                        ToolResult.fail(
                            "Handle $id is not available in this session. " +
                                "It may have expired after a restart; re-read the source with the original tool."
                        )
                    } else {
                        val lines = content.split('\n')
                        val start = (args.optInt("offset", 1) - 1).coerceIn(0, lines.size)
                        val limit = args.optInt("limit", 0)
                        val end = if (limit > 0) (start + limit).coerceAtMost(lines.size) else lines.size
                        ToolResult.ok(lines.subList(start, end).joinToString("\n"))
                    }
                }
            }
            "list" -> {
                val all = ContentHandleStore.list()
                if (all.isEmpty()) {
                    ToolResult.ok("No content handles in this session.")
                } else {
                    ToolResult.ok(all.joinToString("\n") { ContentHandleStore.annotation(it) })
                }
            }
            else -> ToolResult.fail("op must be info / read / list")
        }
    }

    private suspend fun doEnvStore(args: JSONObject, host: ToolHost): ToolResult {
        val op = args.optString("operation", "get").lowercase(Locale.ROOT)
        val key = args.optString("key", "").trim()

        return when (op) {
            "get" -> {
                if (key.isBlank()) {
                    val all = host.kvListAll()
                    if (all.isEmpty()) return ToolResult.ok("当前没有变量")
                    ToolResult.ok(
                        buildString {
                            append("共 ${all.size} 个变量：\n")
                            all.forEach { (k, v) ->
                                append("$k = $v\n")
                            }
                        }.trim()
                    )
                } else {
                    val v = host.kvGet(key) ?: return ToolResult.fail("变量 $key 不存在")
                    ToolResult.ok("$key = $v")
                }
            }
            "set" -> {
                if (key.isBlank()) return ToolResult.fail("key 不能为空")
                val value = args.optString("value", "")
                host.kvSet(key, value)
                ToolResult.ok("已设置 $key = $value")
            }
            "delete" -> {
                if (key.isBlank()) return ToolResult.fail("key 不能为空")
                host.kvRemove(key)
                ToolResult.ok("已删除变量 $key")
            }
            "clear" -> {
                host.kvClear()
                ToolResult.ok("已清空所有变量")
            }
            else -> ToolResult.fail("operation 只能是 get / set / delete / clear")
        }
    }

    private suspend fun doSleep(args: JSONObject): ToolResult {
        val seconds = args.optDouble("seconds", -1.0)
        val ms = args.optLong("ms", -1L)
        val reason = args.optString("reason", "").trim()

        val totalMs: Long = when {
            ms > 0 -> ms
            seconds > 0 -> (seconds * 1000).toLong()
            else -> return ToolResult.fail("需要 seconds 或 ms 参数")
        }

        if (totalMs > MAX_SLEEP_MS) {
            return ToolResult.fail(
                "单次等待不能超过 ${MAX_SLEEP_MS / 1000} 秒（收到 ${totalMs / 1000}s）"
            )
        }

        val start = System.currentTimeMillis()
        delay(totalMs.milliseconds)
        val actual = System.currentTimeMillis() - start
        val note = if (reason.isNotBlank()) "（$reason）" else ""
        return ToolResult.ok("已等待 ${actual}ms$note")
    }
}