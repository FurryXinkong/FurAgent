package net.xinkong.furagent.shared.util

import net.xinkong.furagent.shared.i18n.Localization

/**
 * 协议文案 → 用户展示文案。
 *
 * 设计背景（用户决策）：
 *   - 给 AI 的输入协议统一英文（"User rejected...", "Failed to..."），因为英文准确性更高；
 *   - 给用户的输出走 i18n，中文系统看中文、英文系统看英文；
 *   - 因此工具返回的协议性文案需要"两套"：content 里存英文协议（AI 读），
 *     UI 展示时经过本函数转成用户语言。
 *
 * 只翻译**协议性前缀/固定文案**，动态数据部分（文件名、路径、错误信息）原样保留——
 * 数据本身没有语言属性，强行翻译反而破坏可读性。
 */
object ProtocolDisplay {

    /** 英文协议前缀 → i18n key（当前语言下的展示文案）。按长度降序匹配，避免前缀冲突。 */
    private val PREFIX_RULES: List<Pair<String, String>> = listOf(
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
        "Failed to " to "proto.failed_to",
        "Error: " to "proto.error_prefix",
        "Cancelled" to "proto.cancelled",
        "Permission denied" to "proto.permission_denied",
        "File not found" to "proto.file_not_found",
    ).sortedByDescending { it.first.length }

    /**
     * 把英文协议文案转成当前 i18n 语言的展示文案。
     * 无匹配规则时原样返回（动态数据或未知文案不翻译）。
     */
    fun localize(text: String): String {
        if (text.isBlank()) return text
        // 中文内容不翻译（过渡期兼容）
        if (text.any { it.code > 0x7f }) return text
        for ((prefix, key) in PREFIX_RULES) {
            if (text.startsWith(prefix, ignoreCase = true)) {
                val rest = text.substring(prefix.length).trimStart(' ', ':', ';', '，', '；').trim()
                val head = Localization.t(key)
                return if (rest.isNotBlank()) "$head: $rest" else head
            }
        }
        return text
    }

    /**
     * 用于 UI 失败原因展示：先取原因，再本地化协议前缀。
     */
    fun localizedFailureReason(result: String): String {
        val reason = extractFailureReason(result)
        return localize(reason)
    }
}
