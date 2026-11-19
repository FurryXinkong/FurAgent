package net.xinkong.furagent.shared.util

/**
 * 压缩回归评测契约（R6）。
 *
 * 问题背景：报告指出「不知道长会话信息是否被正确保留」——压缩摘要可能丢失关键事实，
 * 而现有测试只验证压缩"能跑"，不验证"保留了什么"。
 *
 * 本对象定义压缩评测的**契约与判定**，不实现压缩算法：
 * 调用方喂入「原始关键点 + 压缩结果」，得到保留率与缺失项，供评测使用。
 */
object CompactionRegression {

    data class Result(
        val total: Int,
        val retained: Int,
        val missing: List<String>,
        val retentionRate: Double,
    ) {
        val passed: Boolean get() = retentionRate >= MIN_RETENTION
    }

    const val MIN_RETENTION = 0.80

    /**
     * 评测压缩保留率。关键点匹配采用「规范化子串」——不要求逐字一致，
     * 但必须保留可识别的核心信息（文件名、结论、数字等）。
     */
    fun evaluate(keyPoints: List<String>, compactedText: String): Result {
        if (keyPoints.isEmpty()) return Result(0, 0, emptyList(), 1.0)
        val norm = compactedText.replace(Regex("\\s+"), "")
        val missing = keyPoints.filter { key ->
            val k = key.replace(Regex("\\s+"), "")
            k.isBlank() || k !in norm
        }
        val retained = keyPoints.size - missing.size
        return Result(
            total = keyPoints.size,
            retained = retained,
            missing = missing,
            retentionRate = retained.toDouble() / keyPoints.size,
        )
    }
}
