package net.xinkong.furagent.system

import net.xinkong.furagent.shared.util.describe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaPlayer
import android.os.Build
import kotlinx.coroutines.*
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.media.CloudMediaConfigStore
import net.xinkong.furagent.shared.media.TtsAdapter
import net.xinkong.furagent.shared.media.TtsCache
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/**
 * 云端 TTS 播放器（手机端）：DeepSeek /v1/tools/tts 返回 WAV，落盘后用 MediaPlayer 播放。
 *
 * 配置不可用 / 请求失败时返回 false，由 SpeechHelper 回退系统 TextToSpeech。
 * 只负责云端链路；状态回写由调用方通过回调完成。
 */
object CloudTtsPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val STOP_ACTION = "net.xinkong.furagent.STOP_CLOUD_SPEECH"

    @Volatile private var job: Job? = null
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var receiverRegistered = false

    /** 通知栏「停止」按钮：广播回本对象，调 stop()。 */
    private fun stopIntent(context: Context): android.app.PendingIntent {
        val intent = Intent(STOP_ACTION).setPackage(context.packageName)
        val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) android.app.PendingIntent.FLAG_IMMUTABLE else 0
        return android.app.PendingIntent.getBroadcast(context, 2004, intent, flags)
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == STOP_ACTION) {
                AgentLogger.log("SYS", "通知栏停止云端朗读")
                stop()
                NotificationHelper.cancelSpeechProgress(context.applicationContext)
            }
        }
    }

    private fun registerStopReceiver(context: Context) {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter(STOP_ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.applicationContext.registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.applicationContext.registerReceiver(stopReceiver, filter)
            }
            receiverRegistered = true
        } catch (e: Exception) {
            AgentLogger.log("ERR", "注册朗读停止 receiver 失败：${e.message}")
        }
    }

    private fun unregisterStopReceiver(context: Context) {
        if (!receiverRegistered) return
        try { context.applicationContext.unregisterReceiver(stopReceiver) } catch (_: Exception) { }
        receiverRegistered = false
    }

    fun cloudAvailable(context: Context): Boolean {
        return try {
            CloudMediaConfigStore.load(context.filesDir).usable
        } catch (_: Exception) {
            false
        }
    }

    /**
     * @return true=已受理并开始云端请求；false=配置不可用（调用方回退系统）
     */
    fun speak(
        context: Context,
        text: String,
        onStart: () -> Unit,
        onProgress: (Float) -> Unit,
        onDone: (ok: Boolean, error: String?) -> Unit
    ): Boolean {
        if (!cloudAvailable(context)) return false
        stop()
        registerStopReceiver(context)
        val stopPending = stopIntent(context)
        val appCtx = context.applicationContext
        var lastNotifiedPct = -1

        job = scope.launch {
            var ok = false
            var err: String? = null
            var cancelled = false
            val playFinished = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                val root = context.filesDir
                val cfg = CloudMediaConfigStore.load(root)
                // 缓存优先：同一文本+配置已合成过就直接播，不再花钱请求
                val cacheFile = TtsCache.file(root, text, TtsCache.fingerprint(cfg))
                val cached = withContext(Dispatchers.IO) { TtsCache.isValid(cacheFile) }
                val wav: File
                if (cached) {
                    AgentLogger.log("SYS", "云端 TTS 命中缓存：${text.take(20)}")
                    wav = cacheFile
                } else {
                    val result = TtsAdapter.synthesize(cfg, text, cacheFile)
                    if (!result.ok) {
                        err = result.message.ifBlank { "Cloud TTS failed" }
                        AgentLogger.log("SYS", "云端 TTS 失败：$err")
                        return@launch
                    }
                    withContext(Dispatchers.IO) { TtsCache.markWritten(cacheFile) }
                    wav = cacheFile
                }
                if (!isActive) return@launch

                withContext(Dispatchers.Main) {
                    val mp = MediaPlayer()
                    player = mp
                    mp.setDataSource(wav.absolutePath)
                    // 用配置音量，避免跟随系统媒体音量爆音；两端同一份配置。
                    mp.setVolume(cfg.ttsVolume, cfg.ttsVolume)
                    // prepareAsync：避免主线程阻塞（网络 returned WAV 可能数百 KB）
                    kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                        mp.setOnPreparedListener {
                            if (cont.isActive) cont.resume(Unit) {}
                        }
                        mp.setOnErrorListener { _, _, _ ->
                            if (cont.isActive) cont.resume(Unit) {}
                            true
                        }
                        mp.prepareAsync()
                    }
                    mp.setOnCompletionListener {
                        playFinished.set(true)
                        onProgress(1f)
                        NotificationHelper.showSpeechProgress(appCtx, 1f, stopPending, text)
                    }
                    onStart()
                    NotificationHelper.showSpeechProgress(appCtx, 0f, stopPending, text)
                    mp.start()
                    AgentLogger.log("SYS", "云端 TTS 已启动播放：${mp.duration}ms")
                    ok = true
                }

                // 进度轮询：以 completion 事件为准（isPlaying 在 start/completion 瞬间有竞态窗口）
                while (isActive && !playFinished.get()) {
                    val p = try {
                        val mp = player
                        if (mp != null && mp.duration > 0) mp.currentPosition.toFloat() / mp.duration else 0f
                    } catch (_: Exception) { 0f }
                    val clamped = p.coerceIn(0f, 1f)
                    onProgress(clamped)
                    // 进度条按 2% 粒度更新，避免每 120ms 刷新整条通知
                    val pct = (clamped * 50).toInt()
                    if (pct != lastNotifiedPct) {
                        lastNotifiedPct = pct
                        NotificationHelper.showSpeechProgress(appCtx, clamped, stopPending, text)
                    }
                    delay(120.milliseconds)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 主动取消（新一轮朗读/停止）不能当失败回退系统 TTS
                cancelled = true
            } catch (t: Throwable) {
                err = t.message ?: "Cloud TTS playback failed"
                AgentLogger.log("ERR", "云端 TTS 播放异常：${t.describe}")
            } finally {
                // 无论正常结束、失败还是取消，都要撤掉通知并注销 receiver
                NotificationHelper.cancelSpeechProgress(appCtx)
                unregisterStopReceiver(appCtx)
                // completion 正常结束时 ok=true；真失败时 ok=false+err；取消时不回调
                if (!cancelled) onDone(ok, err)
            }
        }
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
        player?.let { mp ->
            try { if (mp.isPlaying) mp.stop() } catch (_: Exception) { }
            try { mp.release() } catch (_: Exception) { }
        }
        player = null
    }
}
