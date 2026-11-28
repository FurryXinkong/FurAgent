package net.xinkong.furagent.shared.util

/** 手动压缩结果：成功携带摘要，失败携带唯一原因，UI 据此写准确的 system_note。 */
data class ManualCompactResult(
    val summary: String,
    val summarizedCount: Int,
    val savedChars: Int
)

enum class ManualCompactFailure { NO_PROFILE, NO_KEY, NO_CONTENT, LLM_FAILED }

data class ManualCompactOutcome(
    val result: ManualCompactResult? = null,
    val failure: ManualCompactFailure? = null,
    val detail: String? = null
) {
    val succeeded: Boolean get() = result != null
}
