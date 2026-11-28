package net.xinkong.furagent.desktop.system

import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * 短命令进程执行（探测版本、取一行输出）。
 *
 * 统一 redirectErrorStream、超时强杀、UTF-8 输出，避免某处忘记 destroyForcibly
 * 留下僵尸进程，或「先读流后 waitFor」在大输出时死锁。
 *
 * 复杂场景（需要双流分离 / stdin / 实时输出，如 PythonTools.runProcess）
 * 不使用本工具，保留各自实现。
 */
object ProcUtil {

    data class Outcome(
        val stdout: String,
        val exitCode: Int,
        val timedOut: Boolean
    ) {
        /** 超时或非 0 退出视为无有效输出。 */
        fun firstNonBlankLine(limit: Int = 120): String =
            if (timedOut || exitCode != 0) ""
            else stdout.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }?.take(limit) ?: ""
    }

    fun runCapture(
        command: List<String>,
        timeoutSec: Long = 4,
        charset: Charset = Charsets.UTF_8
    ): Outcome? = try {
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            p.destroyForcibly()
            Outcome("", -1, timedOut = true)
        } else {
            val out = p.inputStream.bufferedReader(charset).readText()
            Outcome(out, p.exitValue(), timedOut = false)
        }
    } catch (_: Exception) {
        null
    }
}
