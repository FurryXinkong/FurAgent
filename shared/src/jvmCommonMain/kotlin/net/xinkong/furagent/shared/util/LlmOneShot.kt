package net.xinkong.furagent.shared.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 一次性（非流式）模型调用。
 *
 * 用途：压缩摘要、日记补全、标题生成这类「后台小请求」。
 * 与主对话的区别：
 *   - 非流式，一次拿到完整文本；
 *   - 不带 tools，避免模型去做工具调用；
 *   - 强制关闭深度思考（推理内容会把 max_tokens 吃光，正文变空）；
 *   - 独立超时，失败返回 null，调用方自己决定降级方案。
 *
 * 双端共用，避免 Android / Desktop 各写一份协议转换。
 */
data class OneShotConfig(
    /** 完整端点 URL（含 /chat/completions 或 /v1/messages） */
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    /** ApiProtocol.OPENAI / ANTHROPIC */
    val protocol: String = ApiProtocol.OPENAI,
    val maxTokens: Int = 2000,
    val temperature: Double = 0.2,
    val timeoutSeconds: Long = 60,
    /** 是否尝试关闭深度思考（仅 OpenAI 协议有效，Anthropic 忽略） */
    val disableThinking: Boolean = true
) {
    val usable: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()
}

object LlmOneShot {

    /** 最近一次调用失败原因：后台任务据此写准诊断提示。并发调用以最后一次为准。 */
    @Volatile var lastError: String? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 发一次非流式补全。
     *
     * @param system 系统提示词；为空则只发 user
     * @return 正文文本；失败/空返回 null（**不抛异常**，后台任务不该炸主流程）
     */
    suspend fun complete(
        cfg: OneShotConfig,
        system: String,
        user: String
    ): String? {
        lastError = null
        if (!cfg.usable) {
            lastError = "model config incomplete: baseUrl / apiKey / model is blank"
            return null
        }
        return try {
            runBlockingCall(cfg, system, user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            lastError = "request failed: ${e.message ?: e::class.simpleName}"
            null
        }
    }

    private suspend fun runBlockingCall(cfg: OneShotConfig, system: String, user: String): String? {
        val isAnthropic = ApiProtocol.normalize(cfg.protocol) == ApiProtocol.ANTHROPIC
        val messages = JSONArray().apply {
            if (system.isNotBlank()) put(JSONObject().apply {
                put("role", "system")
                put("content", system)
            })
            put(JSONObject().apply {
                put("role", "user")
                put("content", user)
            })
        }

        val body = if (isAnthropic) {
            AnthropicCompat.buildRequestBody(
                model = cfg.model,
                openAiMessages = messages,
                openAiTools = JSONArray(),
                temperature = cfg.temperature,
                maxTokens = cfg.maxTokens,
                stream = false
            )
        } else {
            JSONObject().apply {
                put("model", cfg.model)
                put("messages", messages)
                put("temperature", cfg.temperature)
                put("stream", false)
                put("max_tokens", cfg.maxTokens)
            }.also { b ->
                if (cfg.disableThinking) applyDisableThinking(b, cfg.baseUrl)
            }
        }

        val builder = Request.Builder()
            .url(cfg.baseUrl)
            .addHeader("Content-Type", "application/json")
        if (isAnthropic) {
            builder.addHeader("x-api-key", cfg.apiKey)
            builder.addHeader("anthropic-version", AnthropicCompat.API_VERSION)
        } else {
            builder.addHeader("Authorization", "Bearer ${cfg.apiKey}")
        }
        val request = builder
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        // 关键：OkHttp execute() 是阻塞调用，协程取消不会中断它。
        // 用 suspendCancellableCoroutine 包装，取消时主动 call.cancel()——
        // 否则画像刷新/会话压缩的同步补全会卡到超时（60s），期间用户点停止完全无响应，
        // 且这些前置阶段在 repeat 循环之前、没有任何 onThinking，表现为"AI 死了/变瞎子"。
        val call = client.newCall(request)
        val resp = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                try {
                    val r = call.execute()
                    if (cont.isActive) cont.resume(r) else r.close()
                } catch (e: Throwable) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }
        return resp.use { r ->
            if (!r.isSuccessful) {
                val err = withContext(Dispatchers.IO) { runCatching { r.body.string() }.getOrDefault("") }
                lastError = "HTTP ${r.code}: ${err.take(300)}"
                null
            } else {
                val text = withContext(Dispatchers.IO) { r.body.string() }
                val content = try {
                    if (isAnthropic) {
                        AnthropicCompat.parseNonStreamResponse(text).first
                    } else {
                        val msg = JSONObject(text).optJSONArray("choices")
                            ?.optJSONObject(0)?.optJSONObject("message")
                        val c = msg?.optString("content", "").orEmpty()
                        c.ifBlank { msg?.optString("reasoning_content", "").orEmpty() }
                    }
                } catch (t: Throwable) {
                    lastError = "bad JSON response: ${t.message ?: t::class.simpleName}; body=${text.take(200)}"
                    ""
                }
                if (content.isBlank()) lastError = "model returned empty content"
                content.trim().ifBlank { null }
            }
        }
    }
}
