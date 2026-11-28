package net.xinkong.furagent.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import net.xinkong.furagent.shared.security.DeviceRootKey
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/**
 * Android 端设备根密钥注入。
 *
 * Android Keystore 里的 AES 密钥不可导出，用它包住一把 32 字节随机密钥后落盘；
 * 解密必须在本机 Keystore 中完成。Keystore 不可用时回退到 HWID + PBKDF2。
 */
object AndroidDeviceKey {
    private const val ALIAS = "furagent_device_root"
    private const val KEY_FILE = "device_key.bin"
    private const val KEY_LEN = 32

    fun install(context: Context) {
        val key = try { loadOrCreate(context.applicationContext) } catch (_: Exception) { null }
        DeviceRootKey.configure(
            key,
            {
                val androidId = try {
                    android.provider.Settings.Secure.getString(
                        context.applicationContext.contentResolver,
                        android.provider.Settings.Secure.ANDROID_ID
                    ) ?: ""
                } catch (_: Exception) { "" }
                listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL, androidId).joinToString("|")
            },
            { File(context.applicationContext.filesDir, "security") }
        )
    }

    private fun loadOrCreate(context: Context): ByteArray? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(spec)
                generateKey()
            }
        }
        val secret = (store.getEntry(ALIAS, null) as KeyStore.SecretKeyEntry).secretKey
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val f = File(context.filesDir, "security/$KEY_FILE")
        if (f.isFile) {
            cipher.init(Cipher.DECRYPT_MODE, secret)
            return cipher.doFinal(f.readBytes())
        }
        val key = ByteArray(KEY_LEN)
        SecureRandom().nextBytes(key)
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        f.parentFile?.mkdirs()
        f.writeBytes(cipher.doFinal(key))
        return key
    }
}
