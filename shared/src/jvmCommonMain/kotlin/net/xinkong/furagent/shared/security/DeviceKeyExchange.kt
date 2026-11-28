package net.xinkong.furagent.shared.security

import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import net.xinkong.furagent.shared.SecretCodec

/**
 * 设备间端到端封装用的长期 ECDH 密钥对。
 *
 * 私钥与公钥一起用本机设备密钥加密落盘，公钥通过桥接握手交换。同步含凭据的
 * 文件时，发送方用接收方公钥派生共享密钥加密，接收方用自己的私钥解开——
 * 不会出现"A 的 HWID 密钥加密的数据 B 解不开"的问题。
 */
object DeviceKeyExchange {
    private const val FILE_NAME = "ecdh_private.bin"
    @Volatile private var cachedPair: KeyPair? = null

    @Synchronized
    fun localPublicKeyBase64(): String = Base64.getEncoder().encodeToString(loadOrCreate().public.encoded)

    @Synchronized
    fun sharedSecretWith(peerPublicBase64: String): ByteArray {
        if (peerPublicBase64.isBlank()) error("对端公钥为空，无法派生同步密钥")
        val myPublic = localPublicKeyBase64()
        val peer = try {
            val bytes = Base64.getDecoder().decode(peerPublicBase64)
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
        } catch (e: Exception) { error("对端公钥格式非法：${e.message}") }
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(cachedPair!!.private, SecureRandom())
        agreement.doPhase(peer, true)
        val raw = agreement.generateSecret()
        val md = MessageDigest.getInstance("SHA-256")
        md.update(raw)
        md.update(listOf(myPublic, peerPublicBase64).sorted().joinToString("|").toByteArray(Charsets.UTF_8))
        return md.digest()
    }

    private fun loadOrCreate(): KeyPair {
        cachedPair?.let { return it }
        val f = File(DeviceRootKey.baseDir(), FILE_NAME)
        if (f.isFile) {
            try {
                val text = SecretCodec.decryptOrNull(f.readText(Charsets.UTF_8)) ?: ""
                val parts = text.split('|')
                if (parts.size == 2) {
                    val factory = KeyFactory.getInstance("EC")
                    val private = factory.generatePrivate(
                        PKCS8EncodedKeySpec(Base64.getDecoder().decode(parts[0]))
                    )
                    val public = factory.generatePublic(
                        X509EncodedKeySpec(Base64.getDecoder().decode(parts[1]))
                    )
                    KeyPair(public, private).also { cachedPair = it; return it }
                }
            } catch (_: Exception) { }
        }
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val payload = Base64.getEncoder().encodeToString(pair.private.encoded) + "|" +
            Base64.getEncoder().encodeToString(pair.public.encoded)
        f.parentFile?.mkdirs()
        f.writeText(SecretCodec.obfuscate(payload), Charsets.UTF_8)
        cachedPair = pair
        return pair
    }
}
