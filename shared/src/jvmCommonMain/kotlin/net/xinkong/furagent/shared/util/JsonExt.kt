package net.xinkong.furagent.shared.util

import org.json.JSONObject

/**
 * JSONObject 布尔值解析扩展（双端唯一真相源）。
 *
 * 原先手机 ScreenTools 和桌面 ScreenTools 各写一份逐字相同的实现，
 * 只因 import 包名不同而无法共用。抽到 shared 后两端统一调用。
 */
fun JSONObject.optBooleanOrNull(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return when (val v = opt(key)) {
        is Boolean -> v
        is String -> when (v.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> null
        }
        is Number -> v.toInt() != 0
        else -> null
    }
}
