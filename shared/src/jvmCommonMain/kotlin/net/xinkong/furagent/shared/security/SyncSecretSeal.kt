package net.xinkong.furagent.shared.security

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 同步包的端到端封装：用接收端公钥派生共享密钥，密文只有对端能解开。
 *
 * nonce 由 HMAC(sharedKey, 明文) 的前 12 字节确定：同样的明文与对端密钥永远
 * 得到同样的密文，保证 SyncBundle.fingerprint() 稳定，不会每 15 秒空转。
 * 不同明文的 nonce 碰撞概率可忽略，因此不会造成 GCM 的 nonce 重用问题。
 */
object SyncSecretSeal {
    private const val PREFIX = "seal2:"
    private val MAGIC = byteArrayOf(0x53, 0x45)

    fun seal(plain: String, peerPublicBase64: String): String {
        if (plain.isBlank() || peerPublicBase64.isBlank()) return plain
        val key = DeviceKeyExchange.sharedSecretWith(peerPublicBase64)
        val body = MAGIC + plain.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val nonce = mac.doFinal(body).copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val encrypted = cipher.doFinal(body)
        val out = ByteArray(nonce.size + encrypted.size)
        System.arraycopy(nonce, 0, out, 0, nonce.size)
        System.arraycopy(encrypted, 0, out, nonce.size, encrypted.size)
        return PREFIX + Base64.getEncoder().encodeToString(out)
    }

    fun unseal(text: String, peerPublicBase64: String): String {
        if (!text.startsWith(PREFIX)) return text
        if (peerPublicBase64.isBlank()) error("同步包已加密，但对端公钥不可用，无法解封")
        val key = DeviceKeyExchange.sharedSecretWith(peerPublicBase64)
        val data = try {
            Base64.getDecoder().decode(text.removePrefix(PREFIX))
        } catch (e: Exception) { error("同步包密封格式非法：${e.message}") }
        if (data.size < 12 + 16 + MAGIC.size) error("同步包密封数据过短")
        val nonce = data.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val out = cipher.doFinal(data.copyOfRange(12, data.size))
        if (out.size < MAGIC.size || out[0] != MAGIC[0] || out[1] != MAGIC[1]) {
            error("同步包密封标记不匹配")
        }
        return String(out, MAGIC.size, out.size - MAGIC.size, Charsets.UTF_8)
    }
}
