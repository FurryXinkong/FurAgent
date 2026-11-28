package net.xinkong.furagent.desktop.security

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinCrypt
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.getSystemHostname
import net.xinkong.furagent.desktop.data.primaryMacAddress
import net.xinkong.furagent.shared.security.DeviceRootKey
import java.io.File
import java.security.SecureRandom

private interface Crypt32Api : Library {
    fun CryptProtectData(
        pDataIn: WinCrypt.DATA_BLOB,
        szDataDescr: String?,
        pOptionalEntropy: Pointer?,
        pvReserved: Pointer?,
        pPromptStruct: Pointer?,
        dwFlags: Int,
        pDataOut: WinCrypt.DATA_BLOB
    ): Boolean

    fun CryptUnprotectData(
        pDataIn: WinCrypt.DATA_BLOB,
        ppszDataDescr: Pointer?,
        pOptionalEntropy: Pointer?,
        pvReserved: Pointer?,
        pPromptStruct: Pointer?,
        dwFlags: Int,
        pDataOut: WinCrypt.DATA_BLOB
    ): Boolean
}

/**
 * 桌面端设备根密钥注入。
 *
 * Windows 上用 DPAPI 的 CryptProtectData 把一把 32 字节随机密钥封成可持久化的 blob，
 * 由当前 Windows 账户 + 机器共同保护，而不是写死在源码里。
 * DPAPI 不可用时返回 null，由 DeviceRootKey 回退到 HWID + PBKDF2。
 *
 * ⚠️ 曾经用 CryptProtectMemory 做这件事，这是错的：
 * 那组函数是为「短期内存保护」设计的，就地加解密、填充块随机化，
 * 不保证同一份密文每次解密都得到同一明文。实测同一文件连续两次解出
 * 完全不同（057fae90 / 45cb0a91）——后果是下一次启动读回的设备密钥
 * 与上次加密时无关，所有 sk2: 密文（API Key）全部解不开并被置空。
 * 持久化必须用 CryptProtectData：它有完整性校验，密文一致、明文一致。
 */
object DesktopDeviceKey {
    private const val KEY_FILE = "device_key.bin"
    private const val KEY_LEN = 32

    /** DPAPI blob 头部长度下限：远小于 KEY_LEN，用来区分「旧 CryptProtectMemory 产物」。 */
    private const val MIN_BLOB_LEN = KEY_LEN + 1

    fun install() {
        // JNA 的方法查找失败抛的是 UnsatisfiedLinkError（Error，不是 Exception），
        // 必须一并兜住，否则老机器上 DPAPI 不可用会直接炸掉 main。
        val osKey = try { loadOrCreateWindowsKey() } catch (_: Throwable) { null }
        DeviceRootKey.configure(
            osKey,
            {
                listOf(
                    primaryMacAddress(),
                    getSystemHostname(),
                    System.getProperty("user.name") ?: ""
                ).joinToString("|")
            },
            { File(DesktopPaths.configDir(), "security") }
        )
    }

    private fun loadOrCreateWindowsKey(): ByteArray? {
        if (!System.getProperty("os.name").lowercase().contains("windows")) return null
        val api = Native.load("crypt32", Crypt32Api::class.java)
        val f = File(DesktopPaths.configDir(), "security/$KEY_FILE")

        if (f.isFile) {
            val stored = try { f.readBytes() } catch (_: Throwable) { null } ?: return null
            // 旧格式（CryptProtectMemory 就地加密的裸 32 字节）无法可靠还原，视作缺失并重建。
            // 重建会让旧 sk2 密文解不开，但旧格式本来就已经解不开了，重建是唯一出路。
            if (stored.size < MIN_BLOB_LEN) return null
            unprotect(api, stored)?.let { if (it.size == KEY_LEN) return it }
            return null
        }

        val key = ByteArray(KEY_LEN)
        SecureRandom().nextBytes(key)
        val blob = protect(api, key) ?: return null
        f.parentFile?.mkdirs()
        // 原子写：避免半个 blob 落盘后永远解不开
        val tmp = File(f.parentFile, "$KEY_FILE.tmp")
        tmp.writeBytes(blob)
        if (!tmp.renameTo(f)) {
            try { tmp.delete() } catch (_: Throwable) { }
            return null
        }
        return key
    }

    private fun protect(api: Crypt32Api, plain: ByteArray): ByteArray? = try {
        val inBlob = WinCrypt.DATA_BLOB(plain)
        val outBlob = WinCrypt.DATA_BLOB()
        if (api.CryptProtectData(inBlob, "furagent-device-key", null, null, null, 0, outBlob)) {
            outBlob.pbData.getByteArray(0, outBlob.cbData)
        } else {
            null
        }
    } catch (_: Throwable) {
        null
    }

    private fun unprotect(api: Crypt32Api, blob: ByteArray): ByteArray? = try {
        val inBlob = WinCrypt.DATA_BLOB(blob)
        val outBlob = WinCrypt.DATA_BLOB()
        if (api.CryptUnprotectData(inBlob, null, null, null, null, 0, outBlob)) {
            outBlob.pbData.getByteArray(0, outBlob.cbData)
        } else {
            null
        }
    } catch (_: Throwable) {
        null
    }
}
