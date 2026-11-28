package net.xinkong.furagent.shared.util

import net.xinkong.furagent.shared.i18n.Localization

/**
 * 协议文案 → 用户展示文案。
 *
 * 设计背景（用户决策）：
 *   - 给 AI 的输入协议统一英文（英文训练数据更多，指令更准确）；
 *   - 给用户的输出走 i18n，中文系统看中文、英文系统看英文；
 *   - 因此工具返回的协议性文案在 content 里存英文（AI 读），
 *     UI 展示时经过本函数转成用户语言。
 *
 * 三层映射（规则全部来自 [ProtocolText] 唯一真相源，永不与工具文案漂移）：
 *   1. EXACT   整条状态词精确匹配（如 "Not connected"）
 *   2. PREFIX  消息前缀匹配，动态尾部原样保留（如 "Failed: <动态错误>"）
 *   3. PHRASES 中间固定短语替换，动态数据（路径/名字/数字）保持原样
 *
 * 只翻译协议性文案，动态数据本身没有语言属性，强行翻译反而破坏可读性。
 */
object ProtocolDisplay {

    /** 历史遗留的英文用户否决协议（尚未迁入 ProtocolText 的规则，保留兼容）。 */
    private val LEGACY_REJECT_RULES: List<Pair<String, String>> = listOf(
        "User rejected the deletion" to "proto.user_rejected_delete",
        "User rejected the creation" to "proto.user_rejected_create",
        "User rejected the rename" to "proto.user_rejected_rename",
        "User rejected the copy" to "proto.user_rejected_copy",
        "User rejected the edit" to "proto.user_rejected_edit",
        "User rejected the compression" to "proto.user_rejected_zip",
        "User rejected the extraction" to "proto.user_rejected_unzip",
        "User rejected the save" to "proto.user_rejected_save",
        "User rejected the download" to "proto.user_rejected_download",
        "User rejected the restore" to "proto.user_rejected_restore",
        "User rejected the remote tool call" to "proto.reject_remote_call",
        "User rejected the screen action" to "proto.reject_screen",
        "User rejected the command execution" to "proto.reject_command",
        "User rejected the execution" to "proto.reject_execute",
        "User rejected the installation" to "proto.reject_install",
        "User rejected the write" to "proto.reject_write",
        "User rejected running Python code" to "proto.reject_python_code",
        "User rejected running the Python file" to "proto.reject_python_file",
        "User rejected running the script" to "proto.reject_run_script",
        "User rejected the bulk replace" to "proto.reject_bulk_replace",
        "User rejected the operation" to "proto.user_rejected_generic",
        "User rejected" to "proto.user_rejected_generic",
    )

    /** 短语替换用正则：加英文单词边界，避免误伤路径/名字里的同形子串。按长度降序。 */
    private val PHRASE_REGEX: List<Pair<Regex, String>> = ProtocolText.PHRASES.map { (phrase, key) ->
        val escaped = Regex.escape(phrase)
        val bounded = if (phrase.first().isLetterOrDigit()) """(?<![A-Za-z])$escaped""" else escaped
        val trailing = if (phrase.last().isLetterOrDigit()) """(?![A-Za-z])""" else ""
        Regex(bounded + trailing, RegexOption.IGNORE_CASE) to key
    }

    /**
     * 把英文协议文案转成当前 i18n 语言的展示文案。
     * 无匹配规则时原样返回（动态数据或未知文案不翻译）。
     */
    fun localize(text: String): String {
        if (text.isBlank()) return text
        // 历史遗留中文协议：整条原样返回（过渡期兼容）。
        // 判据是「首字符非 ASCII」，而非全文含中文——新式英文协议常带中文动态数据
        // （如中文服务器名/文件名），不能因为尾部有中文就放弃翻译协议前缀。
        if (text.firstOrNull()?.code?.let { it > 0x7f } == true) return text

        // 1) 整条精确匹配
        val trimmed = text.trim()
        ProtocolText.EXACT.firstOrNull { trimmed.equals(it.first, ignoreCase = true) }?.let {
            return Localization.t(it.second)
        }

        // 2) 前缀匹配：命中后保留动态尾部，尾部再走短语替换。
        // 关键安全约束：只有在文本**已经命中协议前缀**时才做短语替换。
        // 否则 read_file / memory / diary 返回的任意用户内容里若恰好出现
        // "Set" / "Note" 这类词，全文替换会把用户自己的文字改得面目全非。
        val prefixRules = LEGACY_REJECT_RULES + ProtocolText.PREFIX
        for ((prefix, key) in prefixRules) {
            if (text.startsWith(prefix, ignoreCase = true)) {
                val rest = text.substring(prefix.length).trimStart(' ', ':', ';', '，', '；').trim()
                val head = Localization.t(key)
                return if (rest.isNotBlank()) "$head: ${applyPhrases(rest)}" else head
            }
        }

        // 3) 未命中任何协议前缀：视为动态数据/用户内容，原样返回。
        return text
    }

    private fun applyPhrases(text: String): String {
        var out = text
        for ((regex, key) in PHRASE_REGEX) {
            if (regex.containsMatchIn(out)) {
                out = regex.replace(out) { Localization.t(key) }
            }
        }
        return out
    }

    /**
     * 用于 UI 失败原因展示：先取原因，再本地化协议前缀。
     */
    fun localizedFailureReason(result: String): String {
        val reason = extractFailureReason(result)
        return localize(reason)
    }
}
