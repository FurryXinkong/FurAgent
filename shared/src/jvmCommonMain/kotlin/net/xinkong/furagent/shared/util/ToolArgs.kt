package net.xinkong.furagent.shared.util

import org.json.JSONObject

/**
 * 工具参数的统一读取（双端 tools 共用）。
 *
 * 这里收口常用形态，保留原 org.json 语义（缺字段/类型不符时返回 default）。
 */
object ToolArgs {

    /** 读字符串并 trim（默认空串）。 */
    fun str(args: JSONObject, key: String): String =
        args.optString(key, "").trim()

    /** 读字符串并 trim，空串时用 default。 */
    fun strOr(args: JSONObject, key: String, default: String): String =
        args.optString(key, "").trim().ifBlank { default }

    /** 读字符串并转小写（op/action 用）。 */
    fun lower(args: JSONObject, key: String, default: String = ""): String =
        args.optString(key, default).trim().lowercase()

    /** 读整数并夹到 [min, max]。 */
    fun intIn(args: JSONObject, key: String, default: Int, min: Int, max: Int): Int =
        args.optInt(key, default).coerceIn(min, max)

    /** 读非负整数，至少 min。 */
    fun intAtLeast(args: JSONObject, key: String, default: Int, min: Int): Int =
        args.optInt(key, default).coerceAtLeast(min)

    /** 必填字符串：缺失或空白返回 null，由调用方决定错误提示。 */
    fun requireStr(args: JSONObject, key: String): String? =
        args.optString(key, "").trim().takeIf { it.isNotBlank() }
}

/** 顶层扩展，保持调用点简洁：args.str("path")。 */
fun JSONObject.str(key: String): String = ToolArgs.str(this, key)
fun JSONObject.strOr(key: String, default: String): String = ToolArgs.strOr(this, key, default)
fun JSONObject.lower(key: String, default: String = ""): String = ToolArgs.lower(this, key, default)
fun JSONObject.intIn(key: String, default: Int, min: Int, max: Int): Int = ToolArgs.intIn(this, key, default, min, max)
fun JSONObject.intAtLeast(key: String, default: Int, min: Int): Int = ToolArgs.intAtLeast(this, key, default, min)
fun JSONObject.requireStr(key: String): String? = ToolArgs.requireStr(this, key)
