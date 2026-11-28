package net.xinkong.furagent.shared.util

/**
 * 工具返回是否算"失败"。
 *
 * 契约见 README 4.12 / 15.1：
 *   1. 以 "失败" 开头（中文协议）或 "Failed"/"Error" 开头（英文协议）
 *   2. 等于 "已取消" / "Cancelled"
 *   3. 包含特定的关键词
 *
 * 冗余统一 #3 三端统一到这一处。
 *
 * 双语兼容（协议英文化过渡期）：AI 输入协议逐步从中文切到英文，
 * 工具返回可能同时出现中文标记（「失败：」「用户已拒绝」）与英文标记
 * （"Failed to...", "User rejected"）。这里两套都认，保证过渡期行为不退化。
 */
/**
 * Authoritative tool-call failure check.
 *
 * Desktop tools return ToolResult(success, output) where `success` is the authoritative flag;
 * string heuristics alone miss failures such as ToolResult.fail("未提供 path") that carry no
 * failure keyword, which used to break failure counting, is_error marking and user-rejection
 * handling. Pass `success` whenever a ToolResult is available.
 *
 * Android tools return a plain String with no success flag; pass null (or omit) to fall back
 * to the text heuristics via isToolFailure.
 */
fun isToolCallFailure(output: String, success: Boolean?): Boolean {
    if (success != null) return !success
    return isToolFailure(output)
}

fun isToolFailure(result: String): Boolean {
    if (result.startsWith("失败")) return true
    if (result == "已取消") return true
    // 英文协议失败标记
    if (result.startsWith("Failed", ignoreCase = true)) return true
    if (result.startsWith("Error", ignoreCase = true)) return true
    if (result.equals("Cancelled", ignoreCase = true)) return true

    // 防误判 下面这些关键词只在"结果开头"附近匹配。
    // 原因：工具成功返回的正文里可能恰好包含"异常：""权限不足"等字样
    // （比如读日志、读代码、读报错文本），若全文 contains 会被误判成失败，
    // 进而触发"连续失败 3 次中断"，把正常任务打断。
    // 真正的失败信息一定出现在结果最前面，所以只看开头 200 字符。
    val head = if (result.length > 200) result.substring(0, 200) else result
    if (head.contains("bad base-64")) return true
    if (head.contains("执行异常")) return true
    if (head.contains("工具执行异常")) return true
    // 英文：权限不足 / 未找到
    if (head.contains("Permission denied", ignoreCase = true)) return true
    if (head.contains("not found", ignoreCase = true)) return true
    // 通用词只在首行匹配。工具成功返回的正文（读日志、读代码、读报错文本）
    // 里也会出现「异常：」「权限不足」等字样，全文 contains 会把成功误判为失败，
    // 触发「连续失败 3 次中断」。
    val firstLine = result.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    // 超时原先漏判：模型会把「请求超时」当成功，既不重试也不报告用户。
    // 只看首行，避免读日志类工具正文里的 timeout 字样造成误判。
    if (firstLine.contains("超时")) return true
    if (firstLine.contains("timed out", ignoreCase = true)) return true
    if (firstLine.contains("timeout", ignoreCase = true)) return true
    if (firstLine.startsWith("异常：")) return true
    if (firstLine.startsWith("权限不足")) return true
    if (firstLine.startsWith("操作取消")) return true
    // 英文首行失败/异常前缀
    if (firstLine.startsWith("Exception:", ignoreCase = true)) return true
    if (firstLine.startsWith("Permission denied", ignoreCase = true)) return true
    if (firstLine.startsWith("Cancelled", ignoreCase = true)) return true
    // 统一「动词+失败/异常/错误：」前缀（如「删除失败：」「截图异常：」「生图失败：」）。
    // 只匹配首行、且失败词出现在开头 10 字内——正文里（读日志/读代码）即便有
    // 「失败：」也不在首行开头，不会误判。修复此前这类返回被当成成功的 BUG。
    // 冒号不是唯一分隔符：「操作失败，文件未改动」同样是失败。
    val xxFailure = Regex("^[^\\n：:]{0,10}?(失败|异常|错误)[：:，,]")
    if (xxFailure.containsMatchIn(firstLine)) return true
    // 英文 "Action failed:" / "xxx error:" 形式：首行前 30 字符内的 failed/error/exception + 冒号
    val enFailure = Regex("^.{0,30}?\\b(failed|error|exception|denied)\\b\\s*[:!.,]", RegexOption.IGNORE_CASE)
    return enFailure.containsMatchIn(firstLine)
}

/**
 * 从工具失败结果中提取简短原因摘要（最多 50 字符），用于 UI 显示。
 * 返回空串表示无法提取有意义的原因。
 */
fun extractFailureReason(result: String): String {
    if (result == "已取消") return "已取消"
    // 取第一行非空内容，截断到 50 字符。
    // 用 firstOrNull { it.isNotBlank() } 与 isToolFailure 口径一致——
    // 后者只看非空首行，前者若取到空白行会导致判定为"失败"但提取不出原因。
    val firstLine = result.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return ""
    if (firstLine.length <= 50) return firstLine
    return firstLine.substring(0, 47) + "…"
}

/**
 * 工具返回是否表示"用户主动否决"（与 isToolFailure 区分：
 * 用户否决不算工具自身出错，AI 应停下而不是重试）。
 * 双语兼容：中文「用户已拒绝」/ 英文 "User rejected"。
 */
fun isUserRejected(result: String): Boolean =
    result.contains("用户已拒绝") || result.contains("用户拒绝") ||
        result.contains("User rejected", ignoreCase = true) ||
        result.contains("user cancelled", ignoreCase = true) ||
        result.contains("user declined", ignoreCase = true)
