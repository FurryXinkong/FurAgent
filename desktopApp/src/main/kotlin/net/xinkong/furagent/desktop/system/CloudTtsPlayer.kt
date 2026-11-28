package net.xinkong.furagent.desktop.system

import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.*
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.shared.media.CloudMediaConfig
import net.xinkong.furagent.shared.media.CloudMediaConfigStore
import net.xinkong.furagent.shared.media.TtsAdapter
import net.xinkong.furagent.shared.media.TtsCache
import java.io.File
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.FloatControl
import kotlin.time.Duration.Companion.milliseconds

/**
 * 云端 TTS 播放器：DeepSeek /v1/tools/tts 返回 WAV 字节，本地用 Clip 播放。
 *
 * 只负责「云端可用时」的朗读；配置不可用 / 请求失败由调用方回退系统 SAPI。
 * 播放状态回写 [DesktopSpeechHelper.state]，与系统朗读共用同一套进度条 / 停止按钮。
 */
object CloudTtsPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var job: Job? = null
    @Volatile private var clip: Clip? = null

    /** 当前云端能力是否可用（读盘，配置即时生效）。 */
    fun cloudAvailable(): Boolean {
        return try {
            CloudMediaConfigStore.load(DesktopPaths.dataDir()).usable
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 用云端 TTS 朗读。必须在 IO 线程发起网络请求。
     *
     * @param onProgress 0..1 播放进度回调；@param onDone 播放结束（含失败）回调
     * @return true=已受理并开始云端请求；false=配置不可用（调用方应回退系统）
     */
    fun speak(
        text: String,
        onStart: () -> Unit,
        onProgress: (Float) -> Unit,
        onDone: (ok: Boolean, error: String?) -> Unit
    ): Boolean {
        if (!cloudAvailable()) return false
        stop()

        job = scope.launch {
            var ok = false
            var err: String? = null
            var cancelled = false
            try {
                val root = DesktopPaths.dataDir()
                val cfg = CloudMediaConfigStore.load(root)

                // 缓存优先：同一文本+音色+provider 已合成过就直接播，不再花钱请求。
                val cacheFile = TtsCache.file(root, text, TtsCache.fingerprint(cfg))
                val cached = withContext(Dispatchers.IO) { TtsCache.isValid(cacheFile) }
                val wav: File
                if (cached) {
                    DesktopLogger.info("Speech", "云端 TTS 命中缓存：${text.take(20)}")
                    wav = cacheFile
                } else {
                    // 未命中：走通用适配层（deepseek/openai/script 由配置决定），直接合成到缓存文件
                    val result = TtsAdapter.synthesize(cfg, text, cacheFile)
                    if (!result.ok) {
                        err = result.message.ifBlank { "Cloud TTS failed" }
                        DesktopLogger.error("Speech", "云端 TTS 失败：$err")
                        return@launch
                    }
                    withContext(Dispatchers.IO) { TtsCache.markWritten(cacheFile) }
                    wav = cacheFile
                }
                if (!isActive) return@launch

                withContext(Dispatchers.IO) {
                    val stream = AudioSystem.getAudioInputStream(wav)
                    val c = AudioSystem.getClip()
                    clip = c
                    c.open(stream)
                    // 音量按用户配置设置。绝不再用 vc.maximum：那是硬件增益上限（常见 +6dB），
                    // 会把 WAV 削波且直接爆音。1.0 也只映射为 0dB 原始音量，不额外放大。
                    runCatching {
                        val vc = c.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
                        vc.value = CloudMediaConfig.gainDb(cfg.ttsVolume, vc.minimum)
                        DesktopLogger.info("Speech", "云端 TTS 音量：${(cfg.ttsVolume * 100).toInt()}% → ${String.format("%.1f", vc.value)}dB")
                    }
                    onStart()
                    ok = true

                    // 关键：Clip.start() 异步，isRunning 在启动瞬间可能为 false。
                    // 不能用 while(isRunning) 作为进入条件——会一轮都不执行就把 clip 关掉，
                    // 表现就是「提示在朗读但完全没声音」。用 LineListener 等 STOP 事件为准。
                    val total = c.microsecondLength.coerceAtLeast(1)
                    var finished = false
                    c.addLineListener { event ->
                        if (event.type == javax.sound.sampled.LineEvent.Type.STOP) finished = true
                    }
                    c.start()
                    DesktopLogger.info("Speech", "云端 TTS 已启动播放：${total / 1000}ms, ${c.format.channels}ch")
                    // start() 后 isRunning 可能尚未置位，这里给音频线程一个启动窗口；
                    // 同时靠 finished（STOP 事件）判定真正结束，而非 isRunning。
                    delay(100.milliseconds)
                    while (isActive && !finished) {
                        onProgress((c.microsecondPosition.toFloat() / total).coerceIn(0f, 1f))
                        delay(120.milliseconds)
                    }
                    if (c.isRunning) c.stop()
                    c.close()
                    clip = null
                    onProgress(1f)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 新一轮朗读 / 用户点停止 导致的主动取消：绝不能当失败回退系统 TTS，
                // 否则会出现「旧的云端朗读取消后，系统机械音又冒出来」。
                cancelled = true
            } catch (t: Throwable) {
                err = t.message ?: "Cloud TTS playback failed"
                DesktopLogger.error("Speech", "云端 TTS 播放异常：${t.describe}")
            } finally {
                if (!cancelled) onDone(ok, err)
            }
        }
        return true
    }

    /** 停止云端播放（取消请求 / 停 Clip）。 */
    fun stop() {
        job?.cancel()
        job = null
        clip?.let { c ->
            try { if (c.isRunning) c.stop() } catch (_: Exception) { }
            try { c.close() } catch (_: Exception) { }
        }
        clip = null
    }
}
