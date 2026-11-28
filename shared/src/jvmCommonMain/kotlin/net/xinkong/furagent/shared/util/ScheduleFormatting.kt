package net.xinkong.furagent.shared.util

/** 定时任务展示文本的纯格式化逻辑，两端 ScheduleStore 只做委托。 */
object ScheduleFormatting {
    fun formatInterval(seconds: Int): String = when {
        seconds <= 0 -> "未设置"
        seconds < 60 -> "每 $seconds 秒"
        seconds % 3600 == 0 -> "每 ${seconds / 3600} 小时"
        seconds % 60 == 0 -> "每 ${seconds / 60} 分钟"
        else -> "每 $seconds 秒"
    }
}
