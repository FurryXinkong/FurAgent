package net.xinkong.furagent.shared.util

import java.security.MessageDigest

/**
 * HTTP token 短码派生（双端共用）。
 *
 * 完全相同的 deriveShortCode 实现（共 2 处）。现统一到这里。
 *
 * 算法：SHA-256(token) 的前 6 字节转 16 进制大写（12 位）。
 *  - 单向：知道短码无法反推 token
 *  - 稳定：同一 token 永远得同一短码
 *  - 强度：48 bit 短码，配合 PairGuard 的限速，在线枚举不可行；
 *    人工配对用 derivePairCode 的三组数字。
 */
object HttpTokenCodec {

    /**
     * 三组数字配对码：SHA-256 的三个字节各取 0..99，共 6 位十进制。
     * 展示为 "AB CD EF"，用户在手机端输入同一组数字即可换取 token。
     * 6 位数字（约百万分之一）配合 PairGuard 限速足以防在线枚举，
     * 且比 12 位 HEX 更适合人工比对。
     */
    fun derivePairCode(token: String): String {
        if (token.isBlank()) return ""
        return try {
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8))
            (0 until 3).joinToString("") { "%02d".format((hash[it].toInt() and 0xFF) % 100) }
        } catch (_: Exception) { "" }
    }

    fun deriveShortCode(token: String): String {
        if (token.isBlank()) return ""
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val hash = md.digest(token.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder()
            // 必须 mask 到 0xFF：Byte 直接装 Int 会符号扩展成 FFFFFF85 这类 8 位串。
            // 12 位 HEX 与 DirectDeviceCodec 的 length in 4..12 判据配套。
            for (i in 0 until 6) sb.append("%02X".format(hash[i].toInt() and 0xFF))
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }
}
