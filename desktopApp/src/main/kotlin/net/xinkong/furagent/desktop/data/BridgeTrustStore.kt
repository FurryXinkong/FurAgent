package net.xinkong.furagent.desktop.data

import org.json.JSONArray
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 已批准接入桥接的设备凭证（只存 token 哈希，不存 token 原文）。
 *
 * 手机第一次连桌面时，桌面弹窗让用户确认；确认后把手机 HTTP token 的
 * SHA-256 写入 config/bridge_trusted.json。之后重连不再打扰用户。
 * 手机刷新 token 后相当于新设备，会再次请求确认。
 */
object BridgeTrustStore {
    private const val FILE_NAME = "bridge_trusted.json"
    private val hashes = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loaded = false

    fun sha256(text: String): String = try {
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    } catch (_: Exception) { "" }

    fun load() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            loaded = true
            val f = File(DesktopPaths.configDir(), FILE_NAME)
            if (!f.isFile) return
            try {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val h = arr.optString(i, "")
                    if (h.length == 64) hashes.add(h)
                }
            } catch (_: Exception) { }
        }
    }

    fun isTrusted(hash: String): Boolean {
        load()
        return hash.length == 64 && hashes.contains(hash)
    }

    fun add(hash: String) {
        if (hash.length != 64) return
        load()
        hashes.add(hash)
        persist()
    }

    private fun persist() {
        try {
            val f = File(DesktopPaths.configDir(), FILE_NAME)
            val arr = JSONArray()
            hashes.sorted().forEach { arr.put(it) }
            f.writeText(arr.toString(2), Charsets.UTF_8)
        } catch (_: Exception) { }
    }
}
