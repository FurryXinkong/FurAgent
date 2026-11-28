package net.xinkong.furagent.shared.media

import java.io.File
import java.security.MessageDigest

/**
 * 云端 TTS 音频缓存：同一段文本 + 同一套配置已合成过就直接播，不再花钱。
 *
 * 缓存 key 含文本 + 配置指纹（provider/URL/模板/音色等），不含 API Key——
 * 换 Key 但配置相同仍可复用音频。
 */
object TtsCache {
    private const val DIR = "tts_cache"
    private const val MAX_ENTRIES = 500
    private const val MAX_AGE_MS = 90L * 24 * 60 * 60 * 1000 // 90 天

    fun cacheDir(root: File): File = File(root, DIR)

    /** 配置指纹：所有会影响合成结果的配置字段（不含 apiKey）。 */
    fun fingerprint(cfg: CloudMediaConfig): String = listOf(
        cfg.ttsProvider, cfg.baseUrl, cfg.voice, cfg.ttsModel,
        cfg.ttsUrl, cfg.ttsMethod, cfg.ttsHeaders, cfg.ttsBody,
        cfg.ttsAudioField, cfg.ttsAudioEncoding
    ).joinToString("|")

    fun key(text: String, fingerprint: String): String {
        val raw = "$fingerprint|$text"
        val md5 = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md5.joinToString("") { "%02x".format(it) }
    }

    fun file(root: File, text: String, fingerprint: String): File =
        File(cacheDir(root), "${key(text, fingerprint)}.wav")

    /**
     * 缓存是否有效：存在、未过期、且是完整 WAV（RIFF/WAVE 头）。
     * 播放器只需判命中时用它，避免 read() 把整段音频读进内存。
     */
    fun isValid(file: File): Boolean {
        if (!file.isFile) return false
        if (System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS) {
            file.delete()
            return false
        }
        if (file.length() < 44) return false
        return try {
            file.inputStream().use { ins ->
                val h = ByteArray(12)
                if (ins.read(h) != 12) false
                else h[0] == 'R'.code.toByte() && h[1] == 'I'.code.toByte() &&
                    h[2] == 'F'.code.toByte() && h[3] == 'F'.code.toByte() &&
                    h[8] == 'W'.code.toByte() && h[9] == 'A'.code.toByte() &&
                    h[10] == 'V'.code.toByte() && h[11] == 'E'.code.toByte()
            }
        } catch (_: Exception) { false }
    }

    /** 读缓存字节；不存在/过期返回 null。完整性校验由 [isValid] 负责（播放器判命中时用）。 */
    fun read(file: File): ByteArray? {
        if (!file.isFile) return null
        if (System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS) {
            file.delete()
            return null
        }
        return try { file.readBytes() } catch (_: Exception) { null }
    }

    /**
     * 标记缓存文件已写好（刷新 mtime + 容量/老化清理）。
     * 适配层直接把 WAV 写进缓存文件后调用此方法。
     */
    fun markWritten(file: File) {
        try {
            file.setLastModified(System.currentTimeMillis())
            prune(file.parentFile ?: return)
        } catch (_: Exception) { }
    }

    private fun prune(dir: File) {
        val files = dir.listFiles { f -> f.extension == "wav" } ?: return
        val now = System.currentTimeMillis()
        files.forEach { f ->
            if (now - f.lastModified() > MAX_AGE_MS) f.delete()
        }
        val remain = dir.listFiles { f -> f.extension == "wav" }?.toList().orEmpty()
        if (remain.size > MAX_ENTRIES) {
            remain.sortedBy { it.lastModified() }
                .take(remain.size - MAX_ENTRIES)
                .forEach { it.delete() }
        }
    }
}
