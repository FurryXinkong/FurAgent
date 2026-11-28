package net.xinkong.furagent.shared.media

/**
 * 流式 WAV 头修复。
 *
 * DeepSeek TTS（/v1/tools/tts，format=wav）返回的是流式 WAV：
 * RIFF chunk 的 size 与 data chunk 的 size 都是 0xFFFFFFFF（表示长度未知）。
 * Java 的 AudioSystem / Android 的 MediaPlayer 读到这个负数长度会抛
 * "Audio data < 0" 或无法 prepare，因此落盘前必须改写成真实长度。
 *
 * 只修正头部两个 4 字节小端长度字段，音频采样数据不动。
 */
object WavHeader {
    private const val FFFFFFFF = 0xFFFFFFFFL

    /**
     * 返回修复后的字节数组。若输入不是 WAV / 长度字段正常，原样返回（不复制）。
     */
    fun fixStreaming(bytes: ByteArray): ByteArray {
        // 最小 WAV 头 = 12(RIFF) + 8(fmt hdr) + 16(fmt) + 8(data hdr) = 44
        if (bytes.size < 44) return bytes
        if (!bytes.startsWithAscii("RIFF", 0) || !bytes.startsWithAscii("WAVE", 8)) return bytes

        // data chunk 可能不在固定偏移 36（若有 fact/list 等额外 chunk），顺序扫描定位
        var dataPos = -1
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = bytes.u32(pos + 4)
            if (id == "data") {
                dataPos = pos
                break
            }
            // size=0xFFFFFFFF 的未知长度 chunk（如 fact）无法靠 size 跳过，
            // 但标准 WAV 里只有 data 会用未知长度；遇到就按 8 字节头前进
            val step = if (size == FFFFFFFF || pos + 8 + size > bytes.size) 8L else 8L + size + (size and 1L)
            if (step <= 0) break
            pos += step.toInt()
        }
        if (dataPos < 0) return bytes

        val dataLen = bytes.size - (dataPos + 8)
        if (dataLen <= 0) return bytes

        // 需要修复：RIFF size（偏移 4）和 data size（dataPos+4）
        val needRiff = bytes.u32(4) == FFFFFFFF
        val needData = bytes.u32(dataPos + 4) == FFFFFFFF
        if (!needRiff && !needData) return bytes

        val out = bytes.copyOf()
        if (needRiff) out.writeU32(4, (bytes.size - 8).toLong())
        if (needData) out.writeU32(dataPos + 4, dataLen.toLong())
        return out
    }

    private fun ByteArray.startsWithAscii(s: String, offset: Int): Boolean {
        if (offset + s.length > size) return false
        for (i in s.indices) if (this[offset + i] != s[i].code.toByte()) return false
        return true
    }

    private fun ByteArray.u32(offset: Int): Long =
        (this[offset].toLong() and 0xFF) or
                ((this[offset + 1].toLong() and 0xFF) shl 8) or
                ((this[offset + 2].toLong() and 0xFF) shl 16) or
                ((this[offset + 3].toLong() and 0xFF) shl 24)

    private fun ByteArray.writeU32(offset: Int, value: Long) {
        this[offset] = (value and 0xFF).toByte()
        this[offset + 1] = ((value shr 8) and 0xFF).toByte()
        this[offset + 2] = ((value shr 16) and 0xFF).toByte()
        this[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }
}
