package net.xinkong.furagent.shared.ui

import net.xinkong.furagent.shared.i18n.Localization

/**
 * 定时任务条件的"人话"元数据。
 *
 * 目标：普通用户只看到能理解的条件与选项，不再出现包名 / 进程名 / 正则 / true 这类
 * 技术值。求值层仍使用原来的 type/value 协议，UI 负责双向翻译。
 */
object ConditionUi {
    /** 普通用户可见的条件类型（技术型条件保留在后端，UI 不再暴露）。 */
    val visibleTypes = listOf(
        "time_between", "weekday_in", "battery_level",
        "is_charging", "wifi_connected", "wifi_ssid",
        "screen_on", "network_available"
    )

    val booleanTypes = setOf("is_charging", "wifi_connected", "screen_on", "network_available")

    fun isBoolean(type: String): Boolean = type in booleanTypes

    fun labelKey(type: String): String = when (type) {
        "time_between" -> "ui.time_range"
        "weekday_in" -> "ui.day_of_week"
        "battery_level" -> "ui.cond_battery_level"
        "is_charging" -> "ui.cond_is_charging"
        "wifi_connected" -> "ui.cond_wifi_connected"
        "wifi_ssid" -> "ui.cond_wifi_ssid"
        "screen_on" -> "ui.cond_screen_on"
        "network_available" -> "ui.network_available"
        else -> type
    }

    fun hintKey(type: String): String? = when (type) {
        "time_between" -> "ui.e_g_09_00_18_00"
        "weekday_in" -> "ui.condition_weekdays_hint"
        "battery_level" -> "ui.condition_battery_hint"
        "wifi_ssid" -> "ui.cond_e_g_wifi"
        else -> null
    }

    /** 把协议值翻译成用户能读懂的一句话。 */
    fun display(type: String, value: String): String = when {
        isBoolean(type) -> if (value.lowercase() in setOf("true", "1", "yes", "是", "on")) Localization.t("ui.condition_yes") else Localization.t("ui.condition_no")
        type == "weekday_in" -> value.split(",").mapNotNull { it.trim().toIntOrNull() }
            .map { d -> "周" + ("一二三四五六日".getOrNull(d - 1)?.toString() ?: "") }
            .joinToString("、").ifBlank { value }
        type == "battery_level" -> "$value%"
        else -> value
    }
}
