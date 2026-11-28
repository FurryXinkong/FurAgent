package net.xinkong.furagent.shared

import net.xinkong.furagent.shared.security.DeviceRootKey
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * API Key / secret 配置的设备绑定加密。
 *
 * 格式：sk2:<base64( version | salt[16] | nonce[12] | AES-GCM( MAGIC + 明文 ) )>
 *  - 密钥 = HMAC-SHA256(设备根密钥, salt)，每次加密使用新的随机 salt/nonce；
 *  - GCM 同时提供机密性与完整性，篡改会直接解密失败；
 *  - 历史 sk-<Base64(XOR)> 只在读取时迁移，写回自动升级为 sk2。
 *
 * [obfuscate] 幂等：输入若已是密文（含历史多层嵌套）先解到明文再只包一层；
 * 密文存在但当前设备解不开时**原样返回**，绝不重复包壳——重复包壳会让密钥
 * 越存越长、最终永远解不开，这正是 API Key 被"重复加密"的根因。
 *
 * 读取方必须用 [decryptOrNull]：封印串解不开时返回 null，避免把密文当明文
 * 发给服务端（表现为 401 invalid api key）。
 */
object SecretCodec {
    private const val PREFIX = "sk2:"
    private const val LEGACY_PREFIX = "sk-"
    private const val VERSION: Byte = 2
    private val MAGIC = byteArrayOf(0x01, 0x02)
    private const val SALT_LEN = 16
    private const val NONCE_LEN = 12
    private const val TAG_BITS = 128
    private const val MAX_NESTING = 12
    private const val LEGACY_KEY = "heywhyulookme"
    private val random = SecureRandom()

    fun obfuscate(plain: String): String {
        if (plain.isBlank()) return ""
        // 解不开的封印串原样保留：再包一层只会让嵌套越来越深，永远解不开。
        val body = (decryptOrNull(plain) ?: return plain).toByteArray(Charsets.UTF_8)
        return try {
            val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
            val nonce = ByteArray(NONCE_LEN).also { random.nextBytes(it) }
            val data = ByteArray(MAGIC.size + body.size)
            System.arraycopy(MAGIC, 0, data, 0, MAGIC.size)
            System.arraycopy(body, 0, data, MAGIC.size, body.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, dataKey(salt), GCMParameterSpec(TAG_BITS, nonce))
            val encrypted = cipher.doFinal(data)
            val out = ByteArray(1 + salt.size + nonce.size + encrypted.size)
            out[0] = VERSION
            System.arraycopy(salt, 0, out, 1, salt.size)
            System.arraycopy(nonce, 0, out, 1 + salt.size, nonce.size)
            System.arraycopy(encrypted, 0, out, 1 + salt.size + nonce.size, encrypted.size)
            PREFIX + Base64.getEncoder().encodeToString(out)
        } catch (_: Exception) {
            ""
        }
    }

    private fun deobfuscateOnce(encoded: String): String {
        if (encoded.isBlank()) return encoded
        if (encoded.startsWith(PREFIX)) {
            return try {
                val data = Base64.getDecoder().decode(encoded.removePrefix(PREFIX))
                if (data.size < 1 + SALT_LEN + NONCE_LEN + TAG_BITS / 8 + MAGIC.size || data[0] != VERSION) {
                    return encoded
                }
                val salt = data.copyOfRange(1, 1 + SALT_LEN)
                val nonce = data.copyOfRange(1 + SALT_LEN, 1 + SALT_LEN + NONCE_LEN)
                val encrypted = data.copyOfRange(1 + SALT_LEN + NONCE_LEN, data.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, dataKey(salt), GCMParameterSpec(TAG_BITS, nonce))
                val out = cipher.doFinal(encrypted)
                if (out.size < MAGIC.size || out[0] != MAGIC[0] || out[1] != MAGIC[1]) return encoded
                String(out, MAGIC.size, out.size - MAGIC.size, Charsets.UTF_8)
            } catch (_: Exception) {
                encoded
            }
        }
        if (encoded.startsWith(LEGACY_PREFIX)) {
            return try {
                val data = Base64.getDecoder().decode(encoded.removePrefix(LEGACY_PREFIX))
                val key = LEGACY_KEY.toByteArray(Charsets.UTF_8)
                if (data.size < MAGIC.size) return encoded
                val out = ByteArray(data.size)
                for (i in data.indices) out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
                if (out[0] != MAGIC[0] || out[1] != MAGIC[1]) return encoded
                String(out, MAGIC.size, out.size - MAGIC.size, Charsets.UTF_8)
            } catch (_: Exception) {
                encoded
            }
        }
        return encoded
    }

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

    /**
     * 是否是一段封印串。
     *  - sk2: 前缀无条件算封印（新版格式，真实明文 Key 不会以它开头）；
     *  - sk- 与真实 API Key 前缀相同，只有当 legacy XOR 解码成功、magic 匹配时才算封印。
     */
    fun isSealed(s: String): Boolean =
        s.startsWith(PREFIX) || (s.startsWith(LEGACY_PREFIX) && deobfuscateOnce(s) != s)

    /** 是封印串，但当前设备密钥解不开（设备密钥漂移 / 数据损坏）。 */
    fun isUndecryptable(s: String): Boolean = s.startsWith(PREFIX) && decryptOrNull(s) == null

    /**
     * 解密成明文。
     *  - 非封印串（明文）原样返回，保持幂等；
     *  - 封印串能解开 → 返回明文；
     *  - 封印串解不开 → 返回 null，调用方必须置空并提示用户重新输入。
     */
    fun decryptOrNull(encoded: String): String? {
        if (encoded.isBlank()) return ""
        if (!isSealed(encoded)) return encoded
        val decoded = deobfuscate(encoded)
        return if (isSealed(decoded)) null else decoded
    }

    fun isObfuscated(s: String): Boolean = isSealed(s)

    private fun dataKey(salt: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(DeviceRootKey.current(), "HmacSHA256"))
        return SecretKeySpec(mac.doFinal(salt), "AES")
    }
}
