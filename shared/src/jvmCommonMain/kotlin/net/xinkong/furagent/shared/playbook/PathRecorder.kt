package net.xinkong.furagent.shared.playbook

import net.xinkong.furagent.shared.util.extractFailureReason
import net.xinkong.furagent.shared.util.isToolFailure
import org.json.JSONObject
import java.io.File

/**
 * 一轮任务的执行路径采集器。
 *
 * 只采集「真干活」的工具：tool_search / tool_load 是元工具，diary 是记录行为本身，
 * 它们出现在路径里只会稀释信号。工具失败照记——那正是「弯路」。
 *
 * 采集是纯内存的，落盘在会话结束时由调用方统一触发（见 [persist]），
 * 避免每步都写盘。
 */
class PathRecorder(private val intent: String) {

    private val steps = mutableListOf<Playbook.Step>()
    private var turns = 0
    private var touched = false

    fun beginTurn() {
        turns++
    }

    fun step(tool: String, argsJson: String, result: String) {
        if (tool.isBlank() || tool in IGNORED) return
        touched = true
        if (steps.size >= MAX_STEPS) return
        val ok = !isToolFailure(result)
        steps.add(
            Playbook.Step(
                tool = tool,
                digest = digestOf(argsJson),
                ok = ok,
                reason = if (ok) "" else extractFailureReason(result).take(80)
            )
        )
    }

    /**
     * 落盘。
     *
     * 不值得记录的情况直接返回 null：一次成功的单步调用（例如只是读了个文件）
     * 既没有复用价值，还会把经验库塞满噪声。
     */
    fun persist(root: File): Playbook.Entry? {
        if (!touched) return null
        val snapshot = steps.toList()
        if (snapshot.isEmpty()) return null
        if (snapshot.size == 1 && snapshot[0].ok) return null
        return try {
            Playbook.record(root, intent, snapshot, turns)
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        private const val MAX_STEPS = 24
        private val IGNORED = setOf("tool_search", "tool_load", "diary")
        private val WS = Regex("\\s+")
        private val DIGEST_KEYS = listOf(
            "op", "query", "command", "path", "url", "name", "keyword", "title", "action", "text"
        )

        /**
         * 参数摘要：只留「决定这条路径长什么样」的字段。
         *
         * 不能把整个 args JSON 塞进去——文件内容、大段文本会把签名撑爆，
         * 既占上下文又让匹配失去焦点。
         */
        private fun digestOf(argsJson: String): String {
            if (argsJson.isBlank()) return ""
            val o = try { JSONObject(argsJson) } catch (_: Exception) { return "" }
            val parts = mutableListOf<String>()
            for (k in DIGEST_KEYS) {
                val v = o.optString(k, "").trim()
                if (v.isNotBlank()) parts.add(k + "=" + v.replace(WS, " ").take(36))
            }
            return parts.joinToString(", ").take(90)
        }
    }
}
