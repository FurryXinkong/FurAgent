package net.xinkong.furagent.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.util.describe

/**
 * 内嵌语音识别封装（对抗"跳转系统识别界面"的割裂感）。
 *
 * 设计要点：
 *  - object 单例，风格对齐 SpeechHelper；识别结果通过 once 回调交给调用方。
 *  - 不直接依赖 Compose / Activity，start() 只接收 Context + 回调，便于复用与测试。
 *  - 权限与可用性在 start() 内检查，失败通过 [Failure] 分类回传，调用方决定提示与降级。
 *  - 所有系统回调都可能来自主线程以外的 binder 线程，状态写入用 StateFlow（线程安全）。
 */
object SpeechRecognitionHelper {

    /** 失败分类：调用方据此决定"重试 / 要权限 / 降级到系统界面"。 */
    enum class Failure {
        NO_SPEECH,          // 没听到声音 —— 可重试
        PERMISSION_DENIED,  // 缺 RECORD_AUDIO —— 要去设置授权
        UNAVAILABLE,        // 设备/系统不支持内嵌识别 —— 应降级到系统界面
        NETWORK,            // 识别服务网络错误 —— 可重试
        BUSY,               // 已在监听 —— 忽略
        UNKNOWN             // 其它 —— 可重试
    }

    data class State(
        val listening: Boolean = false,
        val partial: String = "",
        val failure: Failure? = null
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 权限对话框结果桥：MainActivity.onRequestPermissionsResult 写入，Composable 消费。 */
    @Volatile
    var permissionGranted = false

    private var recognizer: SpeechRecognizer? = null
    private var resultCallback: ((String) -> Unit)? = null
    private var failureCallback: ((Failure) -> Unit)? = null

    /** 设备是否具备内嵌识别能力（静态检查，不涉及权限）。 */
    fun isAvailable(context: Context): Boolean =
        SpeechRecognizer.isRecognitionAvailable(context.applicationContext)

    /** 是否已授予麦克风权限。 */
    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    /**
     * 开始一次识别。结果通过 [onResult] 回传（已取第一个候选），失败通过 [onFailure] 回传。
     * 返回 false 表示"根本没启动"（无权限 / 不支持），此时不会回调 onFailure。
     */
    fun start(
        context: Context,
        onResult: (String) -> Unit,
        onFailure: (Failure) -> Unit
    ): Boolean {
        if (!hasPermission(context)) {
            AgentLogger.log("SYS", "内嵌语音识别缺少 RECORD_AUDIO 权限")
            return false
        }
        if (!isAvailable(context)) {
            AgentLogger.log("SYS", "设备不支持内嵌语音识别")
            return false
        }
        if (_state.value.listening) {
            // 由调用方的 !started 统一处理，避免与 finishListening 的回调重复
            return false
        }

        resultCallback = onResult
        failureCallback = onFailure
        _state.value = State(listening = true)

        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            }
            recognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _state.value = _state.value.copy(listening = true, partial = "", failure = null)
                }

                override fun onBeginningOfSpeech() {
                    _state.value = _state.value.copy(listening = true)
                }

                override fun onRmsChanged(rmsdB: Float) {
                    // 音量变化不做 UI 频率极高的刷新，留给后续波形需求再用
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    // 不在这里置 listening=false，等结果/错误回调再收尾，避免中间态闪烁
                }

                override fun onError(error: Int) {
                    val f = classify(error)
                    AgentLogger.log("SYS", "内嵌语音识别失败：error=$error → $f")
                    finishListening(f)
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isBlank()) {
                        finishListening(Failure.NO_SPEECH)
                    } else {
                        finishListening(null)
                        // one-shot：取走并清空，避免随后的 error 回调二次触发
                        val cb = resultCallback
                        resultCallback = null
                        failureCallback = null
                        cb?.invoke(text)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    _state.value = _state.value.copy(partial = text)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            recognizer?.startListening(intent)
            return true
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "启动内嵌识别异常：${e.describe}"
            )
            // 不在此触发回调：调用方通过 start() 返回 false 统一降级，避免重复
            _state.value = State()
            resultCallback = null
            failureCallback = null
            return false
        }
    }

    /** 结束一次识别；失败时以 one-shot 方式把失败信号回传给调用方。 */
    private fun finishListening(failure: Failure?) {
        _state.value = State(listening = false, failure = failure)
        if (failure != null) {
            val cb = failureCallback
            failureCallback = null
            resultCallback = null
            cb?.invoke(failure)
        }
    }

    /** 主动取消一次识别（不回调失败）。 */
    fun stop() {
        try { recognizer?.stopListening() } catch (_: Exception) { }
        resultCallback = null
        failureCallback = null
        _state.value = State()
    }

    /** 释放资源（页面销毁时用）。 */
    fun destroy() {
        try {
            recognizer?.stopListening()
            recognizer?.destroy()
        } catch (_: Exception) { }
        recognizer = null
        resultCallback = null
        failureCallback = null
        _state.value = State()
    }

    /** 把系统错误码归类为可执行的失败类型。 */
    fun classify(error: Int): Failure = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Failure.NO_SPEECH

            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> Failure.PERMISSION_DENIED

            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> Failure.BUSY

            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> Failure.NETWORK

            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_AUDIO -> Failure.UNKNOWN

            else -> Failure.UNKNOWN
        }
}
