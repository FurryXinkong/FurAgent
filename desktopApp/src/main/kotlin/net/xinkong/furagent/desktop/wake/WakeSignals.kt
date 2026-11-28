package net.xinkong.furagent.desktop.wake

import net.xinkong.furagent.shared.util.describe

import net.xinkong.furagent.desktop.system.UiaScreenController
import net.xinkong.furagent.desktop.system.native.Win32Native
import net.xinkong.furagent.shared.wake.WakeSchedule
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 醒来时能"看到"的东西。
 *
 * 只在需要时采集（醒来的那一刻），不做常驻轮询 —— 采屏幕文字要走一遍 UI 树，
 * 成本不低，没必要每 5 秒跑一次。
 *
 * 每一项都由作息配置开关控制；关掉的项直接不采，也不进提示词。
 * 敏感窗口（密码管理器等）命中黑名单时 [Snapshot.blocked] 为 true，引擎会直接静默。
 */
object WakeSignals {

    data class Snapshot(
        val takenAt: Long,
        val idleSeconds: Long,
        val process: String,
        val windowTitle: String,
        val fullscreen: Boolean,
        val screenText: String,
        val screenTextError: String = "",
        val blocked: Boolean = false
    ) {
        /** 用户在不在（按 60 秒内有过输入算在）。 */
        val userPresent: Boolean get() = idleSeconds in 0..60
    }

    suspend fun collect(schedule: WakeSchedule, log: (String) -> Unit = {}): Snapshot {
        val now = System.currentTimeMillis()
        val idle = if (schedule.signals.idle) Win32Native.idleSeconds() else -1L
        val win = if (schedule.signals.window) Win32Native.foregroundWindow() else null
        val process = win?.process.orEmpty()
        val title = win?.title.orEmpty()
        val blocked = schedule.isBlockedWindow(process, title)
        // 敏感窗口连全屏判定都不用做，直接返回
        val fullscreen = if (blocked) false else Win32Native.isForegroundFullscreen()

        var text = ""
        var textError = ""
        if (schedule.signals.screenText && !blocked) {
            try {
                // 节点上限固定 600：这是性能参数，不该让用户在设置里猜数字。
                val dump = UiaScreenController.dumpScreen(maxDepth = 8, maxNodes = 600)
                text = extractText(dump.nodes.flatMap { listOf(it.text, it.contentDesc) })
            } catch (e: Exception) {
                textError = "${e.describe}"
                log("读取屏幕文字失败：$textError")
            }
        }

        return Snapshot(
            takenAt = now,
            idleSeconds = idle,
            process = process,
            windowTitle = title,
            fullscreen = fullscreen,
            screenText = text,
            screenTextError = textError,
            blocked = blocked
        )
    }

    /** 拼提示词里的"环境"段，空项直接略过。每项一行，不带前缀（WakePrompt 统一加）。 */
    fun describeLines(s: Snapshot): List<String> = buildList {
        if (s.process.isNotBlank() || s.windowTitle.isNotBlank()) {
            val title = if (s.windowTitle.isNotBlank()) " — " + s.windowTitle.take(120) else ""
            add("前台窗口：" + s.process.ifBlank { "未知进程" } + title)
        }
        if (s.idleSeconds >= 0) {
            add("键鼠空闲：" + idleText(s.idleSeconds) + (if (s.userPresent) "（人在）" else "（人可能不在）"))
        }
        if (s.fullscreen) add("前台是全屏窗口")
        if (s.screenText.isNotBlank()) {
            add("屏幕文字摘要：" + s.screenText.take(700))
        } else if (s.screenTextError.isNotBlank()) {
            add("屏幕文字：读取失败（" + s.screenTextError.take(120) + "）")
        }
    }

    fun idleText(seconds: Long): String = when {
        seconds < 0 -> "未知"
        seconds < 60 -> "${seconds} 秒"
        seconds < 3600 -> "${seconds / 60} 分钟"
        else -> "${seconds / 3600} 小时 ${(seconds % 3600) / 60} 分钟"
    }

    fun clock(now: Long = System.currentTimeMillis()): String =
        net.xinkong.furagent.shared.util.DateFormats.formatTime(now)

    /** 屏幕文字去重 + 去噪：UI 树里同一段文案经常重复很多次。 */
    private fun extractText(parts: List<String>): String {
        val seen = LinkedHashSet<String>()
        for (raw in parts) {
            val t = raw.replace(Regex("\\s+"), " ").trim()
            if (t.length < 2) continue
            if (t.all { it.isDigit() || it in "+-:/%.," }) continue
            seen += t
            if (seen.size >= 120) break
        }
        return seen.joinToString(" / ").take(900)
    }
}
