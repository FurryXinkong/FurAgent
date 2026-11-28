package net.xinkong.furagent.shared.security

import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 设备根密钥：OS 能力优先，HWID 派生兜底。
 *
 * 平台启动时注入：
 *  - osKey：Windows DPAPI / Android Keystore 解封出的 32 字节随机密钥；
 *  - fingerprint：设备特征字符串（MAC / 主板序列号 / Android ID 等）；
 *  - baseDir：安全文件目录（桌面 config / 应用 filesDir/security）。
 *
 * OS 不可用时用 HWID + 持久化随机 salt 经 PBKDF2 派生，避免"所有人共用一个
 * 源码里的常量"。注意换硬件会导致旧密文不可解，这是设备绑定密钥的固有代价，
 * 因此密文必须带版本和 provider 信息，未来可平滑引入恢复文件。
 */
object DeviceRootKey {
    private const val SALT_FILE = "device_salt.bin"
    private const val ITERATIONS = 210_000

    @Volatile private var osKey: ByteArray? = null
    @Volatile private var fingerprintProvider: () -> String = { "" }
    @Volatile private var baseDirProvider: () -> File = { File(".") }
    @Volatile private var saltCache: ByteArray? = null

    fun configure(osKey: ByteArray?, fingerprint: () -> String, baseDir: () -> File) {
        this.osKey = osKey?.copyOf()
        this.fingerprintProvider = fingerprint
        this.baseDirProvider = baseDir
        saltCache = null
    }

    fun baseDir(): File = baseDirProvider()

    fun current(): ByteArray = osKey?.copyOf() ?: deriveFromDevice()

    private fun deriveFromDevice(): ByteArray {
        val salt = saltCache ?: loadOrCreateSalt().also { saltCache = it }
        val material = fingerprintProvider().ifBlank { "furagent-unknown-device" } + "|furagent-root-v1"
        val spec = PBEKeySpec(material.toCharArray(), salt, ITERATIONS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun loadOrCreateSalt(): ByteArray {
        val f = File(baseDirProvider(), SALT_FILE)
        if (f.isFile) {
            try {
                val bytes = f.readBytes()
                if (bytes.size == 16) return bytes
            } catch (_: Exception) { }
        }
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return bytes
    }
}
