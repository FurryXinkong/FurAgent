package net.xinkong.furagent.system

import net.xinkong.furagent.shared.util.describe

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.core.AgentLogger
import java.util.*

/**
 * Android TTS 封装。
 *
 * 错误处理对齐桌面端 DesktopSpeechHelper：
 *  - 完整 state（speaking / text / error）
 *  - error 持久保留，直到 clearError() 或 reset()
 *  - stop() 不清 error
 *  - clearError() 只清 error，不动 speaking
 *  - reset() 全清（切会话用）
 */
object SpeechHelper {


    data class State(
        val speaking: Boolean = false,
        val text: String = "",
        val error: String? = null,
        val languageMissing: Boolean = false
    )

    private var tts: TextToSpeech? = null

    /** 云端 TTS / 媒体播放需要 Context，init 时保存 applicationContext。 */
    @Volatile private var appContext: Context? = null

    @Volatile
    private var ready = false

    @Volatile
    private var initializing = false

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    // 分段朗读：把长文本切成句子段，逐段加入 TTS 队列。
    // 支持 pause() 暂停 / resume() 从上次位置继续。
    // UI 层（浮层 / 消息长按菜单）下一轮补。
    @Volatile private var segments: List<String> = emptyList()
    @Volatile private var currentSegmentIdx: Int = 0
    @Volatile private var paused: Boolean = false

    /**
     * 队列里还没读完的段数。
     *
     * speakFrom 一次性把所有段 QUEUE_ADD 进 TTS 队列，onDone 是逐段回调的。
     * 旧实现每段 onDone 都置 speaking=false，导致第一段读完 UI 就显示"未朗读"，
     * 实际后面还有段在播。改成计数：只有归零才置 false。
     * 用 AtomicInteger 是因为 onDone/onError 在 TTS 的 binder 线程回调。
     */
    private val pendingSegments = java.util.concurrent.atomic.AtomicInteger(0)

