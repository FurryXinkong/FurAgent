package net.xinkong.furagent.desktop.system

import java.io.ByteArrayOutputStream
import java.io.File
import javax.sound.sampled.*

/**
 * 桌面录音：录 16kHz / 16bit / 单声道 PCM WAV，直接满足 DeepSeek ASR 的格式要求。
 * 纯 JDK API，无额外依赖。按住说话 → start()，松开 → stop() 返回 WAV 文件。
 */
object VoiceRecorder {
    private const val SAMPLE_RATE = 16000f
    @Volatile private var running = false
    private var line: TargetDataLine? = null
    private var reader: Thread? = null
    private val pcm = ByteArrayOutputStream()

    val isRecording: Boolean get() = running

    /** 最长 120 秒（ASR 上限），到时自动停，避免一直占着麦克风。 */
    fun start(maxSeconds: Int = 120): Boolean {
        return !running && try {
            val format = AudioFormat(SAMPLE_RATE, 16, 1, true, false)
            val info = DataLine.Info(TargetDataLine::class.java, format)
            if (!AudioSystem.isLineSupported(info)) {
                DesktopLogger.warn("VOICE", "No compatible microphone line (16kHz/16bit/mono)")
                return false
            }
            val l = AudioSystem.getLine(info) as TargetDataLine
            l.open(format)
            l.start()
            line = l
            pcm.reset()
            running = true
            // 后台线程持续读，避免 stop 时 available() 滞后丢数据。
            reader = Thread {
                val buf = ByteArray(4096)
                while (running) {
                    val n = l.read(buf, 0, buf.size)
                    if (n > 0) synchronized(pcm) { pcm.write(buf, 0, n) }
                }
            }.apply { isDaemon = true; start() }
            // 超时自动停止
            Thread {
                val deadline = System.currentTimeMillis() + maxSeconds * 1000L
                while (running && System.currentTimeMillis() < deadline) Thread.sleep(200)
                if (running) stop()
            }.apply { isDaemon = true; start() }
            true
        } catch (e: Throwable) {
            DesktopLogger.warn("VOICE", "Start recording failed: ${e.message}")
            running = false
            false
        }
    }

    /** 停止并把录音写成 WAV 文件；未录到内容返回 null。 */
    fun stop(): File? {
        if (!running) return null
        running = false
        val l = line ?: return null
        return try {
            reader?.join(500)
            l.stop()
            l.close()
            line = null
            reader = null
            val data = synchronized(pcm) { pcm.toByteArray() }
            if (data.isEmpty()) return null
            val wav = File.createTempFile("voice_", ".wav")
            val format = AudioFormat(SAMPLE_RATE, 16, 1, true, false)
            val frames = data.size / format.frameSize
            AudioSystem.write(
                AudioInputStream(java.io.ByteArrayInputStream(data), format, frames.toLong()),
                AudioFileFormat.Type.WAVE,
                wav
            )
            wav
        } catch (e: Throwable) {
            DesktopLogger.warn("VOICE", "Stop recording failed: ${e.message}")
            null
        }
    }
}
