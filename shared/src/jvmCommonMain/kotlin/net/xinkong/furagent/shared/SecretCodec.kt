package net.xinkong.furagent.shared

import net.xinkong.furagent.shared.SecretCodec.MAX_NESTING
import java.util.*

/**
 * API Key 混淆工具。
 *
 * 伪装：混淆后格式是 "sk-<base64>"，看起来就像一把正常的 API Key。
 * 强度：XOR + Base64，密钥内置。仅防肉眼，不防有心人。
 *
 * 反混淆的可靠性：
 *   混淆前的原文前面加了 2 字节魔术标记 [0x01, 0x02]，
 *   反混淆时只有魔术标记匹配才认为是混淆数据，否则原样返回（兼容明文 sk-xxx）。
 *
 * 幂等性（重要）：
 *   obfuscate 会先把输入解到明文再只包一层；deobfuscate 会循环解开多层嵌套。
 *   这样即使上层误把混淆串当明文反复写入，也不会 51 → 459 越滚越长，
 *   已经坏掉的历史配置也能在读取时自动还原。
 */
object SecretCodec {

    private const val KEY = "heywhyulookme"
    private const val PREFIX = "sk-"
    private val MAGIC = byteArrayOf(0x01, 0x02)
    /** 历史坏数据最多允许嵌套多少层，循环解密时用它兜底防死循环。 */
    private const val MAX_NESTING = 12

    /**
     * 幂等混淆：输入若已经是混淆串（包括历史遗留的多层嵌套），
     * 先还原成明文，再只加密一层。
     *
     * 这道归一化是「每保存一次配置就把值再包一层」的根本修复：
     * 上层偶尔会把磁盘上的混淆串当成明文传回来（脚本元数据解析失败、
     * UI 留空保留原值、AI 误写配置文件……），旧实现无条件再包一层，
     * 值越滚越长，脚本最终拿到的始终是密文。
     */
    fun obfuscate(plain: String): String {
        if (plain.isBlank()) return ""
        // 先解到明文：对明文是 no-op，对密文（含多层）是还原。
        val body = deobfuscate(plain).toByteArray(Charsets.UTF_8)
        return try {
            val key = KEY.toByteArray(Charsets.UTF_8)
            val data = ByteArray(MAGIC.size + body.size)
            System.arraycopy(MAGIC, 0, data, 0, MAGIC.size)
            System.arraycopy(body, 0, data, MAGIC.size, body.size)
            val out = ByteArray(data.size)
            for (i in data.indices) {
                out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            PREFIX + Base64.getEncoder().encodeToString(out)
        } catch (_: Exception) {
            ""
        }
    }

    /** 只解一层；不是本工具产出的混淆串则原样返回（对明文幂等）。 */
    private fun deobfuscateOnce(encoded: String): String {
        if (encoded.isBlank()) return encoded
        if (!encoded.startsWith(PREFIX)) return encoded
        return try {
            val payload = encoded.removePrefix(PREFIX)
            val data = Base64.getDecoder().decode(payload)
            if (data.size < MAGIC.size) return encoded
            val key = KEY.toByteArray(Charsets.UTF_8)
            val out = ByteArray(data.size)
            for (i in data.indices) {
                out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            if (out[0] != MAGIC[0] || out[1] != MAGIC[1]) return encoded
            String(out, MAGIC.size, out.size - MAGIC.size, Charsets.UTF_8)
        } catch (_: Exception) {
            encoded
        }
    }

    /**
     * 解密到明文。循环解开历史遗留的多层嵌套（最多 [MAX_NESTING] 层），
     * 因此已经坏掉的 sk-<多层混淆> 配置无需手动清空即可自动恢复。
     * 普通明文解不动，原样返回，所以对所有配置值统一调用都是安全的。
     */
    fun deobfuscate(encoded: String): String {
        if (encoded.isBlank()) return ""
        var cur = encoded
        repeat(MAX_NESTING) {
            val next = deobfuscateOnce(cur)
            if (next == cur) return cur
            cur = next
        }
        return cur
    }

    /** 是否是本工具产出的混淆串（诊断 / 日志用）。 */
    fun isObfuscated(s: String): Boolean = deobfuscateOnce(s) != s
}