    fun init(context: Context) {
        appContext = context.applicationContext
        if (tts != null || initializing) return
        initializing = true
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                ready = status == TextToSpeech.SUCCESS
                initializing = false
                if (ready) {
                    try {
                        val r = tts?.setLanguage(Locale.CHINA)
                        val miss = (r == TextToSpeech.LANG_MISSING_DATA ||
                                r == TextToSpeech.LANG_NOT_SUPPORTED)
                        if (miss) {
                            AgentLogger.log("SYS", "TTS 中文语音包未安装")
                            _state.value = _state.value.copy(
                                error = "中文语音包未安装",
                                languageMissing = true
                            )
                        }
                        tts?.setSpeechRate(1.0f)
                        tts?.setPitch(1.0f)
                        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                // 跟踪当前段索引，供 resume() 用
                                if (utteranceId != null && utteranceId.startsWith("seg_")) {
                                    val i = utteranceId.removePrefix("seg_").toIntOrNull()
                                    if (i != null) currentSegmentIdx = i
                                }
                                _state.value = _state.value.copy(speaking = true)
                            }
                            override fun onDone(utteranceId: String?) {
                                // 分段朗读时逐段递减，只有最后一段读完才算真的结束
                                if (utteranceId != null && utteranceId.startsWith("seg_")) {
                                    if (pendingSegments.decrementAndGet() > 0) return
                                }
                                _state.value = _state.value.copy(speaking = false)
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                // 出错的段同样要从待读计数里扣掉，否则计数永远不归零
                                if (utteranceId != null && utteranceId.startsWith("seg_")) {
                                    if (pendingSegments.decrementAndGet() > 0) {
                                        AgentLogger.log(
                                            "SYS",
                                            "TTS onError（utteranceId=$utteranceId），剩余 ${pendingSegments.get()} 段"
                                        )
                                        return
                                    }
                                }
                                AgentLogger.log("SYS", "TTS onError（utteranceId=$utteranceId）")
                                _state.value = _state.value.copy(
                                    speaking = false,
                                    error = "朗读失败"
                                )
                            }
                        })
                    } catch (e: Exception) {
                        AgentLogger.log(
                            "ERR",
                            "TTS 初始化后配置失败：${e.describe}"
                        )
                        _state.value = _state.value.copy(error = e.message ?: "TTS 配置失败")
                    }
                } else {
                    AgentLogger.log("ERR", "TTS 初始化失败（status=$status）")
                    _state.value = _state.value.copy(error = "TTS 初始化失败")
                }
            }
        } catch (e: Exception) {
            initializing = false
            AgentLogger.log(
                "ERR",
                "创建 TTS 实例失败：${e.describe}"
            )
            _state.value = _state.value.copy(error = e.message ?: "创建 TTS 失败")
        }
    }

    fun isReady(): Boolean = ready

    /** 纯系统朗读（保留公共 API）；智能朗读请用 [speakSmart]。 */
    fun speak(text: String, flush: Boolean = true): Boolean = speakSystem(text)

    /**
     * 智能朗读入口：云端 TTS 可用时优先走云端（音色更好），失败/不可用时回退系统 TextToSpeech。
     * 朗读消息、自动朗读都走这里。云端播放进度复用本对象的 state。
     *
     * @param maxChars 系统回退时的截断长度（云端支持更长，不受此限）；0=不截断
     */
    fun speakSmart(text: String, maxChars: Int = 0): Boolean {
        val clean = text.trim()
        if (clean.isBlank()) return false
        val ctx = appContext
        stop()

        if (ctx != null) {
            val started = CloudTtsPlayer.speak(
                context = ctx,
                text = clean,
                onStart = { _state.value = State(speaking = true, text = clean) },
                onProgress = { /* 手机端进度条不展示百分比，保留接口 */ },
                onDone = { ok, err ->
                    if (ok) {
                        _state.value = _state.value.copy(speaking = false)
                    } else if (err != null) {
                        AgentLogger.log("SYS", "云端朗读失败，回退系统 TTS：$err")
                        speakSystem(clean, maxChars)
                    }
                }
            )
            if (started) return true
        }
        return speakSystem(clean, maxChars)
    }

    /** 系统 TextToSpeech 朗读（原 speak 实现，参数化截断长度便于回退复用）。 */
    private fun speakSystem(text: String, maxChars: Int = 0): Boolean {
        val clean = if (maxChars > 0 && text.length > maxChars) text.take(maxChars) else text
        if (!ready || tts == null) {
            return false
        }
        if (clean.isBlank()) return false
        val mode = TextToSpeech.QUEUE_FLUSH
        return try {
            val result = tts?.speak(clean, mode, null, "furagent_${System.currentTimeMillis()}")
            if (result == TextToSpeech.ERROR) {
                AgentLogger.log("ERR", "TTS speak 返回 ERROR（文本长度=${clean.length}）")
                _state.value = _state.value.copy(
                    speaking = false,
                    error = "朗读失败（系统返回 ERROR）"
                )
                false
            } else {
                _state.value = _state.value.copy(speaking = true, text = clean)
                true
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "TTS speak 异常：${e.describe}"
            )
            _state.value = _state.value.copy(
                speaking = false,
                error = "朗读异常：${e.message}"
            )
            false
        }
    }

    /**
     * 分段朗读：把文本按句号 / 感叹号 / 问号 / 换行切段，逐段加入 TTS 队列。
     * 长文本可暂停 / 继续。
     */
    fun speakSegmented(text: String): Boolean {
        if (!ready || tts == null) return false
        if (text.isBlank()) return false
        val segs = text.split(Regex("(?<=[。！？!?\\n])"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (segs.isEmpty()) return false
        segments = segs
        currentSegmentIdx = 0
        paused = false
        return speakFrom(0)
    }

    private fun speakFrom(idx: Int): Boolean {
        if (idx >= segments.size) return false
        currentSegmentIdx = idx
        // 先按"全部入队成功"预置计数，入队失败的段当场扣掉
        var queued = 0
        for (i in idx until segments.size) {
            val seg = segments[i]
            try {
                val r = tts?.speak(
                    seg,
                    if (i == idx) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                    null,
                    "seg_$i"
                )
                if (r != TextToSpeech.ERROR) queued++
            } catch (_: Exception) { }
        }
        if (queued <= 0) {
            pendingSegments.set(0)
            _state.value = _state.value.copy(speaking = false, error = "朗读失败（系统返回 ERROR）")
            return false
        }
        pendingSegments.set(queued)
        _state.value = _state.value.copy(speaking = true)
        return true
    }

    /** 暂停：停止当前朗读，记住位置。 */
    fun pause() {
        if (segments.isEmpty()) {
            stop()
            return
        }
        paused = true
        try { tts?.stop() } catch (_: Exception) { }
        // stop 会丢弃队列里所有段，计数必须清零，否则残留计数会让后续朗读永远不结束
        pendingSegments.set(0)
        _state.value = _state.value.copy(speaking = false)
    }

    /** 继续：从上次暂停的位置开始。 */
    fun resume(): Boolean {
        if (!paused || segments.isEmpty()) return false
        paused = false
        return speakFrom(currentSegmentIdx)
    }

    /** 当前是否处于暂停状态。 */
    fun isPaused(): Boolean = paused

    /** 停止朗读。**不清除 error**。 */
    fun stop() {
        CloudTtsPlayer.stop()
        try { tts?.stop() } catch (_: Exception) { }
        pendingSegments.set(0)
        _state.value = _state.value.copy(speaking = false)
        // stop 时清空分段状态
        segments = emptyList()
        currentSegmentIdx = 0
        paused = false
    }

    /** 只清 error，不动 speaking。 */
    fun clearError() {
        _state.value = _state.value.copy(error = null)
    }

    /** 彻底重置（切换会话用）。 */
    fun reset() {
        stop()
        _state.value = State()
    }

    fun shutdown() {
        CloudTtsPlayer.stop()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) { }
        tts = null
        ready = false
        pendingSegments.set(0)
        _state.value = State()
    }
}