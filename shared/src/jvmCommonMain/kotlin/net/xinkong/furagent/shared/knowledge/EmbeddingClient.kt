package net.xinkong.furagent.shared.knowledge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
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
 * 文本向量化客户端（OpenAI 兼容 / Ollama）。
 *
 * 为什么不用某个 SDK：双端都已有 OkHttp，embedding 接口本身就是一个 POST，
 * 引 SDK 只会把依赖树搞复杂，还得为 Android 单独处理混淆规则。
 *
 * 容错原则：**任何失败都返回 null，绝不抛异常**。
 * 向量检索是可选增强，网络不通 / 模型不存在 / 额度耗尽时，
 * 调用方应当安静地退回 BM25，而不是让整轮对话失败。
 */
object EmbeddingClient {

    /** 单次请求最多带多少条文本。太大容易超时，太小请求数爆炸。 */
    private const val BATCH = 16

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 一次请求的结果：向量 + 观测到的维度。 */
    data class Result(val vectors: List<FloatArray>, val dims: Int)

    /**
     * 批量向量化。
     *
     * @return 与 [texts] 等长的向量列表；任一批失败、维度不一致、返回条数不符都返回 null。
     */
    suspend fun embed(cfg: EmbeddingConfig, texts: List<String>): Result? {
        val clean = cfg.sanitized()
        if (!clean.usable || texts.isEmpty()) return null
        return try {
            runBatch(clean, texts)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** 单条便捷入口。 */
    suspend fun embedOne(cfg: EmbeddingConfig, text: String): FloatArray? =
        embed(cfg, listOf(text))?.vectors?.firstOrNull()

    private suspend fun runBatch(cfg: EmbeddingConfig, texts: List<String>): Result? {
        val out = ArrayList<FloatArray>(texts.size)
        var dims = 0
        var i = 0
        while (i < texts.size) {
            val slice = texts.subList(i, (i + BATCH).coerceAtMost(texts.size))
                .map { if (it.length > cfg.maxChars) it.take(cfg.maxChars) else it }
            val vecs = if (cfg.protocol == EmbeddingConfig.PROTOCOL_OLLAMA) {
                ollama(cfg, slice)
            } else {
                openAi(cfg, slice)
            } ?: return null
            if (vecs.size != slice.size) return null
            for (v in vecs) {
                if (v.isEmpty()) return null
                // 维度必须全程一致，否则余弦相似度没有意义
                if (dims == 0) dims = v.size else if (v.size != dims) return null
                out.add(v)
            }
            i += BATCH
        }
        return Result(out, dims)
    }

    // region OpenAI 兼容

    private suspend fun openAi(cfg: EmbeddingConfig, texts: List<String>): List<FloatArray>? {
        val body = JSONObject().apply {
            put("model", cfg.model)
            put("input", JSONArray().apply { texts.forEach { put(it) } })
        }
        val req = Request.Builder()
            .url(endpoint(cfg))
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", "Bearer ${cfg.apiKey}")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        executeCancellable(client.newCall(req)).use { resp ->
            if (!resp.isSuccessful) return null
            val text = resp.body.string()
            val data = JSONObject(text).optJSONArray("data") ?: return null
            val out = ArrayList<FloatArray>(data.length())
            for (k in 0 until data.length()) {
                val arr = data.optJSONObject(k)?.optJSONArray("embedding") ?: return null
                out.add(toFloats(arr))
            }
            return out
        }
    }

    /** 从 baseUrl 推导 /embeddings 端点；用户填了 chat 端点也能纠正过来。 */
    private fun endpoint(cfg: EmbeddingConfig): String {
        var base = cfg.baseUrl.trim().trimEnd('/')
        if (base.endsWith("/embeddings")) return base
        base = base.removeSuffix("/chat/completions")
        return "$base/embeddings"
    }

    // endregion

    // region Ollama

    private suspend fun ollama(cfg: EmbeddingConfig, texts: List<String>): List<FloatArray>? {
        // 新版 /api/embed 支持批量；老版本只有 /api/embeddings（单条 prompt）。
        batchOllama(cfg, texts)?.let { return it }
        return texts.map { one ->
            singleOllama(cfg, one) ?: return null
        }
    }

    private suspend fun batchOllama(cfg: EmbeddingConfig, texts: List<String>): List<FloatArray>? {
        val base = cfg.baseUrl.trim().trimEnd('/')
        val url = when {
            base.endsWith("/api/embed") -> base
            base.endsWith("/api/embeddings") -> base.removeSuffix("/embeddings") + "/embed"
            else -> "$base/api/embed"
        }
        val body = JSONObject().apply {
            put("model", cfg.model)
            put("input", JSONArray().apply { texts.forEach { put(it) } })
        }
        val req = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        return try {
            executeCancellable(client.newCall(req)).use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body.string()).optJSONArray("embeddings") ?: return null
                val out = ArrayList<FloatArray>(arr.length())
                for (k in 0 until arr.length()) {
                    val v = arr.optJSONArray(k) ?: return null
                    out.add(toFloats(v))
                }
                if (out.isEmpty()) null else out
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun singleOllama(cfg: EmbeddingConfig, text: String): FloatArray? {
        val base = cfg.baseUrl.trim().trimEnd('/').removeSuffix("/api/embed")
        val url = if (base.endsWith("/api/embeddings")) base else "$base/api/embeddings"
        val body = JSONObject().apply {
            put("model", cfg.model)
            put("prompt", text)
        }
        val req = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        return try {
            executeCancellable(client.newCall(req)).use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body.string()).optJSONArray("embedding") ?: return null
                toFloats(arr)
            }
        } catch (_: Exception) {
            null
        }
    }

    // endregion

    /**
     * 可取消的 OkHttp 同步调用。
     * execute() 阻塞读不响应协程取消；取消时主动 call.cancel() 让阻塞调用抛错退出。
     * 向量化在 runTurn 的检索预热阶段执行，用户点停止必须能立刻中断，
     * 否则会卡到 HTTP 超时，期间前台无 onThinking、表现为"AI 还在跑但看不到"。
     */
    private suspend fun executeCancellable(call: Call): Response =
        withContext(Dispatchers.IO) {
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

    private fun toFloats(arr: JSONArray): FloatArray {
        val out = FloatArray(arr.length())
        for (i in 0 until arr.length()) {
            out[i] = arr.optDouble(i, 0.0).toFloat()
        }
        return out
    }

    /** 连通性测试：给管理页 / 工具用，返回 null 表示成功。 */
    suspend fun test(cfg: EmbeddingConfig): String? {
        val clean = cfg.sanitized()
        if (!clean.usable) return "配置不完整：需要端点、模型名，OpenAI 协议还需要 API Key"
        val r = embed(clean, listOf("连通性测试")) ?: return "请求失败：端点不可达或返回格式不符"
        if (r.dims <= 0) return "返回向量为空"
        return null
    }

    private val JSON_MEDIA = "application/json".toMediaType()
}
