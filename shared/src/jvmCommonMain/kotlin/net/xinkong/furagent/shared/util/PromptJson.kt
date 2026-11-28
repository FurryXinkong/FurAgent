package net.xinkong.furagent.shared.util

/**
 * 注入 LLM 提示词前的 JSON 字符串转义。
 *
 */
object PromptJson {
    fun escape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .replace("\r", " ")
}
