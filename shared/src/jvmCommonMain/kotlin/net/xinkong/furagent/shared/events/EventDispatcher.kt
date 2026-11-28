package net.xinkong.furagent.shared.events

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 出站事件分发器（shared，双端共用）。
 *
 * 订阅 AgentEventBus -> 匹配 endpoint.events -> POST JSON + HMAC-SHA256 签名。
 * 失败写 JSONL Outbox，定时重投（指数退避，最多 8 次），保证事件至少一次送达。
 *
 * 协议（给 AI/外部 API 的报文保持英文键名）：
 *   header X-FurAgent-Event: task.completed
 *   header X-FurAgent-Signature: sha256=<hex hmac>
 *   body   AgentCompletionEvent.toJson()
 */
object EventDispatcher {
    private const val TAG = "EventDispatcher"
    private const val MAX_ATTEMPTS = 8
    private const val RETRY_INTERVAL_MS = 30_000L
    private val JSON = "application/json; charset=utf-8".toMediaType()

    @Volatile private var job: Job? = null
    @Volatile private var started = false
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    fun start(scope: CoroutineScope, configFile: File, outboxFile: File) {
        if (started) return
        started = true
        val outbox = EventOutbox(outboxFile)
        job = scope.launch {
            launch { collectLoop(configFile, outbox) }
            launch { retryLoop(configFile, outbox) }
        }
    }

    fun stop() {
        started = false
        job?.cancel()
        job = null
    }

    private suspend fun collectLoop(configFile: File, outbox: EventOutbox) {
        AgentEventBus.events
            .catch { t -> report("collect failed: ${t.message}") }
            .collect { event ->
                val cfg = EventSubscriptions.load(configFile)
                if (!cfg.enabled) return@collect
                val payload = event.toJson().toString()
                cfg.endpoints.filter { ep ->
                    ep.enabled && (ep.events.contains("*") || ep.events.contains(event.type))
                }.forEach { ep ->
                    val ok = post(ep, payload)
                    if (!ok) outbox.append(ep.url, payload)
                }
            }
    }

    private suspend fun retryLoop(configFile: File, outbox: EventOutbox) {
        while (currentCoroutineContext().isActive) {
            delay(RETRY_INTERVAL_MS)
            val cfg = EventSubscriptions.load(configFile)
            val pending = outbox.readAll()
            for (p in pending) {
                if (p.nextAt > System.currentTimeMillis()) continue
                val ep = cfg.endpoints.firstOrNull { it.url == p.url && it.enabled }
                if (ep == null) { outbox.remove(p); continue }
                val ok = post(ep, p.payload)
                if (ok || p.attempts + 1 >= MAX_ATTEMPTS) {
                    outbox.remove(p)
                } else {
                    val next = System.currentTimeMillis() + RETRY_INTERVAL_MS * (1 shl minOf(p.attempts + 1, 4))
                    outbox.bump(p, p.attempts + 1, next)
                }
            }
        }
    }

    private suspend fun post(ep: EventEndpoint, payload: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val sig = ep.secret.takeIf { it.isNotBlank() }?.let { hmac(it, payload) }.orEmpty()
            val builder = Request.Builder().url(ep.url)
                .header("Content-Type", "application/json")
                .header("User-Agent", "FurAgent-EventDispatcher/1.0")
            if (sig.isNotBlank()) builder.header("X-FurAgent-Signature", "sha256=$sig")
            val req = builder.post(payload.toRequestBody(JSON)).build()
            client.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (t: Throwable) {
            report("post ${ep.url} failed: ${t.message}")
            false
        }
    }

    private fun hmac(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun report(msg: String) {
        try {
            Class.forName("net.xinkong.furagent.desktop.system.DesktopLogger")
                .getMethod("warn", String::class.java, String::class.java)
                .invoke(null, TAG, msg)
        } catch (_: Throwable) { }
    }
}
